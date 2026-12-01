package me.animeheaven.tv.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.animeheaven.tv.data.cache.LruCacheMap
import me.animeheaven.tv.data.local.AppSettingsStore
import me.animeheaven.tv.data.model.PreloadMode
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

enum class NetworkTransport {
    WIFI,
    CELLULAR,
    ETHERNET,
    VPN_UNMETERED,
    VPN_METERED,
    OTHER,
    NONE
}

data class NetworkSnapshot(
    val isOnline: Boolean,
    val isValidated: Boolean,
    val isMetered: Boolean,
    val isVpn: Boolean,
    val transport: NetworkTransport,
    val networkHandle: Long,
    val dnsFingerprint: Int,
    val generation: Long
)

data class NetworkTransition(
    val snapshot: NetworkSnapshot,
    val routeChanged: Boolean,
    val cameOnline: Boolean,
    val becameUnmetered: Boolean,
    val becameMetered: Boolean
)

/**
 * Generation-tagged in-memory DNS cache with 2-minute TTL and same-generation stale fallback.
 * Calling [onNetworkChanged] invalidates all cached records and advances the generation so
 * cross-network / cross-VPN stale IPs are never returned after a connectivity switch.
 */
class CachedDns(
    private val ttlMs: Long = DEFAULT_DNS_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val delegate: Dns = Dns.SYSTEM
) : Dns {
    private data class Entry(
        val addresses: List<InetAddress>,
        val resolvedAtMs: Long,
        val generation: Long
    )

    private val cache = LruCacheMap<String, Entry>(128)

    @Volatile
    private var networkGeneration: Long = 0L

    val currentGeneration: Long
        get() = networkGeneration

    override fun lookup(hostname: String): List<InetAddress> {
        val key = hostname.lowercase()
        val now = clockMs()
        val currentGen = networkGeneration
        val cached = cache[key]
        if (cached != null &&
            cached.generation == currentGen &&
            (now - cached.resolvedAtMs) in 0 until ttlMs
        ) {
            return cached.addresses
        }
        return try {
            val fresh = delegate.lookup(hostname)
            if (fresh.isNotEmpty() && networkGeneration == currentGen) {
                cache[key] = Entry(fresh, clockMs(), currentGen)
            }
            fresh
        } catch (err: UnknownHostException) {
            cached?.takeIf {
                it.generation == currentGen &&
                    (now - it.resolvedAtMs) in 0 until (ttlMs + SAME_GEN_STALE_GRACE_MS)
            }?.addresses ?: throw err
        }
    }

    fun onNetworkChanged(newGeneration: Long) {
        networkGeneration = newGeneration
        cache.clear()
    }

    fun clear() {
        cache.clear()
    }

    companion object {
        const val DEFAULT_DNS_TTL_MS = 2 * 60_000L
        const val SAME_GEN_STALE_GRACE_MS = 60_000L
    }
}

/**
 * Full-lifecycle connectivity & VPN observer tracking the active network, debouncing brief
 * handoff flaps, resolving accurate VPN-over-Wi-Fi/Ethernet vs VPN-over-Cellular metering,
 * and driving dynamic streaming buffer windows and speculative preloading budgets.
 */
