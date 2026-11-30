package me.animeheaven.tv.ui.screens.player

import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.room.DatabaseConfiguration
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.io.FileNotFoundException
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import me.animeheaven.tv.data.cache.ResilientLoadErrorHandlingPolicy
import me.animeheaven.tv.data.cache.WarmupEntryRegistry
import me.animeheaven.tv.data.local.AppDatabase
import me.animeheaven.tv.data.local.AppSettingsStore
import me.animeheaven.tv.data.local.BookmarkDao
import me.animeheaven.tv.data.local.SearchHistoryDao
import me.animeheaven.tv.data.local.WatchProgressDao
import me.animeheaven.tv.data.local.WatchProgressEntity
import me.animeheaven.tv.data.local.WebCacheDao
import me.animeheaven.tv.data.local.WebCacheEntity
import me.animeheaven.tv.data.network.AnimeHeavenClient
import me.animeheaven.tv.data.network.NetworkPolicy
import me.animeheaven.tv.data.network.NetworkSnapshot
import me.animeheaven.tv.data.network.NetworkTransport
import me.animeheaven.tv.data.network.SkipTimesClient
import me.animeheaven.tv.data.repository.AnimeHeavenRepository
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalCoroutinesApi::class)
class MirrorFailoverTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setupMain() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDownMain() {
        Dispatchers.resetMain()
    }

    @Test
    fun `mirror queue advances automatically on error until exhausted`() {
        val mirrors = listOf(
            "https://ct.animeheaven.me/video.mp4?ep1",
            "https://f1.animeheaven.me/video.mp4?ep1",
            "https://ck.animeheaven.me/video.mp4?ep1"
        )
        var queue = MirrorQueueState(sources = mirrors)

        assertEquals(1, queue.displayIndex)
        assertEquals(mirrors[0], queue.currentUrl)
        assertFalse(queue.exhausted)

        queue = queue.advanceOnError()
        assertEquals(2, queue.displayIndex)
        assertEquals(mirrors[1], queue.currentUrl)
        assertFalse(queue.exhausted)

        queue = queue.advanceOnError()
        assertEquals(3, queue.displayIndex)
        assertEquals(mirrors[2], queue.currentUrl)
        assertFalse(queue.exhausted)

        queue = queue.advanceOnError()
        assertTrue(queue.exhausted)
    }

    @Test
    fun `manual cycle wraps back to first mirror`() {
        val mirrors = listOf("https://m1/v.mp4", "https://m2/v.mp4")
        var queue = MirrorQueueState(sources = mirrors)

        queue = queue.cycleManual()
        assertEquals("https://m2/v.mp4", queue.currentUrl)

        queue = queue.cycleManual()
        assertEquals("https://m1/v.mp4", queue.currentUrl)
    }

    @Test
    fun `empty mirror list handles cycle safely`() {
        val queue = MirrorQueueState(sources = emptyList()).cycleManual()
        assertNull(queue.currentUrl)
        assertEquals(0, queue.displayIndex)
    }

    @Test
    fun `withRefreshedMirrorsKeepingActive preserves current playing URL while replacing stale fallbacks`() {
        val oldQueue = MirrorQueueState(
            sources = listOf("https://m1/old", "https://m2/old"),
            activeIndex = 0
        )
        val refreshed = oldQueue.withRefreshedMirrorsKeepingActive(
            listOf("https://m3/fresh", "https://m4/fresh")
        )
        assertEquals("https://m1/old", refreshed.currentUrl)
        assertEquals(listOf("https://m1/old", "https://m3/fresh", "https://m4/fresh"), refreshed.sources)
        assertFalse(refreshed.exhausted)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> stubNull(): T = null as T

    @Test
    fun `resilientLoadErrorHandlingPolicy fails fast on 401-403-410-ParserException and retries transient IO up to 8 times`() {
        var online = true
        val policy = ResilientLoadErrorHandlingPolicy { online }
        val dummySpec: DataSpec = stubNull()
        val loadEvent: LoadEventInfo = stubNull()
        val mediaLoad = MediaLoadData(C.DATA_TYPE_MEDIA)

        fun info(ex: IOException, count: Int) =
            LoadErrorHandlingPolicy.LoadErrorInfo(loadEvent, mediaLoad, ex, count)

        for (code in listOf(401, 403, 404, 410, 416)) {
            val httpEx = HttpDataSource.InvalidResponseCodeException(
                code, "err", null, emptyMap(), dummySpec, ByteArray(0)
            )
            assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(info(httpEx, 1)))
        }

        // Retryable 503 retries up to MAX_TRANSIENT_RETRIES then returns C.TIME_UNSET
        val http503 = HttpDataSource.InvalidResponseCodeException(
            503, "unavailable", null, emptyMap(), dummySpec, ByteArray(0)
        )
        assertEquals(250L, policy.getRetryDelayMsFor(info(http503, 1)))
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(info(http503, 9)))

        assertEquals(
            C.TIME_UNSET,
            policy.getRetryDelayMsFor(info(ParserException.createForMalformedContainer("bad", null), 1))
        )
        assertEquals(
            C.TIME_UNSET,
            policy.getRetryDelayMsFor(info(FileNotFoundException("gone"), 1))
        )

        // Transient IOException: smooth backoff for attempts 1..8, C.TIME_UNSET at 9
        assertEquals(250L, policy.getRetryDelayMsFor(info(SocketException("reset"), 1)))
        assertEquals(500L, policy.getRetryDelayMsFor(info(SocketException("reset"), 2)))
        assertEquals(1_000L, policy.getRetryDelayMsFor(info(SocketException("reset"), 3)))
        assertEquals(1_500L, policy.getRetryDelayMsFor(info(SocketException("reset"), 4)))
        assertEquals(2_000L, policy.getRetryDelayMsFor(info(SocketException("reset"), 5)))
        assertEquals(2_500L, policy.getRetryDelayMsFor(info(SocketException("reset"), 8)))
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(info(SocketException("reset"), 9)))

        // Offline retry uses brief wait backoff
        online = false
        assertEquals(400L, policy.getRetryDelayMsFor(info(SocketException("offline"), 1)))
        assertEquals(2_000L, policy.getRetryDelayMsFor(info(SocketException("offline"), 6)))
        assertEquals(ResilientLoadErrorHandlingPolicy.MAX_TRANSIENT_RETRIES, policy.getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA))
    }

    @Test
    fun `warmupEntryRegistry removes failed preloaded source before release so take never returns dead source`() {
        val registry = WarmupEntryRegistry<Any>(maxEntries = 2, resumeToleranceMs = 5_000L)
        val sourceA = Any()
        val sourceB = Any()

        registry.put("ep1", "ep:ep1:100", 10_000L, sourceA)
        registry.put("ep2", "ep:ep2:200", 0L, sourceB)
        assertEquals(2, registry.size())

        // Simulate onPreloadError removing sourceA
        assertTrue(registry.removeBySource(sourceA))
        assertEquals(1, registry.size())
        val (takenA, mismatchA) = registry.takeMatching("ep1", "ep:ep1:100", 10_000L)
        assertNull(takenA)
        assertNull(mismatchA)

        // Healthy sourceB still hands off cleanly
        val (takenB, mismatchB) = registry.takeMatching("ep2", "ep:ep2:200", 2_000L)
        assertSame(sourceB, takenB)
        assertNull(mismatchB)
    }

    @Test
    fun `seekScrubController accumulates rapid seeks without snap-back and accelerates on sustained holds`() {
        val ctrl = SeekScrubController()
        val duration = 1_440_000L // 24:00
        var now = 10_000L

        // Press Right 3 times rapidly while ExoPlayer still reports stale pos = 60_000L
        val s1 = ctrl.stepSeek(60_000L, duration, +10_000L, now)
        assertEquals(70_000L, s1.targetPositionMs)
        assertEquals("+10s • 1:10", s1.feedbackLabel)

        now += 100L
        val s2 = ctrl.stepSeek(60_000L, duration, +10_000L, now)
        assertEquals(80_000L, s2.targetPositionMs)
        assertEquals("+20s • 1:20", s2.feedbackLabel)

        now += 100L
        val s3 = ctrl.stepSeek(60_000L, duration, +10_000L, now)
        assertEquals(90_000L, s3.targetPositionMs)
        assertEquals("+30s • 1:30", s3.feedbackLabel)

        // 4th consecutive hold accelerates to 20s steps
        now += 100L
        val s4 = ctrl.stepSeek(60_000L, duration, +10_000L, now)
        assertEquals(110_000L, s4.targetPositionMs)
        assertEquals(50_000L, s4.accumulatedDeltaMs)

        // During debounce, polling stale 60_000L NEVER snaps back!
        assertEquals(
            110_000L,
            ctrl.resolvePolledPosition(
                playerPositionMs = 60_000L,
                isBuffering = false,
                isDebouncePending = true,
                nowElapsedMs = now + 50L
            )
        )

        // Commit seek at 110_000L -> polling stale 60_000L during grace still displays 110_000L
        now += 180L
        ctrl.markSeekCommitted(110_000L, now)
        assertEquals(
            110_000L,
            ctrl.resolvePolledPosition(
                playerPositionMs = 60_000L,
                isBuffering = true,
                isDebouncePending = false,
                nowElapsedMs = now + 500L
            )
        )

        // Once ExoPlayer arrives near target (109_500L), pending seek clears smoothly
        assertEquals(
            109_500L,
            ctrl.resolvePolledPosition(
                playerPositionMs = 109_500L,
                isBuffering = false,
                isDebouncePending = false,
                nowElapsedMs = now + 700L
            )
        )
        assertNull(ctrl.pendingSeekTargetMs)

        // Reversing direction resets accumulation & step size back to 10s
        val rev = ctrl.stepSeek(109_500L, duration, -10_000L, now + 800L)
        assertEquals(99_500L, rev.targetPositionMs)
        assertEquals(-10_000L, rev.accumulatedDeltaMs)
        assertNotNull(ctrl.pendingSeekTargetMs)
    }

    private fun buildFakeSettingsStore(): AppSettingsStore {
        val values = HashMap<String, Any?>()
        val editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "putString", "putBoolean", "putInt", "putLong" -> {
                    values[args[0] as String] = args[1]
                    proxy
                }
                "apply", "commit" -> if (method.returnType == Boolean::class.javaPrimitiveType) true else null
                else -> proxy
            }
        } as SharedPreferences.Editor
        val prefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getString" -> (values[args[0] as String] as? String) ?: (args[1] as? String)
                "getBoolean" -> (values[args[0] as String] as? Boolean) ?: (args[1] as Boolean)
                "getInt" -> (values[args[0] as String] as? Int) ?: (args[1] as Int)
                "edit" -> editor
                else -> null
            }
        } as SharedPreferences
        val ctx = object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
        return AppSettingsStore(ctx)
    }

    private fun buildFakeDatabase(): AppDatabase {
        val webCache = HashMap<String, WebCacheEntity>()
        val progress = HashMap<String, WatchProgressEntity>()
        val bookmarkDao = Proxy.newProxyInstance(
            BookmarkDao::class.java.classLoader,
            arrayOf(BookmarkDao::class.java)
        ) { _, _, _ -> null } as BookmarkDao
        val searchDao = Proxy.newProxyInstance(
            SearchHistoryDao::class.java.classLoader,
            arrayOf(SearchHistoryDao::class.java)
        ) { _, _, _ -> null } as SearchHistoryDao
        val progressDao = Proxy.newProxyInstance(
            WatchProgressDao::class.java.classLoader,
            arrayOf(WatchProgressDao::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getByEpisodeKey" -> progress[args[0] as String]
                "upsert" -> {
                    val entity = args[0] as WatchProgressEntity
                    progress[entity.episodeKey] = entity
                    Unit
                }
                else -> null
            }
        } as WatchProgressDao
        val webDao = Proxy.newProxyInstance(
            WebCacheDao::class.java.classLoader,
            arrayOf(WebCacheDao::class.java)
        ) { _, method, args ->
            when (method.name) {
                "get" -> webCache[args[0] as String]
                "upsert" -> {
                    val e = args[0] as WebCacheEntity
                    webCache[e.cacheKey] = e
                    Unit
                }
                "delete" -> {
                    webCache.remove(args[0] as String)
                    Unit
                }
                else -> null
            }
        } as WebCacheDao
        return object : AppDatabase() {
            override fun bookmarkDao(): BookmarkDao = bookmarkDao
            override fun watchProgressDao(): WatchProgressDao = progressDao
            override fun searchHistoryDao(): SearchHistoryDao = searchDao
            override fun webCacheDao(): WebCacheDao = webDao
            override fun clearAllTables() = Unit
            override fun createInvalidationTracker(): InvalidationTracker = stubNull()
            override fun createOpenHelper(config: DatabaseConfiguration): SupportSQLiteOpenHelper = stubNull()
        }
    }

    private fun gateHtml(vararg urls: String): String {
        val sources = urls.joinToString("\n") { """<source src="$it" type="video/mp4">""" }
        return """
            <html><body>
            <div class="linetitle3"><a href="anime.php?show1">Test Show</a> Episode 1</div>
            <video id="vid">$sources</video>
            </body></html>
        """.trimIndent()
    }

    private fun buildTestPlayerEnv(
        scope: TestScope,
        gateHtmlProvider: (attempt: Int) -> String,
        initialOnline: Boolean = true,
        clockMs: () -> Long = { 100_000L }
    ): Triple<PlayerViewModel, NetworkPolicy, AtomicInteger> {
        val gateCalls = AtomicInteger(0)
        val okHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val url = chain.request().url.toString()
                val body = if ("gate.php" in url) {
                    gateHtmlProvider(gateCalls.incrementAndGet())
                } else {
                    """{"data":{"Media":{"idMal":null}}}"""
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("text/html".toMediaType()))
                    .build()
            })
            .build()
        val policy = NetworkPolicy(
            context = null,
            settingsStore = null,
            scope = scope,
            registerSystemCallback = false,
            initialSnapshotOverride = NetworkSnapshot(
                isOnline = initialOnline,
                isValidated = initialOnline,
                isMetered = !initialOnline,
                isVpn = false,
                transport = if (initialOnline) NetworkTransport.WIFI else NetworkTransport.NONE,
                networkHandle = if (initialOnline) 10L else 0L,
                dnsFingerprint = 1,
                generation = 0L
            )
        )
        val client = AnimeHeavenClient(okHttp, policy, retryBackoffMs = longArrayOf(1L, 1L, 1L))
        val repo = AnimeHeavenRepository(client, buildFakeDatabase(), networkGenerationProvider = { policy.currentGeneration })
        val settings = buildFakeSettingsStore()
        val skipClient = SkipTimesClient(okHttp, networkPolicy = policy)
        val vm = PlayerViewModel(
            repository = repo,
            settingsStore = settings,
            skipTimesClient = skipClient,
            initialEpisodeKey = "ep_test_1",
            initialAnimeId = "show1",
            initialAnimeTitle = "Test Show",
            initialCoverUrl = "",
            progressScope = scope,
            videoCacheManager = null,
            preloader = null,
            networkPolicy = policy,
            clockMs = clockMs
        )
        return Triple(vm, policy, gateCalls)
    }

    private suspend fun TestScope.awaitState(
        timeoutMs: Long = 3_000L,
        predicate: () -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            advanceUntilIdle()
            if (predicate()) return
            Thread.sleep(10L)
        }
        advanceUntilIdle()
    }

    @Test
    fun `playerViewModel recovers single-mirror stalls, resets attemptedFreshGate on playback start, and preserves retry position`() = runTest {
        var now = 100_000L
        val (vm, _, gateCalls) = buildTestPlayerEnv(
            scope = this,
            gateHtmlProvider = { n -> gateHtml("https://cdn.example/ep1_v$n.mp4") },
            clockMs = { now }
        )
        awaitState { gateCalls.get() >= 1 && !vm.uiState.value.isLoading }
        assertEquals(1, gateCalls.get())
        assertEquals("https://cdn.example/ep1_v1.mp4", vm.uiState.value.mirrorState.currentUrl)

        // Single-mirror stall at 42_000ms must trigger fresh gate refresh at 42_000ms!
        vm.onBufferingStallDetected(42_000L)
        awaitState { gateCalls.get() >= 2 && !vm.uiState.value.isLoading }
        assertEquals(2, gateCalls.get())
        assertEquals("https://cdn.example/ep1_v2.mp4", vm.uiState.value.mirrorState.currentUrl)
        assertEquals(42_000L, vm.uiState.value.initialResumePositionMs)

        // Playback starts -> resets attemptedFreshGate so future HTTP 403 refresh works cleanly!
        vm.onPlaybackStarted()
        now += PlayerViewModel.FRESH_GATE_COOLDOWN_MS + 1_000L
        vm.onMirrorPlaybackError(currentPositionMs = 95_000L, errorCode = 2004, isHttpAuthOrExpired = true)
        awaitState { gateCalls.get() >= 3 && !vm.uiState.value.isLoading }
        assertEquals(3, gateCalls.get())
        assertEquals("https://cdn.example/ep1_v3.mp4", vm.uiState.value.mirrorState.currentUrl)
        assertEquals(95_000L, vm.uiState.value.initialResumePositionMs)

        // Manual retryCurrentEpisode preserves lastKnownPositionMs (120_000ms)!
        vm.updateBoosterProgress(120_000L, 1_440_000L, 140_000L)
        vm.retryCurrentEpisode()
        awaitState { gateCalls.get() >= 4 && !vm.uiState.value.isLoading && vm.uiState.value.skipTimesResolved }
        assertEquals(4, gateCalls.get())
        assertEquals(120_000L, vm.uiState.value.initialResumePositionMs)
    }

    @Test
    fun `playerViewModel enters non-destructive reconnecting state offline and auto-resumes at exact playhead on reconnect`() = runTest {
        val (vm, policy, gateCalls) = buildTestPlayerEnv(
            scope = this,
            gateHtmlProvider = { n -> gateHtml("https://m1.example/v$n.mp4", "https://m2.example/v$n.mp4") }
        )
        awaitState { gateCalls.get() >= 1 && !vm.uiState.value.isLoading }
        assertEquals(1, gateCalls.get())
        assertEquals("https://m1.example/v1.mp4", vm.uiState.value.mirrorState.currentUrl)

        // Drop network -> enters handoff/offline
        policy.handleNetworkLost(10L)
        vm.onMirrorPlaybackError(currentPositionMs = 77_000L)
        assertTrue(vm.uiState.value.isReconnecting)
        assertNull(vm.uiState.value.errorMessage)
        assertEquals("https://m1.example/v1.mp4", vm.uiState.value.mirrorState.currentUrl)

        // Network goes truly offline, then comes back online -> auto-recovers at 77_000ms!
        testScheduler.advanceTimeBy(NetworkPolicy.OFFLINE_DEBOUNCE_MS + 100L)
        testScheduler.runCurrent()
        assertFalse(policy.isOnline)

        policy.handleCapabilitiesUpdate(
            networkHandle = 20L,
            isOnline = true,
            isValidated = true,
            isMetered = false,
            isVpn = false,
            transport = NetworkTransport.WIFI
        )
        awaitState { gateCalls.get() >= 2 && !vm.uiState.value.isLoading && vm.uiState.value.skipTimesResolved }

        assertFalse(vm.uiState.value.isReconnecting)
        assertNull(vm.uiState.value.errorMessage)
        assertEquals(2, gateCalls.get())
        assertEquals(77_000L, vm.uiState.value.initialResumePositionMs)
        assertEquals("https://m1.example/v2.mp4", vm.uiState.value.mirrorState.currentUrl)
    }

    @Test
    fun `playerViewModel resumes after same network returns during handoff debounce`() = runTest {
        val (vm, policy, gateCalls) = buildTestPlayerEnv(
            scope = this,
            gateHtmlProvider = { n -> gateHtml("https://m1.example/v$n.mp4") }
        )
        awaitState { gateCalls.get() == 1 && !vm.uiState.value.isLoading }
        policy.handleNetworkLost(10L)
        vm.onMirrorPlaybackError(currentPositionMs = 77_000L)
        assertTrue(vm.uiState.value.isReconnecting)

        policy.handleCapabilitiesUpdate(
            networkHandle = 10L, isOnline = true, isValidated = true, isMetered = false,
            isVpn = false, transport = NetworkTransport.WIFI, dnsFingerprint = 1
        )
        awaitState { gateCalls.get() >= 2 && !vm.uiState.value.isLoading && !vm.uiState.value.isReconnecting }
        assertFalse(vm.uiState.value.isReconnecting)
        assertEquals(2, gateCalls.get())
        assertEquals(77_000L, vm.uiState.value.initialResumePositionMs)

        vm.updateBoosterProgress(positionMs = 0L, durationMs = 1_440_000L)
        vm.retryCurrentEpisode()
        awaitState { gateCalls.get() >= 3 && !vm.uiState.value.isLoading }
        assertEquals(0L, vm.uiState.value.initialResumePositionMs)
    }
}
