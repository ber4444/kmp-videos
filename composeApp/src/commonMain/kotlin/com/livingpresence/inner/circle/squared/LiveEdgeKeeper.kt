package com.livingpresence.inner.circle.squared

/**
 * Decides whether the iOS player carries on at the live edge after loading its stream
 * again: after AVPlayer gave up, for a tier a dropout cost, and for the swap to the
 * audio-only tier and back.
 *
 * A reload used to return to the old position always. On a live event that left the
 * viewer behind by the outage and the reload, 39 s after one 40 s cut and some 3 s more
 * for each trip to the background, and for good: AVPlayer gives a live stream no
 * duration, so the player shows no slider and no button to the live edge. So a viewer
 * who was within [thresholdSeconds] of the edge goes back to it, as on Android
 * (`resumePositionMs`), and one further behind keeps the place.
 *
 * How far behind a viewer is can only be told while AVPlayer still learns of new
 * segments. Without a connection the edge it knows stands still and playback runs on
 * through the buffer, so a viewer 44 s behind ends up 9 s *past* that edge, just like
 * one who was live. Hence [look], which keeps the distance as it was when the edge last
 * moved.
 *
 * The edge is AVPlayer's seekable end, which it holds back from the newest segment. Live
 * playback runs 1 to 7 s past it (measured on a live event with 2 s segments).
 * A viewer who seeks to that end stays up to 5.6 s behind it, which still has to count as
 * live; a 10 s skip back must not. Hence 6 s.
 *
 * Common code, not `iosMain`, so `commonTest` covers it on every target.
 */
internal class LiveEdgeKeeper(private val thresholdSeconds: Double = 6.0) {
    private var lastEdge: Double? = null
    private var behindWhenEdgeMoved: Double? = null

    /**
     * Looks at the player. Call it several times a second. [liveEdge] is in seconds, and
     * null unless the stream is live and has loaded.
     */
    fun look(position: Double, liveEdge: Double?, playing: Boolean) {
        // An item that is still loading can report its edge before its position.
        if (liveEdge == null || !playing || liveEdge == lastEdge) return
        lastEdge = liveEdge
        behindWhenEdgeMoved = liveEdge - position
    }

    /**
     * Whether a reload goes to the live edge, rather than back to [position]. [liveEdge] is
     * as for [look]. [paused] means by the viewer, which AVPlayer giving up is not: what
     * they paused has to be there when they return.
     */
    fun returnsToLive(position: Double, liveEdge: Double?, paused: Boolean): Boolean {
        if (liveEdge == null || paused) return false
        // Whichever is further behind: a viewer may also have gone back since the edge moved.
        val behind = maxOf(liveEdge - position, behindWhenEdgeMoved ?: Double.NEGATIVE_INFINITY)
        return behind <= thresholdSeconds
    }
}