class NetworkPolicy internal constructor(
    context: Context?,
    private val settingsStore: AppSettingsStore?,
    private val dns: CachedDns? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val offlineDebounceMs: Long = OFFLINE_DEBOUNCE_MS,
    registerSystemCallback: Boolean = true,
    private val allowLargeCellularProvider: () -> Boolean = {
        settingsStore?.settings?.value?.allowLargeCellularBuffer ?: false
    },
    private val configuredPreloadModeProvider: () -> PreloadMode = {
        settingsStore?.settings?.value?.preloadMode ?: PreloadMode.AGGRESSIVE
    },
    initialSnapshotOverride: NetworkSnapshot? = null
) {
    constructor(
        context: Context,
        settingsStore: AppSettingsStore,
        dns: CachedDns? = null
    ) : this(
        context = context,
        settingsStore = settingsStore,
        dns = dns,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        offlineDebounceMs = OFFLINE_DEBOUNCE_MS,
        registerSystemCallback = true
    )

    private val connectivityManager: ConnectivityManager? =
        context?.applicationContext?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val stateLock = Any()

    @Volatile
    private var activeNetwork: Network? = null

    @Volatile
    private var activeNetworkHandle: Long = 0L

    @Volatile
    private var isTransitioning: Boolean = false

    private var offlineDebounceJob: Job? = null

    private val initialSnapshot: NetworkSnapshot = initialSnapshotOverride ?: probeInitialSnapshot()

    @Volatile
    private var cachedMetered: Boolean = initialSnapshot.isMetered

    private val _isUnmeteredFlow = MutableStateFlow(initialSnapshot.isOnline && !initialSnapshot.isMetered)
    val isUnmeteredFlow: StateFlow<Boolean> = _isUnmeteredFlow.asStateFlow()

    private val _snapshotFlow = MutableStateFlow(initialSnapshot)
    val snapshotFlow: StateFlow<NetworkSnapshot> = _snapshotFlow.asStateFlow()

    private val _handoffFlow = MutableStateFlow(false)

    private val _initialPathReady = MutableStateFlow(
        connectivityManager == null ||
            initialSnapshotOverride != null ||
            initialSnapshot.networkHandle != 0L
    )

    private val _transitions = MutableSharedFlow<NetworkTransition>(extraBufferCapacity = 16)
    val transitions: SharedFlow<NetworkTransition> = _transitions.asSharedFlow()

    private val _onlineRecoveryTick = MutableStateFlow(0)
    val onlineRecoveryTick: StateFlow<Int> = _onlineRecoveryTick.asStateFlow()

    val isOnline: Boolean
        get() = _snapshotFlow.value.isOnline

    val isInHandoffOrOffline: Boolean
        get() = !_snapshotFlow.value.isOnline || isTransitioning

    val currentGeneration: Long
        get() = _snapshotFlow.value.generation

    init {
        activeNetworkHandle = initialSnapshot.networkHandle
        if (registerSystemCallback) {
            registerCallbackSafely()
        }
    }

    private fun probeInitialSnapshot(): NetworkSnapshot {
        val cm = connectivityManager
        if (cm == null) {
            return NetworkSnapshot(
                isOnline = true,
                isValidated = true,
                isMetered = false,
                isVpn = false,
                transport = NetworkTransport.ETHERNET,
                networkHandle = 0L,
                dnsFingerprint = 0,
                generation = 0L
            )
        }
        val currentNet = runCatching { cm.activeNetwork }.getOrNull()
        val caps = currentNet?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
        if (currentNet != null && caps != null) {
            activeNetwork = currentNet
            val handle = safeNetworkHandle(currentNet)
            val isOnline = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            val metered = resolveMetered(cm, caps)
            val transport = resolveTransportFromCapabilities(
                isOnline = isOnline,
                isVpn = isVpn,
                isMetered = metered,
                hasEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                hasWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                hasCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            )
            val lp = runCatching { cm.getLinkProperties(currentNet) }.getOrNull()
            return NetworkSnapshot(
                isOnline = isOnline,
                isValidated = isValidated,
                isMetered = metered,
                isVpn = isVpn,
                transport = transport,
                networkHandle = handle,
                dnsFingerprint = lp?.let(::computeDnsFingerprint) ?: 0,
                generation = 0L
            )
        }
        val fallbackMetered = runCatching { cm.isActiveNetworkMetered }.getOrDefault(false)
        return NetworkSnapshot(
            isOnline = currentNet != null,
            isValidated = false,
            isMetered = fallbackMetered,
            isVpn = false,
            transport = if (currentNet != null) NetworkTransport.OTHER else NetworkTransport.NONE,
            networkHandle = currentNet?.let(::safeNetworkHandle) ?: 0L,
            dnsFingerprint = 0,
            generation = 0L
        )
    }

    private fun registerCallbackSafely() {
        val cm = connectivityManager ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val handle = safeNetworkHandle(network)
                    synchronized(stateLock) {
                        activeNetwork = network
                    }
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                    if (caps != null) {
                        val lp = runCatching { cm.getLinkProperties(network) }.getOrNull()
                        applySystemCapabilities(cm, network, handle, caps, lp)
                    } else {
                        handleNetworkAvailablePendingCaps(handle)
                    }
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    val currentActive = synchronized(stateLock) { activeNetwork }
                    if (currentActive != null && currentActive != network &&
                        runCatching { cm.activeNetwork }.getOrNull() != network
                    ) return
                    val handle = safeNetworkHandle(network)
                    synchronized(stateLock) {
                        activeNetwork = network
                    }
                    val lp = runCatching { cm.getLinkProperties(network) }.getOrNull()
                    applySystemCapabilities(cm, network, handle, networkCapabilities, lp)
                }

                override fun onLinkPropertiesChanged(
                    network: Network,
                    linkProperties: LinkProperties
                ) {
                    val handle = safeNetworkHandle(network)
                    val isActive = synchronized(stateLock) {
                        activeNetwork == null || activeNetwork == network
                    }
                    if (!isActive) return
                    handleLinkPropertiesUpdate(handle, computeDnsFingerprint(linkProperties))
                }

                override fun onLost(network: Network) {
                    val handle = safeNetworkHandle(network)
                    val shouldIgnore = synchronized(stateLock) {
                        activeNetwork != null && activeNetwork != network
                    }
                    if (shouldIgnore) return
                    val currentDefault = runCatching { cm.activeNetwork }.getOrNull()
                    if (currentDefault != null && currentDefault != network) return
                    handleNetworkLost(handle)
                }
            })
        }
    }

    private fun applySystemCapabilities(
        cm: ConnectivityManager,
        network: Network,
        handle: Long,
        caps: NetworkCapabilities,
        lp: LinkProperties?
    ) {
        val isOnline = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val metered = resolveMetered(cm, caps)
        val transport = resolveTransportFromCapabilities(
            isOnline = isOnline,
            isVpn = isVpn,
            isMetered = metered,
            hasEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            hasWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            hasCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        )
        val dnsFp = lp?.let(::computeDnsFingerprint) ?: 0
        synchronized(stateLock) {
            activeNetwork = network
        }
        handleCapabilitiesUpdate(
            networkHandle = handle,
            isOnline = isOnline,
            isValidated = isValidated,
            isMetered = metered,
            isVpn = isVpn,
            transport = transport,
            dnsFingerprint = dnsFp
        )
    }

    internal fun handleNetworkAvailablePendingCaps(networkHandle: Long) {
        synchronized(stateLock) {
            offlineDebounceJob?.cancel()
            offlineDebounceJob = null
            activeNetworkHandle = networkHandle
            isTransitioning = true
            _handoffFlow.value = true
        }
    }

    internal fun handleCapabilitiesUpdate(
        networkHandle: Long,
        isOnline: Boolean,
        isValidated: Boolean,
        isMetered: Boolean,
        isVpn: Boolean,
        transport: NetworkTransport,
        dnsFingerprint: Int = 0
    ) {
        val transitionToEmit: NetworkTransition?
        synchronized(stateLock) {
            offlineDebounceJob?.cancel()
            offlineDebounceJob = null
            val wasTransitioning = isTransitioning
            isTransitioning = false
            _handoffFlow.value = false
            activeNetworkHandle = networkHandle

            val prev = _snapshotFlow.value
            val effectiveDnsFp = when {
                dnsFingerprint != 0 -> dnsFingerprint
                prev.networkHandle == networkHandle -> prev.dnsFingerprint
                else -> 0
            }

            val routeChanged = (wasTransitioning && isOnline) ||
                (prev.networkHandle != 0L && networkHandle != 0L && prev.networkHandle != networkHandle) ||
                (prev.isOnline && prev.isVpn != isVpn) ||
                (prev.isOnline && prev.transport != NetworkTransport.NONE && prev.transport != transport) ||
                (prev.isOnline && prev.dnsFingerprint != 0 && effectiveDnsFp != 0 && prev.dnsFingerprint != effectiveDnsFp)
            val cameOnline = !prev.isOnline && isOnline
            val becameUnmetered = prev.isMetered && !isMetered && isOnline
            val becameMetered = !prev.isMetered && isMetered && isOnline

            val newGen = if (routeChanged || cameOnline) prev.generation + 1L else prev.generation
            if (newGen != prev.generation) {
                dns?.onNetworkChanged(newGen)
            }

            cachedMetered = isMetered
            _isUnmeteredFlow.value = isOnline && !isMetered

            val nextSnap = NetworkSnapshot(
                isOnline = isOnline,
                isValidated = isValidated,
                isMetered = isMetered,
                isVpn = isVpn,
                transport = transport,
                networkHandle = networkHandle,
                dnsFingerprint = effectiveDnsFp,
                generation = newGen
            )
            _snapshotFlow.value = nextSnap
            _initialPathReady.value = true
            if (cameOnline || (routeChanged && isOnline)) {
                _onlineRecoveryTick.value = _onlineRecoveryTick.value + 1
            }

            transitionToEmit = if (routeChanged || cameOnline || becameUnmetered || becameMetered) {
                NetworkTransition(
                    snapshot = nextSnap,
                    routeChanged = routeChanged,
                    cameOnline = cameOnline,
                    becameUnmetered = becameUnmetered,
                    becameMetered = becameMetered
                )
            } else {
                null
            }
        }
        transitionToEmit?.let { _transitions.tryEmit(it) }
    }

    internal fun handleLinkPropertiesUpdate(networkHandle: Long, dnsFingerprint: Int) {
        val transitionToEmit: NetworkTransition?
        synchronized(stateLock) {
            if (activeNetworkHandle != 0L && activeNetworkHandle != networkHandle) return
            val prev = _snapshotFlow.value
            if (dnsFingerprint == 0 || prev.dnsFingerprint == dnsFingerprint) return
            if (prev.dnsFingerprint == 0) {
                _snapshotFlow.value = prev.copy(dnsFingerprint = dnsFingerprint)
                return
            }
            val newGen = prev.generation + 1L
            dns?.onNetworkChanged(newGen)
            val nextSnap = prev.copy(dnsFingerprint = dnsFingerprint, generation = newGen)
            _snapshotFlow.value = nextSnap
            transitionToEmit = NetworkTransition(
                snapshot = nextSnap,
                routeChanged = true,
                cameOnline = false,
                becameUnmetered = false,
                becameMetered = false
            )
        }
        transitionToEmit?.let { _transitions.tryEmit(it) }
    }

    internal fun handleNetworkLost(lostNetworkHandle: Long) {
        synchronized(stateLock) {
            _initialPathReady.value = true
            if (activeNetworkHandle != 0L && activeNetworkHandle != lostNetworkHandle) return
            isTransitioning = true
            _handoffFlow.value = true
            offlineDebounceJob?.cancel()
            offlineDebounceJob = scope.launch {
                delay(offlineDebounceMs)
                val transitionToEmit: NetworkTransition?
                synchronized(stateLock) {
                    if (!isTransitioning) return@launch
                    if (activeNetworkHandle != 0L && activeNetworkHandle != lostNetworkHandle) {
                        return@launch
                    }
                    activeNetwork = null
                    activeNetworkHandle = 0L
                    isTransitioning = false
                    _handoffFlow.value = false
                    val prev = _snapshotFlow.value
                    val newGen = prev.generation + 1L
                    dns?.onNetworkChanged(newGen)
                    cachedMetered = true
                    _isUnmeteredFlow.value = false
                    val nextSnap = NetworkSnapshot(
                        isOnline = false,
                        isValidated = false,
                        isMetered = true,
                        isVpn = false,
                        transport = NetworkTransport.NONE,
                        networkHandle = 0L,
                        dnsFingerprint = 0,
                        generation = newGen
                    )
                    _snapshotFlow.value = nextSnap
                    transitionToEmit = NetworkTransition(
                        snapshot = nextSnap,
                        routeChanged = true,
                        cameOnline = false,
                        becameUnmetered = false,
                        becameMetered = false
                    )
                }
                transitionToEmit?.let { _transitions.tryEmit(it) }
            }
        }
    }

    suspend fun awaitInitialPath(timeoutMs: Long = 1_500L): NetworkSnapshot {
        if (_initialPathReady.value || timeoutMs <= 0L) return _snapshotFlow.value
        withTimeoutOrNull(timeoutMs) {
            _initialPathReady.first { it }
        }
        return _snapshotFlow.value
    }

    suspend fun awaitOnline(timeoutMs: Long): Boolean {
        if (_snapshotFlow.value.isOnline && !isTransitioning) return true
        if (timeoutMs <= 0L) return _snapshotFlow.value.isOnline && !isTransitioning
        return withTimeoutOrNull(timeoutMs) {
            combine(_snapshotFlow, _handoffFlow) { snap, transitioning ->
                snap.isOnline && !transitioning
            }.first { it }
        } ?: (_snapshotFlow.value.isOnline && !isTransitioning)
    }

    private fun resolveMetered(cm: ConnectivityManager, caps: NetworkCapabilities): Boolean {
        val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val hasNotMetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val hasEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        val hasWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val hasCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        val fallback = runCatching { cm.isActiveNetworkMetered }.getOrDefault(false)
        return resolveMeteredFromCapabilities(
            hasNotMetered = hasNotMetered,
            isVpn = isVpn,
            hasEthernet = hasEthernet,
            hasWifi = hasWifi,
            hasCellular = hasCellular,
            cmActiveMeteredFallback = fallback
        )
    }

    private fun computeDnsFingerprint(lp: LinkProperties): Int =
        lp.dnsServers.hashCode() * 31 + (lp.interfaceName?.hashCode() ?: 0)

    private fun safeNetworkHandle(network: Network): Long =
        runCatching { network.networkHandle }.getOrDefault(network.hashCode().toLong())

    fun isMeteredNetwork(): Boolean = cachedMetered

    fun allowLargeCellularBuffer(): Boolean = allowLargeCellularProvider()

    fun effectivePreloadMode(): PreloadMode =
        resolvePreloadMode(configuredPreloadModeProvider(), isMeteredNetwork() && !allowLargeCellularProvider())

    private fun effectiveWatchNextPreloadMode(): PreloadMode {
        val configured = configuredPreloadModeProvider()
        return if (!isMeteredNetwork() || allowLargeCellularProvider()) configured else PreloadMode.DATA_SAVER
    }

    fun shouldPreloadVideo(): Boolean = effectivePreloadMode() != PreloadMode.DATA_SAVER

    fun shouldPreloadWatchNext(): Boolean = effectiveWatchNextPreloadMode() != PreloadMode.DATA_SAVER

    fun shouldPreloadHomeDetails(): Boolean = effectivePreloadMode() != PreloadMode.DATA_SAVER

    fun activeStreamingAheadWindowBytes(lowRamDevice: Boolean): Long =
        resolveStreamingAheadWindowBytes(
            useLargeWindow = !isMeteredNetwork() || allowLargeCellularProvider(),
            lowRamDevice = lowRamDevice
        )

    fun activeStreamingPinAheadBytes(lowRamDevice: Boolean): Long =
        resolveStreamingPinAheadBytes(
            useLargeWindow = !isMeteredNetwork() || allowLargeCellularProvider(),
            lowRamDevice = lowRamDevice
        )

    fun activeStreamingWorkers(distinctHosts: Int): Int =
        resolveStreamingWorkers(
            useLargeWindow = !isMeteredNetwork() || allowLargeCellularProvider(),
            distinctHosts = distinctHosts
        )

    fun maxContinueWatchingPreloadCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 15
        PreloadMode.BALANCED -> 5
        PreloadMode.DATA_SAVER -> 0
    }

    fun continueVideoBytes(index: Int): Long = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> when {
            index == 0 -> 8L * 1024L * 1024L
            index in 1..2 -> 6L * 1024L * 1024L
            index in 3..14 -> 5L * 1024L * 1024L
            else -> 0L
        }
        PreloadMode.BALANCED -> when {
            index == 0 -> 4L * 1024L * 1024L
            index in 1..2 -> 3L * 1024L * 1024L
            else -> 0L
        }
        PreloadMode.DATA_SAVER -> 0L
    }

    fun continuePrimaryVideoBytes(): Long = continueVideoBytes(0)

    fun bannerVideoCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 5
        PreloadMode.BALANCED -> 1
        PreloadMode.DATA_SAVER -> 0
    }

    fun bannerVideoBytes(index: Int): Long = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> if (index == 0) 6L * 1024L * 1024L else 5L * 1024L * 1024L
        PreloadMode.BALANCED -> if (index == 0) 3L * 1024L * 1024L else 0L
        PreloadMode.DATA_SAVER -> 0L
    }

    fun bookmarkDetailCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 15
        PreloadMode.BALANCED -> 3
        PreloadMode.DATA_SAVER -> 0
    }

    fun bookmarkVideoCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 15
        PreloadMode.BALANCED -> 0
        PreloadMode.DATA_SAVER -> 0
    }

    fun bookmarkVideoBytes(): Long = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 4608L * 1024L
        PreloadMode.BALANCED -> 0L
        PreloadMode.DATA_SAVER -> 0L
    }

    fun homePopularDetailCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 12
        PreloadMode.BALANCED -> 4
        PreloadMode.DATA_SAVER -> 0
    }

    fun homeScheduleDetailCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 24
        PreloadMode.BALANCED -> 4
        PreloadMode.DATA_SAVER -> 0
    }

    fun homeShowVideoBytes(): Long = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 4L * 1024L * 1024L
        PreloadMode.BALANCED -> 0L
        PreloadMode.DATA_SAVER -> 0L
    }

    fun catalogDetailCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 10
        PreloadMode.BALANCED -> 3
        PreloadMode.DATA_SAVER -> 0
    }

    fun catalogVideoCount(): Int = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 8
        PreloadMode.BALANCED -> 0
        PreloadMode.DATA_SAVER -> 0
    }

    fun detailPrimaryVideoBytes(): Long = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 8L * 1024L * 1024L
        PreloadMode.BALANCED -> 4L * 1024L * 1024L
        PreloadMode.DATA_SAVER -> 0L
    }

    fun detailFollowupVideoBytes(): Long = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 4L * 1024L * 1024L
        PreloadMode.BALANCED -> 0L
        PreloadMode.DATA_SAVER -> 0L
    }

    fun focusHoverVideoBytes(): Long = when (effectivePreloadMode()) {
        PreloadMode.AGGRESSIVE -> 5L * 1024L * 1024L
        PreloadMode.BALANCED -> 0L
        PreloadMode.DATA_SAVER -> 0L
    }

    fun nextEpisodeInitialBytes(): Long = when (effectiveWatchNextPreloadMode()) {
        PreloadMode.AGGRESSIVE -> 6L * 1024L * 1024L
        PreloadMode.BALANCED -> 4L * 1024L * 1024L
        PreloadMode.DATA_SAVER -> 0L
    }

    fun nextEpisodeEscalatedBytes(): Long = when (effectiveWatchNextPreloadMode()) {
        PreloadMode.AGGRESSIVE -> 64L * 1024L * 1024L
        PreloadMode.BALANCED -> 24L * 1024L * 1024L
        PreloadMode.DATA_SAVER -> 0L
    }

    fun backgroundContinuousBufferBytes(): Long {
        if (!shouldPreloadVideo()) return 0L
        return when (effectivePreloadMode()) {
            PreloadMode.AGGRESSIVE -> 128L * 1024L * 1024L
            PreloadMode.BALANCED -> 32L * 1024L * 1024L
            PreloadMode.DATA_SAVER -> 0L
        }
    }

    fun backgroundWatchNextContinuousBufferBytes(): Long {
        if (!shouldPreloadWatchNext()) return 0L
        return when (effectiveWatchNextPreloadMode()) {
            PreloadMode.AGGRESSIVE -> 64L * 1024L * 1024L
            PreloadMode.BALANCED -> 24L * 1024L * 1024L
            PreloadMode.DATA_SAVER -> 0L
        }
    }

    companion object {
        const val OFFLINE_DEBOUNCE_MS = 1_200L
        const val UNMETERED_AHEAD_WINDOW_BYTES = 512L * 1024L * 1024L
        const val UNMETERED_LOW_RAM_AHEAD_WINDOW_BYTES = 256L * 1024L * 1024L
        const val METERED_AHEAD_WINDOW_BYTES = 64L * 1024L * 1024L
        const val METERED_LOW_RAM_AHEAD_WINDOW_BYTES = 32L * 1024L * 1024L
        const val UNMETERED_PIN_AHEAD_BYTES = 128L * 1024L * 1024L
        const val UNMETERED_LOW_RAM_PIN_AHEAD_BYTES = 64L * 1024L * 1024L
        const val METERED_PIN_AHEAD_BYTES = 32L * 1024L * 1024L
    }
}

