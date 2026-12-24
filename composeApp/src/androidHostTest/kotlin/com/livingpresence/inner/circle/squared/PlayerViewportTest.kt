package com.livingpresence.inner.circle.squared

import android.net.Uri
import android.os.Handler
import androidx.compose.ui.unit.IntSize
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.chunk.MediaChunk
import androidx.media3.exoplayer.source.chunk.MediaChunkIterator
import androidx.media3.exoplayer.upstream.BandwidthMeter
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** The video tier follows the size the screen draws the video at (issue 170). */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerViewportTest {

    private var window: IntSize? = null

    private val selection = ViewportTrackSelection(
        TrackGroup(format(1280, 720, 960_000), format(640, 360, 487_000), format(284, 160, 356_000)),
        intArrayOf(0, 1, 2),
        0,
        object : BandwidthMeter {
            override fun getBitrateEstimate(): Long = 50_000_000
            override fun getTransferListener() = null
            override fun addEventListener(eventHandler: Handler, eventListener: BandwidthMeter.EventListener) = Unit
            override fun removeEventListener(eventListener: BandwidthMeter.EventListener) = Unit
        },
        emptyList(),
    ) { window }

    /** The height loaded next, with the buffer as full as it gets. */
    private fun next(): Int {
        selection.updateSelectedTrack(0, 50_000_000, C.TIME_UNSET, emptyList(), arrayOf<MediaChunkIterator>())
        return selection.selectedFormat.height
    }

    @Test
    fun aSmallWindowStepsDownAtOnceAndAFullOneStepsBackUp() {
        assertEquals(720, next())

        window = IntSize(598, 336)
        assertEquals(360, next())

        window = IntSize(2400, 1080)
        assertEquals(720, next())
    }

    @Test
    fun theSmallestTierThatFillsTheWindowIsTheCeiling() {
        for ((size, height) in listOf(
            IntSize(1080, 607) to 720,
            IntSize(640, 360) to 360,
            IntSize(284, 160) to 160,
            // Zoomed until only the sides are cut off: the picture is as tall as the window.
            IntSize(1280, 300) to 360,
        )) {
            window = size
            assertEquals(height, next(), "window $size")
        }
    }

    @Test
    fun aViewWithNoSizeYetIsIgnored() {
        PlayerViewport.show(IntSize(640, 360))
        PlayerViewport.show(IntSize.Zero)
        assertEquals(IntSize(640, 360), PlayerViewport.size)
        PlayerViewport.clear()
    }

    @Test
    fun aChunkThatStayedAfterADiscardIsNotAskedForAgain() {
        val kept = chunk(format(1280, 720, 960_000), startSeconds = 0)
        val stuck = chunk(format(640, 360, 487_000), startSeconds = 30)
        fun reloaded() = chunk(format(1280, 720, 960_000), startSeconds = 32)

        assertEquals(1, selection.evaluateQueueSize(0, listOf(kept, stuck, reloaded())))
        // HLS could drop only what came after it, and has loaded that again.
        assertEquals(3, selection.evaluateQueueSize(0, listOf(kept, stuck, reloaded())))

        val another = chunk(format(640, 360, 487_000), startSeconds = 34)
        assertEquals(1, selection.evaluateQueueSize(0, listOf(kept, another)))
    }

    private fun chunk(format: Format, startSeconds: Long): MediaChunk = object : MediaChunk(
        ByteArrayDataSource(byteArrayOf(0)),
        DataSpec(Uri.EMPTY),
        format,
        C.SELECTION_REASON_ADAPTIVE,
        null,
        startSeconds * 1_000_000,
        (startSeconds + 2) * 1_000_000,
        startSeconds / 2,
        null,
    ) {
        override fun cancelLoad() = Unit
        override fun load() = Unit
        override fun isLoadCompleted(): Boolean = true
    }

    private fun format(width: Int, height: Int, bitrate: Int): Format = Format.Builder()
        .setSampleMimeType(MimeTypes.VIDEO_H264)
        .setWidth(width)
        .setHeight(height)
        .setPeakBitrate(bitrate)
        .build()
}
