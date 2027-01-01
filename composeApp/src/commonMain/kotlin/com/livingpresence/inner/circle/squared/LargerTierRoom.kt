package com.livingpresence.inner.circle.squared

/**
 * Whether the link has room for a tier larger than the picture is drawn.
 *
 * An iPhone held upright draws the video 678 lines high. 720p looks sharper there than 360p,
 * but on a link that turns too slow for it AVPlayer plays out what it has loaded and then falls
 * past 360p to 160p, where it stays: in the Simulator at 900 and at 700 kbps. Kept to the
 * picture's own size, it plays 360p on both. So the larger tier is only for a link that carries
 * it with something to spare.
 *
 * When the tier is taken from it, AVPlayer picks another by what it thinks the link carries,
 * and 360p only with plenty to spare. So that happens early, below [lowerBelow] times the
 * tier's rate: after 4 s at 900 kbps it picked 160p. The tier comes back after [raiseAfterMs] at
 * [raiseFrom] times its rate. Given back sooner, AVPlayer didn't trust the link yet, and stayed
 * on 160p although the link was fast.
 *
 * It starts with the larger tier. Opened on a slow link, AVPlayer finds 360p by itself.
 *
 * Common code, not `iosMain`, so `commonTest` covers it on every target.
 */
internal class LargerTierRoom(
    private val lowerBelow: Double = 1.5,
    private val raiseFrom: Double = 2.0,
    private val raiseAfterMs: Long = 8_000,
) {
    var hasRoom: Boolean = true
        private set
    private var fastSinceMs: Long? = null

    /**
     * Takes the rate the link delivers at, 0 while that isn't known, and the declared rate of
     * the larger tier. Answers [hasRoom].
     */
    fun look(nowMs: Long, linkBitsPerSecond: Double, tierBitsPerSecond: Int): Boolean {
        if (linkBitsPerSecond <= 0) return hasRoom
        val margin = linkBitsPerSecond / tierBitsPerSecond
        if (margin < lowerBelow) hasRoom = false
        if (hasRoom || margin < raiseFrom) {
            fastSinceMs = null
            return hasRoom
        }
        val since = fastSinceMs ?: nowMs.also { fastSinceMs = it }
        if (nowMs - since >= raiseAfterMs) {
            hasRoom = true
            fastSinceMs = null
        }
        return hasRoom
    }
}