internal fun resolvePreloadMode(configured: PreloadMode, metered: Boolean): PreloadMode =
    if (metered) PreloadMode.DATA_SAVER else configured

internal fun resolveMeteredFromCapabilities(
    hasNotMetered: Boolean,
    isVpn: Boolean,
    hasEthernet: Boolean,
    hasWifi: Boolean,
    hasCellular: Boolean,
    cmActiveMeteredFallback: Boolean
): Boolean {
    if (!isVpn) {
        return !hasNotMetered
    }
    // Many Android VPNs omit NET_CAPABILITY_NOT_METERED even over Ethernet/Wi-Fi.
    if (hasNotMetered) return false
    if (hasEthernet || hasWifi) return false
    if (hasCellular) return true
    return cmActiveMeteredFallback
}

internal fun resolveTransportFromCapabilities(
    isOnline: Boolean,
    isVpn: Boolean,
    isMetered: Boolean,
    hasEthernet: Boolean,
    hasWifi: Boolean,
    hasCellular: Boolean
): NetworkTransport {
    if (!isOnline) return NetworkTransport.NONE
    if (isVpn) {
        return if (isMetered) NetworkTransport.VPN_METERED else NetworkTransport.VPN_UNMETERED
    }
    return when {
        hasEthernet -> NetworkTransport.ETHERNET
        hasWifi -> NetworkTransport.WIFI
        hasCellular -> NetworkTransport.CELLULAR
        else -> NetworkTransport.OTHER
    }
}

