package com.livingpresence.inner.circle.squared

import kotlin.math.abs
import kotlin.math.floor

/**
 * How far behind the live edge a viewer has to fall before the player says so, on both
 * platforms, measured as [LiveEdgeKeeper] measures it.
 *
 * Normal live playback stays within [LIVE_THRESHOLD_SECONDS] of the edge, and mostly runs
 * past it. The case this is for is #224: on a Pixel, a 22 s freeze on a 60 kbps link left
 * the viewer 30 to 35 s behind the end of the live window, which is 18 to 23 s behind
 * Media3's live position, the edge here, because Media3 plays 12 s before the end. A
 * threshold of 30 s against that edge would never have shown. 15 s leaves room above the
 * 6 s that still counts as live, so a short stall says nothing, and catches that freeze.
 */
internal const val BEHIND_LIVE_SHOW_SECONDS: Double = 15.0

/**
 * Decides when the player tells a viewer of a live event how far behind live they are,
 * with a way back ("45 s behind · Jump to live"). A viewer must never be behind live
 * without seeing it: after a slow link freezes the picture, playback carries on from its
 * buffer, which is what keeps a weak link going, and the viewer may be half a minute
 * behind with no sign of it. Whatever the reason, a freeze, a pause or going back, they
 * see it, and one tap takes them to live.
 *
 * It shows once the viewer is more than [showAfterSeconds] behind, and stays until they
 * are back within [hideWithinSeconds], where [watchingLive] counts them as live. In
 * between it stays up, so it doesn't flicker on and off near the threshold.
 *
 * The edge moves in steps, one at each refresh of the playlist, 2 to 6 s at a time, while
 * playback moves on smoothly. Measured afresh at every look, a viewer keeping pace 22 s
 * behind would read 22, 21, 20, 19 and back to 22 s with every step. So the number shown
 * changes when the edge moves, or when it is more than [steadySeconds] out, as it is at
 * once after a seek back, and step by step in an outage, while the edge stands still.
 * Whether to show at all is judged from the distance as it is.
 *
 * The edge is an input, as for [LiveEdgeKeeper], and the same one: Media3's live position
 * on Android, AVPlayer's seekable end on iOS. Jump to live goes to that edge, so how far
 * behind it the viewer is, is what the jump makes up. Positions are in seconds.
 *
 * Common code, so `commonTest` covers it on every target.
 */
internal class BehindLive(
    private val showAfterSeconds: Double = BEHIND_LIVE_SHOW_SECONDS,
    private val hideWithinSeconds: Double = LIVE_THRESHOLD_SECONDS,
    private val steadySeconds: Double = 10.0,
) {
    /** Seconds behind live to show, after the last [look], or null to show nothing. */
    var secondsBehind: Double? = null
        private set

    private var lastEdge: Double? = null

    /**
     * Looks at the player, at [position] with the edge at [liveEdge], and returns
     * [secondsBehind]. [liveEdge] is null unless the stream is live and has loaded, which
     * starts over: a stream that comes back has to be [showAfterSeconds] behind again.
     */
    fun look(position: Double, liveEdge: Double?): Double? {
        val behind = liveEdge?.minus(position)?.takeIf { it.isFinite() }
        val edgeMoved = liveEdge != lastEdge
        lastEdge = liveEdge
        val shown = secondsBehind
        secondsBehind = when {
            behind == null -> null
            shown == null -> behind.takeIf { it > showAfterSeconds }
            behind <= hideWithinSeconds -> null
            edgeMoved || abs(behind - shown) > steadySeconds -> behind
            else -> shown
        }
        return secondsBehind
    }
}

/** What the behind-live label and the controls' button say: "45 s behind · Jump to live". */
internal fun behindLiveText(secondsBehind: Double): String =
    "${behindLiveDistance(secondsBehind, short = true)} behind · Jump to live"

/**
 * What TalkBack and VoiceOver read for the same button, in words rather than "s" and "·":
 * how far behind first, then what a tap does.
 */
internal fun behindLiveSpokenLabel(secondsBehind: Double): String =
    "${behindLiveDistance(secondsBehind, short = false)} behind live. Jump to live"

/**
 * [seconds] in whole seconds under a minute, whole minutes under an hour, and hours and
 * minutes beyond, rounded down as [formatPlaybackTime] does: "45 s", "3 min", "1 h 5 min".
 * The label never shows under [BEHIND_LIVE_SHOW_SECONDS], so finer isn't needed, and a
 * number that changes once a minute is easier to read than a running clock.
 */
private fun behindLiveDistance(seconds: Double, short: Boolean): String {
    val total = floor(seconds).toLong().coerceAtLeast(0L)
    val hours = total / 3600L
    val minutes = (total % 3600L) / 60L
    return when {
        total < 60L -> unit(total, short, "s", "second")
        hours == 0L -> unit(minutes, short, "min", "minute")
        minutes == 0L -> unit(hours, short, "h", "hour")
        else -> "${unit(hours, short, "h", "hour")} ${unit(minutes, short, "min", "minute")}"
    }
}

private fun unit(count: Long, short: Boolean, abbreviation: String, word: String): String = when {
    short -> "$count $abbreviation"
    count == 1L -> "1 $word"
    else -> "$count ${word}s"
}
