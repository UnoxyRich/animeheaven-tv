package me.animeheaven.tv.data.network

import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.animeheaven.tv.data.model.PreloadMode
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkResilienceTest {

    private fun testPolicy(
        scope: TestScope,
        dns: CachedDns? = null,
        allowLargeCellular: () -> Boolean = { false },
        preloadMode: () -> PreloadMode = { PreloadMode.AGGRESSIVE },
        initialSnapshot: NetworkSnapshot = NetworkSnapshot(
            isOnline = true,
            isValidated = true,
            isMetered = false,
            isVpn = false,
            transport = NetworkTransport.WIFI,
            networkHandle = 100L,
            dnsFingerprint = 111,
            generation = 0L
        )
    ): NetworkPolicy = NetworkPolicy(
        context = null,
        settingsStore = null,
        dns = dns,
        scope = scope,
        offlineDebounceMs = NetworkPolicy.OFFLINE_DEBOUNCE_MS,
        registerSystemCallback = false,
        allowLargeCellularProvider = allowLargeCellular,
        configuredPreloadModeProvider = preloadMode,
        initialSnapshotOverride = initialSnapshot
    )

    @Test
    fun `same network returning during debounce emits recovery and handoff waits time out correctly`() = runTest {
        val policy = testPolicy(this)
        val transition = async { policy.transitions.first() }
        runCurrent()
        policy.handleNetworkLost(100L)
        assertTrue(policy.isInHandoffOrOffline)
        assertFalse(policy.awaitOnline(0L))
        val waiter = async { policy.awaitOnline(100L) }
        advanceTimeBy(101L)
        runCurrent()
        assertFalse(waiter.await())

        policy.handleCapabilitiesUpdate(
            networkHandle = 100L, isOnline = true, isValidated = true, isMetered = false,
            isVpn = false, transport = NetworkTransport.WIFI, dnsFingerprint = 111
        )
        runCurrent()
        val event = transition.await()
        assertTrue(event.routeChanged)
        assertFalse(event.cameOnline)
        assertTrue(event.snapshot.isOnline)
        assertEquals(1L, event.snapshot.generation)
        assertEquals(1, policy.onlineRecoveryTick.value)
    }

    @Test
    fun `late onLost for old network never clobbers newly active network`() = runTest {
        val policy = testPolicy(this)

        // Switch from Wi-Fi (100L) to Ethernet (200L)
        policy.handleCapabilitiesUpdate(
            networkHandle = 200L,
            isOnline = true,
            isValidated = true,
            isMetered = false,
            isVpn = false,
            transport = NetworkTransport.ETHERNET,
            dnsFingerprint = 222
        )
        assertEquals(200L, policy.snapshotFlow.value.networkHandle)
        assertEquals(1L, policy.currentGeneration)

        // Stale onLost(100L) arrives after switch -> must be completely ignored!
        policy.handleNetworkLost(100L)
        advanceTimeBy(NetworkPolicy.OFFLINE_DEBOUNCE_MS + 500L)
        runCurrent()

        assertTrue(policy.isOnline)
        assertFalse(policy.isInHandoffOrOffline)
        assertFalse(policy.isMeteredNetwork())
        assertEquals(200L, policy.snapshotFlow.value.networkHandle)
        assertEquals(1L, policy.currentGeneration)
    }

    @Test
    fun `offline debounce absorbs sub-1200ms handoff without emitting offline blip`() = runTest {
        val policy = testPolicy(this)

        // Active Wi-Fi (100L) drops
        policy.handleNetworkLost(100L)
        assertTrue("Immediately in handoff grace so mirrors are not poisoned", policy.isInHandoffOrOffline)
        assertTrue("UI does not see offline blip before 1200ms", policy.isOnline)

        // Replacement VPN-over-Wi-Fi (300L) arrives after 600ms (< 1200ms)
        advanceTimeBy(600L)
        policy.handleCapabilitiesUpdate(
            networkHandle = 300L,
            isOnline = true,
            isValidated = true,
            isMetered = false,
            isVpn = true,
            transport = NetworkTransport.VPN_UNMETERED,
            dnsFingerprint = 333
        )
        advanceTimeBy(1_500L)
        runCurrent()

        assertTrue(policy.isOnline)
        assertFalse(policy.isInHandoffOrOffline)
        assertEquals(NetworkTransport.VPN_UNMETERED, policy.snapshotFlow.value.transport)
        assertEquals(300L, policy.snapshotFlow.value.networkHandle)
    }

    @Test
    fun `true offline drop past 1200ms flips offline and awaitOnline wakes on reconnect`() = runTest {
        val dns = CachedDns()
        val policy = testPolicy(this, dns = dns)

        policy.handleNetworkLost(100L)
        advanceTimeBy(NetworkPolicy.OFFLINE_DEBOUNCE_MS + 10L)
        runCurrent()

        assertFalse(policy.isOnline)
        assertTrue(policy.isInHandoffOrOffline)
        assertEquals(1L, dns.currentGeneration)

        val waiter = async { policy.awaitOnline(5_000L) }
        runCurrent()
        assertFalse(waiter.isCompleted)

        // Connectivity restores
        val transitionDeferred = async { policy.transitions.first() }
        runCurrent()
        policy.handleCapabilitiesUpdate(
            networkHandle = 400L,
            isOnline = true,
            isValidated = true,
            isMetered = false,
            isVpn = false,
            transport = NetworkTransport.WIFI,
            dnsFingerprint = 444
        )
        runCurrent()

        assertTrue(waiter.await())
        val transition = transitionDeferred.await()
        assertTrue(transition.cameOnline)
        assertEquals(1, policy.onlineRecoveryTick.value)
        assertEquals(2L, dns.currentGeneration)
    }

    @Test
    fun `vpn metering treats VPN over Wi-Fi or Ethernet as unmetered and VPN over Cellular as metered`() {
        // VPN over Ethernet without NOT_METERED flag -> unmetered
        assertFalse(
            resolveMeteredFromCapabilities(
                hasNotMetered = false,
                isVpn = true,
                hasEthernet = true,
                hasWifi = false,
                hasCellular = false,
                cmActiveMeteredFallback = true
            )
        )
        // VPN over Wi-Fi without NOT_METERED flag -> unmetered
        assertFalse(
            resolveMeteredFromCapabilities(
                hasNotMetered = false,
                isVpn = true,
                hasEthernet = false,
                hasWifi = true,
                hasCellular = false,
                cmActiveMeteredFallback = true
            )
        )
        // VPN over Cellular -> metered
        assertTrue(
            resolveMeteredFromCapabilities(
                hasNotMetered = false,
                isVpn = true,
                hasEthernet = false,
                hasWifi = false,
                hasCellular = true,
                cmActiveMeteredFallback = false
            )
        )
        assertEquals(
            NetworkTransport.VPN_UNMETERED,
            resolveTransportFromCapabilities(
                isOnline = true, isVpn = true, isMetered = false,
                hasEthernet = false, hasWifi = true, hasCellular = false
            )
        )
        assertEquals(
            NetworkTransport.VPN_METERED,
            resolveTransportFromCapabilities(
                isOnline = true, isVpn = true, isMetered = true,
                hasEthernet = false, hasWifi = false, hasCellular = true
            )
        )
    }

    @Test
    fun `linkProperties DNS change bumps generation, clears CachedDns, and emits routeChanged`() = runTest {
        val dns = CachedDns()
        val policy = testPolicy(this, dns = dns)

        val transitionDeferred = async { policy.transitions.first() }
        runCurrent()
        policy.handleLinkPropertiesUpdate(networkHandle = 100L, dnsFingerprint = 999)
        runCurrent()

        val transition = transitionDeferred.await()
        assertTrue(transition.routeChanged)
        assertFalse(transition.cameOnline)
        assertEquals(1L, policy.currentGeneration)
        assertEquals(1L, dns.currentGeneration)
    }

    @Test
    fun `cachedDns never returns cross-generation stale IPs after network switch`() {
        var now = 1_000L
        var shouldFail = false
        val addrV1 = listOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1)))
        val delegate = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (shouldFail) throw UnknownHostException("no route")
                return addrV1
            }
        }
        val cachedDns = CachedDns(
            ttlMs = CachedDns.DEFAULT_DNS_TTL_MS,
            clockMs = { now },
            delegate = delegate
        )
        assertEquals(2 * 60_000L, CachedDns.DEFAULT_DNS_TTL_MS)
        assertEquals(addrV1, cachedDns.lookup("animeheaven.me"))

        // Same generation stale fallback works within TTL + 60s
        now += CachedDns.DEFAULT_DNS_TTL_MS + 30_000L
        shouldFail = true
        assertEquals(addrV1, cachedDns.lookup("animeheaven.me"))

        // After network generation change, stale cross-generation IP must NEVER be returned!
        cachedDns.onNetworkChanged(newGeneration = 1L)
        try {
            cachedDns.lookup("animeheaven.me")
            fail("Expected UnknownHostException after cross-generation invalidation")
        } catch (_: UnknownHostException) {
            // Expected
        }
    }

    @Test
    fun `networkPolicy computes dynamic streaming windows, workers, cellular override, and escalated Watch Next`() = runTest {
        var allowCellular = false
        var mode = PreloadMode.AGGRESSIVE
        val policy = testPolicy(
            scope = this,
            allowLargeCellular = { allowCellular },
            preloadMode = { mode }
        )
        val mb = 1024L * 1024L

        // Unmetered Wi-Fi / LAN
        assertEquals(512L * mb, policy.activeStreamingAheadWindowBytes(lowRamDevice = false))
        assertEquals(256L * mb, policy.activeStreamingAheadWindowBytes(lowRamDevice = true))
        assertEquals(128L * mb, policy.activeStreamingPinAheadBytes(lowRamDevice = false))
        assertEquals(64L * mb, policy.activeStreamingPinAheadBytes(lowRamDevice = true))
        assertEquals(4, policy.activeStreamingWorkers(distinctHosts = 2))
        assertEquals(3, policy.activeStreamingWorkers(distinctHosts = 1))
        assertEquals(64L * mb, policy.nextEpisodeEscalatedBytes())

        mode = PreloadMode.BALANCED
        assertEquals(24L * mb, policy.nextEpisodeEscalatedBytes())
        mode = PreloadMode.AGGRESSIVE

        // Switch to metered Cellular (override OFF)
        policy.handleCapabilitiesUpdate(
            networkHandle = 500L,
            isOnline = true,
            isValidated = true,
            isMetered = true,
            isVpn = false,
            transport = NetworkTransport.CELLULAR
        )
        assertEquals(64L * mb, policy.activeStreamingAheadWindowBytes(lowRamDevice = false))
        assertEquals(32L * mb, policy.activeStreamingAheadWindowBytes(lowRamDevice = true))
        assertEquals(32L * mb, policy.activeStreamingPinAheadBytes(lowRamDevice = false))
        assertEquals(2, policy.activeStreamingWorkers(distinctHosts = 3))
        assertEquals(0L, policy.nextEpisodeEscalatedBytes())
        assertFalse(policy.shouldPreloadVideo())
        assertEquals(0L, policy.continueVideoBytes(0))
        assertEquals(0L, policy.backgroundContinuousBufferBytes())

        // Enable cellular override -> restores full-episode 512 MB window & Watch Next & startup budgets
        allowCellular = true
        assertEquals(512L * mb, policy.activeStreamingAheadWindowBytes(lowRamDevice = false))
        assertEquals(128L * mb, policy.activeStreamingPinAheadBytes(lowRamDevice = false))
        assertEquals(4, policy.activeStreamingWorkers(distinctHosts = 2))
        assertEquals(64L * mb, policy.nextEpisodeEscalatedBytes())
        assertTrue(policy.shouldPreloadVideo())
        assertEquals(8L * mb, policy.continueVideoBytes(0))
        assertEquals(128L * mb, policy.backgroundContinuousBufferBytes())
        assertTrue(policy.awaitInitialPath(timeoutMs = 100L).isOnline)
    }

    @Test
    fun `animeHeavenClient retries transient socket abort and HTTP 503 up to 3 attempts`() = runTest {
        val attempts = AtomicInteger(0)
        val okHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val attempt = attempts.incrementAndGet()
                when (attempt) {
                    1 -> throw SocketException("Connection reset by peer")
                    2 -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(503)
                        .message("Service Unavailable")
                        .body("retry".toResponseBody("text/plain".toMediaType()))
                        .build()
                    else -> Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("<html>ok</html>".toResponseBody("text/html".toMediaType()))
                        .build()
                }
            })
            .build()

        val client = AnimeHeavenClient(
            okHttpClient = okHttp,
            retryBackoffMs = longArrayOf(1L, 1L, 1L)
        )
        val html = client.fetchHtml("")
        assertEquals("<html>ok</html>", html)
        assertEquals(3, attempts.get())
    }

    @Test
    fun `animeHeavenClient fails fast on non-retryable HTTP 404 without wasting retries`() = runTest {
        val attempts = AtomicInteger(0)
        val okHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                attempts.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(404)
                    .message("Not Found")
                    .body("missing".toResponseBody("text/plain".toMediaType()))
                    .build()
            })
            .build()

        val client = AnimeHeavenClient(
            okHttpClient = okHttp,
            retryBackoffMs = longArrayOf(1L, 1L, 1L)
        )
        try {
            client.fetchHtml("anime.php?missing")
            fail("Expected IOException for HTTP 404")
        } catch (err: IOException) {
            assertTrue(err.message.orEmpty().contains("404"))
        }
        assertEquals(1, attempts.get())
    }

    @Test
    fun `animeHeavenClient retries fetchRandomAnimeId across EOFException`() = runTest {
        val attempts = AtomicInteger(0)
        val okHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val n = attempts.incrementAndGet()
                if (n == 1) throw EOFException("VPN tunnel dropped")
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://animeheaven.me/anime.php?abc123")
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
            })
            .build()

        val client = AnimeHeavenClient(
            okHttpClient = okHttp,
            retryBackoffMs = longArrayOf(1L, 1L, 1L)
        )
        assertEquals("abc123", client.fetchRandomAnimeId())
        assertEquals(2, attempts.get())
    }
}
