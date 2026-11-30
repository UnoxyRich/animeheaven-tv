package me.animeheaven.tv.data.cache

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.FileNotFoundException

/**
 * Media3 [LoadErrorHandlingPolicy] tailored for live network/VPN handoffs:
 * - Fails fast ([C.TIME_UNSET]) on expired/IP-bound HTTP 401/403/404/410/416 and [ParserException]
 *   so [me.animeheaven.tv.ui.screens.player.PlayerViewModel] refreshes `gate.php` immediately.
 * - Rides smoothly through transient socket/DNS/VPN handoff errors for up to 8 retries (~13.75s).
 */
@OptIn(UnstableApi::class)
class ResilientLoadErrorHandlingPolicy(
    private val isOnlineProvider: () -> Boolean
) : DefaultLoadErrorHandlingPolicy(MAX_TRANSIENT_RETRIES) {

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val cause = loadErrorInfo.exception
        if (cause is HttpDataSource.InvalidResponseCodeException) {
            when (cause.responseCode) {
                401, 403, 404, 410, 416 -> return C.TIME_UNSET
                429, 500, 502, 503, 504 -> {
                    if (loadErrorInfo.errorCount > MAX_TRANSIENT_RETRIES) return C.TIME_UNSET
                    return backoffMs(loadErrorInfo.errorCount)
                }
            }
        }
        if (cause is ParserException || cause is FileNotFoundException) {
            return C.TIME_UNSET
        }
        if (loadErrorInfo.errorCount > MAX_TRANSIENT_RETRIES) return C.TIME_UNSET
        return if (!isOnlineProvider()) {
            minOf(2_000L, 400L * loadErrorInfo.errorCount)
        } else {
            backoffMs(loadErrorInfo.errorCount)
        }
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int = MAX_TRANSIENT_RETRIES

    private fun backoffMs(errorCount: Int): Long = when (errorCount) {
        1 -> 250L
        2 -> 500L
        3 -> 1_000L
        4 -> 1_500L
        5 -> 2_000L
        else -> 2_500L
    }

    companion object {
        const val MAX_TRANSIENT_RETRIES = 8 // ~13.75s total handoff tolerance
    }
}
