package me.animeheaven.tv

import android.os.SystemClock
import android.view.SurfaceView
import android.view.ViewGroup
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the real site, gate, cache data source, decoder and rendered video on the CI emulator. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class LivePlaybackTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun playsEpisodeOneAtDoubleSpeedForOneMinute() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as AnimeHeavenApplication
        val container = app.container
        val cache = container.videoCacheManager

        // Resolve the episode from the live detail page, rather than freezing an expiring CDN URL.
        val stream = runBlocking {
            withTimeout(90_000L) {
                val detail = container.repository.getAnimeDetail("bzr2a", forceRefresh = true)
                assertEquals("Gushing over Magical Girls", detail.title)
                val episode = detail.episodes.firstOrNull { it.numberLabel.trim() == "1" }
                assertNotNull("Episode 1 missing from live detail page", episode)
                container.repository.resolveEpisodeStream(episode!!.key, animeId = detail.id, forceRefresh = true)
            }
        }
        assertTrue("No live episode mirrors were returned", stream.videoSources.isNotEmpty())
        runBlocking { cache.probeMirrorsForPlayback(stream.videoSources, maxWaitMs = 5_000L) }
        val url = cache.mirrorHealthTracker.rankMirrors(stream.videoSources).first()

        lateinit var surface: SurfaceView
        instrumentation.runOnMainSync {
            surface = SurfaceView(composeRule.activity)
            composeRule.activity.addContentView(surface, ViewGroup.LayoutParams(320, 180))
        }
        val surfaceDeadline = SystemClock.elapsedRealtime() + 15_000L
        while (!surface.holder.surface.isValid && SystemClock.elapsedRealtime() < surfaceDeadline) {
            Thread.sleep(100L)
        }
        assertTrue("Emulator did not create a video surface", surface.holder.surface.isValid)

        lateinit var player: ExoPlayer
        val lastVideoFrameUs = AtomicLong(-1L)
        instrumentation.runOnMainSync {
            val item = MediaItem.Builder()
                .setMediaId(stream.episodeKey)
                .setUri(url)
                .setCustomCacheKey(cache.resolveCacheKey(stream.episodeKey, url))
                .build()
            player = ExoPlayer.Builder(composeRule.activity)
                .setMediaSourceFactory(cache.buildProgressiveMediaSourceFactory())
                .setLoadControl(cache.buildFastLoadControl())
                .build()
            player.setVideoSurfaceView(surface)
            player.setVideoFrameMetadataListener { presentationTimeUs, _, _, _ ->
                lastVideoFrameUs.updateAndGet { previous -> maxOf(previous, presentationTimeUs) }
            }
            // ProgressiveMediaSource.Factory does not apply MediaItem clipping metadata.
            // Wrap the actual source so the renderer cannot play beyond 60 seconds.
            val source = cache.buildProgressiveMediaSourceFactory().createMediaSource(item)
            player.setMediaSource(ClippingMediaSource(source, 0L, 60_000_000L))
            player.setPlaybackSpeed(2f)
            player.prepare()
        }

        try {
            val readyDeadline = SystemClock.elapsedRealtime() + 90_000L
            var ready = false
            var clipDurationMs = 0L
            var prepareFailure: String? = null
            while (!ready && prepareFailure == null && SystemClock.elapsedRealtime() < readyDeadline) {
                instrumentation.runOnMainSync {
                    ready = player.playbackState == Player.STATE_READY
                    clipDurationMs = player.duration
                    prepareFailure = player.playerError?.let { "${it.errorCodeName}: ${it.message}" }
                }
                if (!ready && prepareFailure == null) Thread.sleep(100L)
            }
            assertTrue("Could not prepare live clip: $prepareFailure", ready)
            // Refuse to start playback unless the source really is clipped to one minute.
            assertEquals("Live source must be clipped before playback starts", 60_000L, clipDurationMs)
            instrumentation.runOnMainSync { player.play() }
            val deadline = SystemClock.elapsedRealtime() + 150_000L
            var maximumPositionMs = 0L
            var renderedFrames = 0
            var ended = false
            var failure: String? = null
            var speed = 0f
            while (!ended && failure == null && SystemClock.elapsedRealtime() < deadline) {
                instrumentation.runOnMainSync {
                    maximumPositionMs = maxOf(maximumPositionMs, player.currentPosition)
                    player.videoDecoderCounters?.let {
                        it.ensureUpdated()
                        renderedFrames = maxOf(renderedFrames, it.renderedOutputBufferCount)
                    }
                    ended = player.playbackState == Player.STATE_ENDED
                    failure = player.playerError?.let { "${it.errorCodeName}: ${it.message}" }
                    speed = player.playbackParameters.speed
                }
                if (!ended && failure == null) Thread.sleep(250L)
            }
            println("Live playback: ended=$ended positionMs=$maximumPositionMs speed=$speed renderedFrames=$renderedFrames lastVideoFrameUs=${lastVideoFrameUs.get()} failure=$failure")
            assertTrue("Live playback failed: $failure", failure == null)
            assertTrue("Live playback did not finish the 60-second clip", ended)
            assertTrue("Playback did not reach the end of the first minute: $maximumPositionMs", maximumPositionMs >= 58_000L)
            // The clock may advance slightly past the timeline endpoint before the ended
            // callback; verify the actual video presentation timestamps instead.
            assertTrue("Playback clock exceeded the clip: $maximumPositionMs", maximumPositionMs <= 61_000L)
            assertTrue("Video decoder did not render any frames", renderedFrames > 0)
            assertTrue("Video frames did not reach the last two seconds", lastVideoFrameUs.get() >= 58_000_000L)
            assertTrue("Video frame exceeded the first minute: ${lastVideoFrameUs.get()}", lastVideoFrameUs.get() < 60_000_000L)
            assertEquals(2f, speed, 0.01f)
        } finally {
            instrumentation.runOnMainSync {
                player.release()
                (surface.parent as? ViewGroup)?.removeView(surface)
            }
        }
    }
}