internal fun resolveStreamingAheadWindowBytes(useLargeWindow: Boolean, lowRamDevice: Boolean): Long =
    if (useLargeWindow) {
        if (lowRamDevice) NetworkPolicy.UNMETERED_LOW_RAM_AHEAD_WINDOW_BYTES
        else NetworkPolicy.UNMETERED_AHEAD_WINDOW_BYTES
    } else {
        if (lowRamDevice) NetworkPolicy.METERED_LOW_RAM_AHEAD_WINDOW_BYTES
        else NetworkPolicy.METERED_AHEAD_WINDOW_BYTES
    }

internal fun resolveStreamingPinAheadBytes(useLargeWindow: Boolean, lowRamDevice: Boolean): Long =
    when {
        !useLargeWindow -> NetworkPolicy.METERED_PIN_AHEAD_BYTES
        lowRamDevice -> NetworkPolicy.UNMETERED_LOW_RAM_PIN_AHEAD_BYTES
        else -> NetworkPolicy.UNMETERED_PIN_AHEAD_BYTES
    }

internal fun resolveStreamingWorkers(useLargeWindow: Boolean, distinctHosts: Int): Int =
    when {
        !useLargeWindow -> 2
        distinctHosts >= 2 -> 4
        else -> 3
    }

object NetworkPreconnector {
    private val SKIP_API_URLS = listOf(
        "https://graphql.anilist.co",
        "https://api.aniskip.com"
    )
    private val COOLDOWN_MS = TimeUnit.MINUTES.toMillis(4)
    private val lastWarmedAtMs = LruCacheMap<String, Long>(64)

