package me.animeheaven.tv.ui.screens.player

import kotlin.math.abs
import kotlin.math.sign
import me.animeheaven.tv.ui.components.formatDurationMs

data class SeekStepResult(
    val targetPositionMs: Long,
    val appliedDeltaMs: Long,
    val accumulatedDeltaMs: Long,
    val feedbackLabel: String
)

/**
 * Pure-Kotlin coalesced scrubbing accumulator and snap-back guard for TV D-pad & remote seeking.
 *
 * - Accumulates rapid steps off [pendingSeekTargetMs] instead of stale pre-seek ExoPlayer positions.
 * - Smoothly accelerates step sizes on sustained holds (10s -> 20s -> 30s) and resets cleanly when
 *   reversing direction or after feedback clears.
 * - Shields the displayed timeline from snapping back to stale `exoPlayer.currentPosition` while a
 *   debounced or in-flight seek is settling.
 */
class SeekScrubController {
    var pendingSeekTargetMs: Long? = null
        private set

    var pendingSeekDeadlineMs: Long = 0L
        private set

    var accumulatedSeekDeltaMs: Long = 0L
        private set

    private var consecutiveSteps: Int = 0
    private var lastDirection: Int = 0
    private var lastStepAtElapsedMs: Long = 0L

    fun stepSeek(
        currentPlayerPositionMs: Long,
        durationMs: Long,
        rawDeltaMs: Long,
        nowElapsedMs: Long,
        accelerateOnHold: Boolean = true
    ): SeekStepResult {
        val dir = rawDeltaMs.sign
        if (dir == 0) {
            val base = pendingSeekTargetMs ?: currentPlayerPositionMs.coerceAtLeast(0L)
            return SeekStepResult(base, 0L, accumulatedSeekDeltaMs, formatSeekFeedback(accumulatedSeekDeltaMs, base))
        }
        val staleStreak = lastStepAtElapsedMs > 0L && (nowElapsedMs - lastStepAtElapsedMs) > STREAK_TIMEOUT_MS
        if (dir != lastDirection || staleStreak) {
            accumulatedSeekDeltaMs = 0L
            consecutiveSteps = 0
            lastDirection = dir
        }
        consecutiveSteps++
        lastStepAtElapsedMs = nowElapsedMs

        val effectiveStepMagnitude = if (accelerateOnHold && abs(rawDeltaMs) == BASE_STEP_MS) {
            when {
                consecutiveSteps <= 3 -> 10_000L
                consecutiveSteps <= 8 -> 20_000L
                else -> 30_000L
            }
        } else {
            abs(rawDeltaMs)
        }
        val effectiveDelta = effectiveStepMagnitude * dir

        val base = pendingSeekTargetMs ?: currentPlayerPositionMs.coerceAtLeast(0L)
        val clampedTarget = (base + effectiveDelta).coerceAtLeast(0L).let {
            if (durationMs > 0L) it.coerceAtMost(durationMs) else it
        }
        val actualApplied = clampedTarget - base
        accumulatedSeekDeltaMs += if (actualApplied != 0L) actualApplied else effectiveDelta
        pendingSeekTargetMs = clampedTarget
        // Push deadline out while user is still actively scrubbing so polling never snaps back
        pendingSeekDeadlineMs = nowElapsedMs + SEEK_SETTLE_GRACE_MS

        return SeekStepResult(
            targetPositionMs = clampedTarget,
            appliedDeltaMs = actualApplied,
            accumulatedDeltaMs = accumulatedSeekDeltaMs,
            feedbackLabel = formatSeekFeedback(accumulatedSeekDeltaMs, clampedTarget)
        )
    }

    fun markSeekCommitted(targetMs: Long, nowElapsedMs: Long) {
        val clamped = targetMs.coerceAtLeast(0L)
        pendingSeekTargetMs = clamped
        pendingSeekDeadlineMs = nowElapsedMs + SEEK_SETTLE_GRACE_MS
    }

    fun resolvePolledPosition(
        playerPositionMs: Long,
        isBuffering: Boolean,
        isDebouncePending: Boolean,
        nowElapsedMs: Long
    ): Long {
        val target = pendingSeekTargetMs ?: return playerPositionMs.coerceAtLeast(0L)
        if (isDebouncePending) {
            return target
        }
        val arrived = abs(playerPositionMs - target) <= SEEK_ARRIVAL_TOLERANCE_MS
        val settledPastGrace = !isBuffering && nowElapsedMs >= pendingSeekDeadlineMs
        val hardExpired = nowElapsedMs >= pendingSeekDeadlineMs + SEEK_HARD_EXPIRY_EXTRA_MS
        if (arrived || settledPastGrace || hardExpired) {
            pendingSeekTargetMs = null
            pendingSeekDeadlineMs = 0L
            return playerPositionMs.coerceAtLeast(0L)
        }
        return target
    }

    fun resetAccumulation() {
        accumulatedSeekDeltaMs = 0L
        consecutiveSteps = 0
        lastDirection = 0
        lastStepAtElapsedMs = 0L
    }

    fun resetAll() {
        pendingSeekTargetMs = null
        pendingSeekDeadlineMs = 0L
        resetAccumulation()
    }

    companion object {
        const val BASE_STEP_MS = 10_000L
        const val DEBOUNCE_COMMIT_MS = 180L
        const val SEEK_SETTLE_GRACE_MS = 2_500L
        const val SEEK_HARD_EXPIRY_EXTRA_MS = 6_000L
        const val SEEK_ARRIVAL_TOLERANCE_MS = 2_500L
        const val STREAK_TIMEOUT_MS = 1_200L

        fun formatSeekFeedback(accumulatedDeltaMs: Long, targetPositionMs: Long): String {
            val deltaSec = accumulatedDeltaMs / 1_000L
            val signPrefix = if (deltaSec >= 0L) "+" else "-"
            return "$signPrefix${abs(deltaSec)}s • ${formatDurationMs(targetPositionMs)}"
        }
    }
}
