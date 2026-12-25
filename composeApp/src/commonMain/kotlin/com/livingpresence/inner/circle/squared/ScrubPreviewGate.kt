package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.ProbedRendition

/**
 * Whether the scrub preview may download its frame, or only show one it has saved. For iOS and
 * the web.
 *
 * A preview downloads next to the player, on the same link. On a 500 kbps one it can't
 * arrive within its 3 s limit, as the 160p playlist alone takes most of that. All it did
 * was slow the player's own segments to over 2 s each, and AVPlayer then dropped to sound
 * only: holding the slider twice cost the picture for as long as anyone watched (#196).
 *
 * So there is no download:
 * - while the player is on the ladder's lowest video tier, or on sound only. The link has
 *   no room for a second stream.
 * - after a preview timed out, for the rest of that drag. The player may still be on a
 *   higher tier when the link has just become slow, or the concert has just opened.
 *
 * The bubble then stays grey, as it did while those downloads failed. On the web there is
 * none, only the picture.
 *
 * The lowest tier is not enough to go by on the web. At 1200 kbps hls.js plays 720p with next to
 * nothing left over: three drags stopped the video for 1.6 s, cost it 720p, and brought no
 * picture, as a concert of hours has a playlist of 200 kB. But hls.js knows how fast the link
 * is, so there the question is whether [PREVIEW_ROOM_BPS] is left beside the tier it loads.
 */
internal class ScrubPreviewGate {
    private var timedOut = false

    /** The slider was let go. The next drag may try again. */
    fun dragEnded() {
        timedOut = false
    }

    /** A preview didn't come in time. */
    fun timedOut() {
        timedOut = true
    }

    /**
     * [indicatedBitrate] is the declared rate of the tier AVPlayer is on, 0 or less while
     * unknown. [renditions] is the ladder, or null while there is none; the plain stream
     * then plays, and only a timeout can tell. [linkBitrate] is how fast the player finds the
     * link to be, 0 or NaN where it can't say, as on iOS.
     */
    fun mayDownload(
        indicatedBitrate: Double,
        renditions: List<ProbedRendition>?,
        linkBitrate: Double = 0.0,
    ): Boolean {
        if (timedOut) return false
        if (linkBitrate > 0 && indicatedBitrate > 0) return linkBitrate >= indicatedBitrate + PREVIEW_ROOM_BPS
        val videoTiers = renditions.orEmpty().filter { !it.isAudioOnly }.map { it.bandwidthBitsPerSecond }
        // With one video tier the player is always on the lowest, whatever the link.
        if (videoTiers.size < 2 || indicatedBitrate <= 0) return true
        return indicatedBitrate > videoTiers.min()
    }

    private companion object {
        /**
         * What the link has to carry beyond the video for a preview to cost it nothing. With
         * 450 kbps left over, three drags took the video from 720p to 360p. With 650 they didn't.
         */
        const val PREVIEW_ROOM_BPS = 600_000
    }
}

/**
 * The position the iOS and web scrub previews capture for [targetMs]: rounded down to 2 s, so
 * nearby drags share a frame.
 */
internal fun scrubPreviewPosition(targetMs: Long): Long = (targetMs / 2000L) * 2000L
