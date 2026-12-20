package com.livingpresence.inner.circle.squared

/**
 * Decides whether the iOS player's time label says "Live" (#212).
 *
 * The label used to say "Live" whenever no length was known. A recorded concert has
 * none until AVPlayer has loaded it either, so it said "Live" for as long as it took to
 * open, half a second on a fast link and longer on a slow one. Only an item that is
 * ready to play tells the two apart: a live stream's duration is then indefinite and a
 * recording's is a number. Until then the label stays as it was, which before the first
 * answer means not live, and [PlayerControlsOverlay] shows "—" for the unknown length.
 *
 * Keeping the last answer while an item loads also means a live event doesn't drop to
 * "—" each time the player loads its stream again: after a dropout, for a better tier,
 * or on the way to and from the background's audio-only item.
 *
 * Common code, not `iosMain`, so `commonTest` covers it on every target.
 */
internal class LiveLabel {
    /** Whether the label says "Live" now. */
    var isLive: Boolean = false
        private set

    /**
     * Looks at the player's current item. Call it several times a second.
     * [indefiniteDuration] counts only once [itemReady].
     */
    fun look(itemReady: Boolean, indefiniteDuration: Boolean) {
        if (itemReady) isLive = indefiniteDuration
    }
}
