package com.livingpresence.inner.circle.squared

/**
 * How far behind the live edge a viewer still counts as watching live, on both platforms.
 *
 * On iOS the edge is AVPlayer's seekable end, which it holds back from the newest segment.
 * Live playback runs 1 to 7 s past it (measured on a live event with 2 s segments). A
 * viewer who seeks to that end stays up to 5.6 s behind it, which still has to count as
 * live; a 10 s skip back must not.
 *
 * On Android the edge is Media3's live position (`livePositionMs()`). Measured on a live
 * event on 19 Dec 2026: live video plays from 0 to 5 s *past* it, and the audio-only
 * rendition 5 to 9 s past its own. A swap between the two costs 2 to 3 s.
 *
 * Hence 6 s.
 */
internal const val LIVE_THRESHOLD_SECONDS: Double = 6.0

/**
 * Whether a viewer at [position] counts as watching live, with the live edge at [liveEdge],
 * both in seconds. Only from where they are now: [LiveEdgeKeeper] also remembers.
 */
internal fun watchingLive(
    position: Double,
    liveEdge: Double,
    thresholdSeconds: Double = LIVE_THRESHOLD_SECONDS,
): Boolean = liveEdge - position <= thresholdSeconds

/**
 * Decides whether a viewer of a live event goes back to the live edge, rather than staying
 * where they are. Both platforms use it, and each feeds it its own edge.
 *
 * - **iOS** asks it on every reload `AVPlayerBridge` makes: after AVPlayer gave up, for a
 *   tier a dropout cost, and for the swap to the audio-only tier and back. A reload used to
 *   return to the old position always. On a live event that left the viewer behind by the
 *   outage and the reload, 39 s after one 40 s cut and some 3 s more for each trip to the
 *   background, with no way back: AVPlayer gives a live stream no duration, so the player
 *   showed no slider and no button to the live edge. ([BehindLive] now offers one once the
 *   viewer is behind.)
 * - **Android** asks it after a lost connection, on the service's player (`keepLive`, which
 *   spots the outage), and when the ladder returns after the audio-only rendition
 *   (`resumePositionMs`, through [watchingLive]).
 *
 * A viewer who was within [thresholdSeconds] of the edge goes back to it, and one further
 * behind keeps the place.
 *
 * How far behind a viewer is can only be told while the player still learns of new
 * segments. Without a connection the edge it knows stands still and playback runs on
 * through the buffer, so a viewer 44 s behind ends up 9 s *past* that edge, just like
 * one who was live. Hence [look], which keeps the distance as it was when the edge last
 * moved.
 *
 * The edge is an input, not computed here, because the platforms measure it from different
 * points: AVPlayer's seekable end and Media3's live position. Positions are in seconds.
 *
 * Common code, so `commonTest` covers it on every target.
 */
internal class LiveEdgeKeeper(private val thresholdSeconds: Double = LIVE_THRESHOLD_SECONDS) {
    private var lastEdge: Double? = null
    private var behindWhenEdgeMoved: Double? = null

    /**
     * Looks at the player. iOS calls it several times a second, Android each time the live
     * playlist is refreshed. [liveEdge] is null unless the stream is live and has loaded.
     * [playing] false skips the look: an AVPlayer item that is still loading can report its
     * edge before its position.
     */
    fun look(position: Double, liveEdge: Double?, playing: Boolean) {
        if (liveEdge == null || !playing || liveEdge == lastEdge) return
        lastEdge = liveEdge
        behindWhenEdgeMoved = liveEdge - position
    }

    /**
     * The viewer moved themselves to [position], with the edge at [liveEdge]: how far behind
     * they are counts from now, not from when the edge last moved, so a jump to the edge makes
     * them live at once. A player that can't tell where the edge is counts them as behind.
     */
    fun moved(position: Double, liveEdge: Double?) {
        behindWhenEdgeMoved = if (liveEdge == null) Double.POSITIVE_INFINITY else liveEdge - position
    }

    /**
     * The viewer paused. What they paused has to be there when they press play, so they count
     * as behind until the next [look]. For a player that looks while paused; one that asks
     * [returnsToLive] with `paused` at the moment of the reload, as iOS does, needs no call.
     */
    fun paused() {
        behindWhenEdgeMoved = Double.POSITIVE_INFINITY
    }

    /**
     * Whether a reload goes to the live edge, rather than back to [position]. [liveEdge] is
     * as for [look]. [paused] means by the viewer, which a player giving up is not: what
     * they paused has to be there when they return.
     */
    fun returnsToLive(position: Double, liveEdge: Double?, paused: Boolean): Boolean {
        if (liveEdge == null || paused) return false
        // Whichever is further behind: a viewer may also have gone back since the edge moved.
        val behind = maxOf(liveEdge - position, behindWhenEdgeMoved ?: Double.NEGATIVE_INFINITY)
        return behind <= thresholdSeconds
    }
}
