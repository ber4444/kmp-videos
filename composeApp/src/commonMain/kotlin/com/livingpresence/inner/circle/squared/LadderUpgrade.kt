package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.ProbedRendition
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Whether the ladder has a picture for a slow link. A server under load may answer for some
 * renditions and not for others, and a ladder of 720p alone can only freeze.
 */
internal val List<ProbedRendition>?.canStepDown: Boolean
    get() = this != null && any { !it.isAudioOnly && it.height <= LOW_TIER_HEIGHT }

private const val LOW_TIER_HEIGHT = 360

/**
 * Decides when to ask for the missing renditions of a ladder that can't step down.
 *
 * A player takes a new ladder only by loading the stream again, which empties its buffer. So
 * never while all is well: only once it has been frozen for [afterMs] in all, as a link that
 * is a little too slow for 720p freezes every few seconds for a second or two, and then every
 * [spacingMs] at most. The better ladder goes in when playback is frozen, with nothing to
 * lose: [waitForFreeze].
 */
internal class LadderUpgrade(
    private val afterMs: Long = 4_000,
    private val spacingMs: Long = 20_000,
) {
    private var frozenMs = 0L
    private var lastLookMs: Long? = null
    private var askedAtMs: Long? = null

    /** Whether to resolve the ladder again now. Call it several times a second. */
    fun look(nowMs: Long, isFrozen: Boolean, renditions: List<ProbedRendition>?): Boolean {
        val sinceLastLook = lastLookMs?.let { nowMs - it } ?: 0
        lastLookMs = nowMs
        if (renditions.canStepDown) {
            frozenMs = 0
            return false
        }
        if (!isFrozen) return false
        frozenMs += sinceLastLook
        val due = frozenMs >= afterMs && askedAtMs.let { it == null || nowMs - it >= spacingMs }
        if (due) {
            askedAtMs = nowMs
            frozenMs = 0
        }
        return due
    }

    companion object {
        /** Waits until playback [isFrozen] again. False if it hasn't within a minute. */
        suspend fun waitForFreeze(isFrozen: () -> Boolean): Boolean = withTimeoutOrNull(1.minutes) {
            while (!isFrozen()) delay(100.milliseconds)
            true
        } ?: false
    }
}
