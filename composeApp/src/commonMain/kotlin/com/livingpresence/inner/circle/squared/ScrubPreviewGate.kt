package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.ProbedRendition

/**
 * Whether the iOS scrub preview may download its frame, or only show one it has saved.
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
 * The bubble then stays grey, as it did while those downloads failed.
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
     * then plays, and only a timeout can tell.
     */
    fun mayDownload(indicatedBitrate: Double, renditions: List<ProbedRendition>?): Boolean {
        if (timedOut) return false
        val videoTiers = renditions.orEmpty().filter { !it.isAudioOnly }.map { it.bandwidthBitsPerSecond }
        // With one video tier the player is always on the lowest, whatever the link.
        if (videoTiers.size < 2 || indicatedBitrate <= 0) return true
        return indicatedBitrate > videoTiers.min()
    }
}