    @Synchronized
    private fun claimWarmup(url: String, now: Long): Boolean {
        val prev = lastWarmedAtMs[url]
        if (prev != null && now - prev in 0 until COOLDOWN_MS) return false
        lastWarmedAtMs[url] = now
        return true
    }

    @Synchronized
    fun resetCooldowns() {
        lastWarmedAtMs.clear()
    }

    fun preconnectAsync(okHttpClient: OkHttpClient) {
        preconnectUrls(okHttpClient, listOf("${AnimeHeavenClient.BASE_URL}/"))
    }

    fun preconnectSkipApisAsync(okHttpClient: OkHttpClient) {
        preconnectUrls(okHttpClient, SKIP_API_URLS)
    }

    fun preconnectCdnHostsAsync(okHttpClient: OkHttpClient, hosts: List<String>) {
        if (hosts.isEmpty()) return
        val urls = hosts.asSequence()
            .map { it.trim().lowercase() }
            .filter { it.matches(Regex("""[a-z0-9.-]+""")) }
            .distinct()
            .take(3)
            .map { "https://$it/" }
            .toList()
        preconnectUrls(okHttpClient, urls)
    }

    private fun preconnectUrls(okHttpClient: OkHttpClient, urls: List<String>) {
        val now = System.currentTimeMillis()
        for (url in urls) {
            val parsed = url.toHttpUrlOrNull() ?: continue
            if (!claimWarmup(parsed.toString(), now)) continue
            val req = Request.Builder()
                .url(parsed)
                .head()
                .header("User-Agent", AnimeHeavenClient.USER_AGENT)
                .build()
            okHttpClient.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = Unit

                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }
            })
        }
    }
}
