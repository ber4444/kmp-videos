package com.livingpresence.inner.circle.squared

import androidx.compose.ui.unit.IntSize
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.chunk.MediaChunk
import androidx.media3.exoplayer.source.chunk.MediaChunkIterator
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import com.google.common.collect.ImmutableList
import kotlin.math.min

/**
 * How many pixels the player screen draws the video over, for the service player to stop
 * loading a tier the window is too small to show: in Picture in Picture or split screen,
 * say. Null while there is no such screen, which leaves the display's size as the only cap.
 */
internal object PlayerViewport {
    @Volatile
    var size: IntSize? = null
        private set

    fun show(size: IntSize) {
        // A view that isn't laid out yet has no size, which would ask for the lowest tier.
        if (size.width > 0 && size.height > 0) this.size = size
    }

    fun clear() {
        size = null
    }
}

/**
 * Adaptive selection that loads nothing larger than the smallest tier filling [viewport].
 *
 * The cap isn't a track selector parameter (`setViewportSize`) because changing which tracks
 * a selection holds makes ExoPlayer drop the whole buffer and load it again: on a Pixel 7a
 * the picture froze for 0.3 to 0.4 s on the way into Picture in Picture, and again on the
 * way out. Here the tracks stay, and only what is loaded next changes.
 */
@UnstableApi
internal class ViewportTrackSelection(
    group: TrackGroup,
    tracks: IntArray,
    type: Int,
    bandwidthMeter: BandwidthMeter,
    checkpoints: List<AdaptationCheckpoint>,
    private val viewport: () -> IntSize?,
) : AdaptiveTrackSelection(
    group,
    tracks,
    type,
    bandwidthMeter,
    DEFAULT_MIN_DURATION_FOR_QUALITY_INCREASE_MS.toLong(),
    DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS.toLong(),
    DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS.toLong(),
    DEFAULT_MAX_WIDTH_TO_DISCARD,
    DEFAULT_MAX_HEIGHT_TO_DISCARD,
    DEFAULT_BANDWIDTH_FRACTION,
    DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
    checkpoints,
    Clock.DEFAULT,
) {

    /** The chunk the last [evaluateQueueSize] asked to discard the buffer from. */
    private var discardedFrom: MediaChunk? = null

    /**
     * Asks only once to discard from a given chunk. Stepping up, Media3 discards what is
     * buffered at a lower tier, but HLS can't discard a chunk that a later one is spliced
     * onto, and drops only what follows the splice. Asked again each time, it loads the same
     * segment over and over until the playhead comes near: 91 times after one Picture in
     * Picture window was expanded, on a Pixel 7a. That was before the ladder declared its
     * segments independent, which stops Media3 splicing them; this stays for a discard that
     * comes up short all the same.
     */
    override fun evaluateQueueSize(playbackPositionUs: Long, queue: List<MediaChunk>): Int {
        val keep = super.evaluateQueueSize(playbackPositionUs, queue)
        if (keep >= queue.size) return keep
        val first = queue[keep]
        if (first === discardedFrom) return queue.size
        discardedFrom = first
        return keep
    }

    override fun canSelectFormat(format: Format, trackBitrate: Int, effectiveBitrate: Long): Boolean =
        super.canSelectFormat(format, trackBitrate, effectiveBitrate) && fitsViewport(format)

    override fun updateSelectedTrack(
        playbackPositionUs: Long,
        bufferedDurationUs: Long,
        availableDurationUs: Long,
        queue: List<MediaChunk>,
        mediaChunkIterators: Array<out MediaChunkIterator>,
    ) {
        // Media3 doesn't step down while much is buffered, and a buffer that is refilled as
        // it plays stays that way. A smaller window is no reason to wait.
        val oversized = !fitsViewport(selectedFormat)
        super.updateSelectedTrack(
            playbackPositionUs,
            if (oversized) 0L else bufferedDurationUs,
            availableDurationUs,
            queue,
            mediaChunkIterators,
        )
    }

    private fun fitsViewport(format: Format): Boolean {
        val window = viewport() ?: return true
        var ceiling = Int.MAX_VALUE
        for (index in 0 until length()) {
            val track = getFormat(index)
            if (track.width <= 0 || track.height <= 0) continue
            // The picture's size once fitted into the window.
            val scale = min(window.width.toFloat() / track.width, window.height.toFloat() / track.height)
            if (scale <= 1f / FILLS_FRACTION) ceiling = min(ceiling, track.height)
        }
        return format.height <= ceiling
    }

    class Factory(private val viewport: () -> IntSize?) : AdaptiveTrackSelection.Factory() {
        override fun createAdaptiveTrackSelection(
            group: TrackGroup,
            tracks: IntArray,
            type: Int,
            bandwidthMeter: BandwidthMeter,
            adaptationCheckpoints: ImmutableList<AdaptationCheckpoint>,
        ): AdaptiveTrackSelection =
            ViewportTrackSelection(group, tracks, type, bandwidthMeter, adaptationCheckpoints, viewport)
    }

    private companion object {
        /** As Media3 has it: a tier within 2 % of the window fills it. */
        const val FILLS_FRACTION = 0.98f
    }
}
