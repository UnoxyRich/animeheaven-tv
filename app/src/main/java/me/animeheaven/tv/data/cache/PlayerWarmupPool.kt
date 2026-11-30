package me.animeheaven.tv.data.cache

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRendererCapabilitiesList
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.preload.PreloadException
import androidx.media3.exoplayer.source.preload.PreloadMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import kotlin.math.abs

/**
 * Pure-Kotlin LRU registry of warmed media sources so preload error removal and cache-key/resume
 * matching can be shared by [PlayerWarmupPool] and unit-tested deterministically on JVM.
 */
internal class WarmupEntryRegistry<S : Any>(
    private val maxEntries: Int = 2,
    private val resumeToleranceMs: Long = 5_000L
) {
    data class Entry<S>(
        val episodeKey: String,
        val cacheKey: String,
        val resumePositionMs: Long,
        val source: S
    )

    private val entries = LinkedHashMap<String, Entry<S>>(maxEntries + 2, 0.75f, true)

    fun hasMatching(episodeKey: String, cacheKey: String, resumePositionMs: Long): Boolean {
        val existing = entries[episodeKey] ?: return false
        return existing.cacheKey == cacheKey &&
            abs(existing.resumePositionMs - resumePositionMs) <= resumeToleranceMs
    }

    fun put(episodeKey: String, cacheKey: String, resumePositionMs: Long, source: S): List<S> {
        val evicted = mutableListOf<S>()
        entries.remove(episodeKey)?.let { evicted.add(it.source) }
        while (entries.size >= maxEntries) {
            val oldestKey = entries.keys.firstOrNull() ?: break
            entries.remove(oldestKey)?.let { evicted.add(it.source) }
        }
        entries[episodeKey] = Entry(episodeKey, cacheKey, resumePositionMs.coerceAtLeast(0L), source)
        return evicted
    }

    fun takeMatching(
        episodeKey: String,
        cacheKey: String,
        resumePositionMs: Long
    ): Pair<S?, S?> {
        val entry = entries.remove(episodeKey) ?: return null to null
        val matches = entry.cacheKey == cacheKey &&
            abs(entry.resumePositionMs - resumePositionMs) <= resumeToleranceMs
        return if (matches) entry.source to null else null to entry.source
    }

    fun removeByKey(episodeKey: String): S? = entries.remove(episodeKey)?.source

    fun removeBySource(source: S): Boolean {
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value.source === source) {
                iter.remove()
                return true
            }
        }
        return false
    }

    fun clearAll(): List<S> = entries.values.map { it.source }.also { entries.clear() }

    fun size(): Int = entries.size
}

/**
 * Lightweight Media3 1.5.1 [PreloadMediaSource] pool that pre-demuxes `moov` metadata, selects
 * tracks, and fills ~6 seconds of encoded samples from `SimpleCache` on a shared playback looper
 * WITHOUT allocating any extra hardware `MediaCodec` video decoders (safe for low-RAM TV sticks).
 */
@OptIn(UnstableApi::class)
class PlayerWarmupPool(
    context: Context,
    private val mediaSourceFactory: MediaSource.Factory
) {
    private val appContext = context.applicationContext
    private val playbackThread = HandlerThread("ah-exo-playback", Process.THREAD_PRIORITY_AUDIO).apply {
        start()
    }
    val playbackLooper: Looper = playbackThread.looper
    private val preloadHandler = Handler(playbackLooper)

    private val lock = Any()
    private val registry = WarmupEntryRegistry<PreloadMediaSource>(
        maxEntries = MAX_WARMED_SOURCES,
        resumeToleranceMs = RESUME_TOLERANCE_MS
    )

    private val preloadFactory: PreloadMediaSource.Factory by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val bandwidthMeter = DefaultBandwidthMeter.getSingletonInstance(appContext)
        val trackSelector = DefaultTrackSelector(appContext).apply {
            init({}, bandwidthMeter)
        }
        val renderersFactory = DefaultRenderersFactory(appContext)
            .setEnableDecoderFallback(true)
            .forceEnableMediaCodecAsynchronousQueueing()
        val capabilities = DefaultRendererCapabilitiesList.Factory(renderersFactory)
            .createRendererCapabilitiesList()
            .rendererCapabilities
        val allocator = DefaultAllocator(true, 64 * 1024)
        val control = object : PreloadMediaSource.PreloadControl {
            override fun onSourcePrepared(mediaSource: PreloadMediaSource): Boolean = true

            override fun onTracksSelected(mediaSource: PreloadMediaSource): Boolean = true

            override fun onContinueLoadingRequested(
                mediaSource: PreloadMediaSource,
                bufferedDurationUs: Long
            ): Boolean = bufferedDurationUs < TARGET_PRELOAD_DURATION_US

            override fun onUsedByPlayer(mediaSource: PreloadMediaSource) = Unit

            override fun onPreloadError(error: PreloadException, mediaSource: PreloadMediaSource) {
                // Remove failed entry before releasing so takePreparedSource never hands ExoPlayer a dead source
                synchronized(lock) {
                    registry.removeBySource(mediaSource)
                }
                releaseSourceOnLooper(mediaSource)
            }
        }
        PreloadMediaSource.Factory(
            mediaSourceFactory,
            control,
            trackSelector,
            bandwidthMeter,
            capabilities,
            allocator,
            playbackLooper
        )
    }

    fun preloadEpisode(
        episodeKey: String,
        url: String,
        cacheKey: String,
        resumePositionMs: Long = 0L
    ) {
        if (episodeKey.isBlank() || url.isBlank() || cacheKey.isBlank()) return
        synchronized(lock) {
            if (registry.hasMatching(episodeKey, cacheKey, resumePositionMs)) {
                return
            }
        }
        preloadHandler.post {
            runCatching {
                val mediaItem = MediaItem.Builder()
                    .setUri(url)
                    .setMediaId(episodeKey)
                    .setCustomCacheKey(cacheKey)
                    .build()
                val source = preloadFactory.createMediaSource(mediaItem)
                val evicted = synchronized(lock) {
                    registry.put(episodeKey, cacheKey, resumePositionMs, source)
                }
                evicted.forEach { runCatching { it.releasePreloadMediaSource() } }
                source.preload(resumePositionMs.coerceAtLeast(0L) * 1000L)
            }
        }
    }

    fun takePreparedSource(
        episodeKey: String,
        cacheKey: String,
        resumePositionMs: Long
    ): PreloadMediaSource? {
        if (episodeKey.isBlank()) return null
        val (matched, mismatched) = synchronized(lock) {
            registry.takeMatching(episodeKey, cacheKey, resumePositionMs)
        }
        mismatched?.let { releaseSourceOnLooper(it) }
        return matched
    }

    fun releaseEpisode(episodeKey: String) {
        val removed = synchronized(lock) { registry.removeByKey(episodeKey) } ?: return
        releaseSourceOnLooper(removed)
    }

    fun releaseAll() {
        val toRelease = synchronized(lock) { registry.clearAll() }
        if (toRelease.isNotEmpty()) {
            preloadHandler.post {
                toRelease.forEach { runCatching { it.releasePreloadMediaSource() } }
            }
        }
    }

    private fun releaseSourceOnLooper(source: PreloadMediaSource) {
        preloadHandler.post {
            runCatching { source.releasePreloadMediaSource() }
        }
    }

    companion object {
        private const val TARGET_PRELOAD_DURATION_US = 6_000_000L
        private const val RESUME_TOLERANCE_MS = 5_000L
        private const val MAX_WARMED_SOURCES = 2
    }
}
