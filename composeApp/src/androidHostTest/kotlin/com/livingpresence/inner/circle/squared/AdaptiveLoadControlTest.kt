package com.livingpresence.inner.circle.squared

import android.app.ActivityManager
import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests that [MemoryGovernor.adaptiveLoadControl] buffers the synthesized ladder like the
 * network stream it is. The ladder's URI is a `data:` one, which Media3 takes for a file on
 * the device and lets run down to about a second before it loads again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdaptiveLoadControlTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun aLadderLoadsAgainAsSoonAsItsBufferIsBelowTheStreamingMinimum() {
        val ladder = Loading(LADDER_URI)
        val stream = Loading(STREAM_URI)

        for (loading in listOf(ladder, stream)) {
            assertTrue(loading.continuesAt(bufferedMs = 0))
            assertFalse(loading.continuesAt(bufferedMs = DefaultLoadControl.DEFAULT_MAX_BUFFER_MS))
            // One HLS segment played out of the full buffer.
            assertTrue(loading.continuesAt(bufferedMs = DefaultLoadControl.DEFAULT_MIN_BUFFER_MS - 2_000))
        }
    }

    @Test
    fun aLadderFillsItsBufferPastTheSmallByteTargetOfLocalVideo() {
        val ladder = Loading(LADDER_URI)
        assertTrue(ladder.continuesAt(bufferedMs = 0))

        ladder.allocate(
            DefaultLoadControl.DEFAULT_VIDEO_BUFFER_SIZE_FOR_LOCAL_PLAYBACK +
                DefaultLoadControl.DEFAULT_AUDIO_BUFFER_SIZE,
        )

        assertTrue(ladder.continuesAt(bufferedMs = 30_000))
    }

    @Test
    fun aLadderResumesFromARebufferWithWhatAStreamNeeds() {
        val ladder = Loading(LADDER_URI)
        val needed = DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS

        assertFalse(ladder.resumesAt(bufferedMs = needed - 1))
        assertTrue(ladder.resumesAt(bufferedMs = needed))
    }

    @Test
    fun onALowRamDeviceALadderLoadsAgainBelowTheShorterStreamingMinimum() {
        shadowOf(context.getSystemService(ActivityManager::class.java)).setIsLowRamDevice(true)
        val ladder = Loading(LADDER_URI)
        val stream = Loading(STREAM_URI)

        for (loading in listOf(ladder, stream)) {
            assertTrue(loading.continuesAt(bufferedMs = 0))
            assertFalse(loading.continuesAt(bufferedMs = 30_000))
            assertTrue(loading.continuesAt(bufferedMs = 9_000))
        }
    }

    @Test
    fun onALowRamDeviceTheLadderStartsAndResumesWithMedia3sDefaults() {
        shadowOf(context.getSystemService(ActivityManager::class.java)).setIsLowRamDevice(true)
        val ladder = Loading(LADDER_URI)
        val toStart = DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS
        val toResume = DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS

        assertFalse(ladder.startsAt(bufferedMs = toStart - 1))
        assertTrue(ladder.startsAt(bufferedMs = toStart))
        assertFalse(ladder.resumesAt(bufferedMs = toResume - 1))
        assertTrue(ladder.resumesAt(bufferedMs = toResume))
    }

    /** One player's load control, playing a muxed video and audio stream from [uri]. */
    private inner class Loading(uri: String) {
        private val loadControl = MemoryGovernor.adaptiveLoadControl(context)
        private val timeline = SinglePeriodTimeline(
            /* durationUs = */ C.MICROS_PER_SECOND * 3_600,
            /* isSeekable = */ true,
            /* isDynamic = */ false,
            /* useLiveConfiguration = */ false,
            /* manifest = */ null,
            MediaItem.Builder().setUri(uri).setMimeType(MimeTypes.APPLICATION_M3U8).build(),
        )

        init {
            val selections = listOf(MimeTypes.VIDEO_H264, MimeTypes.AUDIO_AAC)
                .map { TrackGroup(Format.Builder().setSampleMimeType(it).build()) }
                .map { FixedTrackSelection(it, /* track = */ 0) }
                .toTypedArray<ExoTrackSelection?>()
            loadControl.onPrepared(PlayerId.UNSET)
            loadControl.onTracksSelected(parameters(bufferedMs = 0), TrackGroupArray.EMPTY, selections)
        }

        fun continuesAt(bufferedMs: Int): Boolean =
            loadControl.shouldContinueLoading(parameters(bufferedMs))

        fun startsAt(bufferedMs: Int): Boolean =
            loadControl.shouldStartPlayback(parameters(bufferedMs))

        fun resumesAt(bufferedMs: Int): Boolean =
            loadControl.shouldStartPlayback(parameters(bufferedMs, rebuffering = true))

        fun allocate(bytes: Int) {
            val allocator = loadControl.getAllocator(PlayerId.UNSET)
            while (allocator.totalBytesAllocated < bytes) allocator.allocate()
        }

        private fun parameters(bufferedMs: Int, rebuffering: Boolean = false) = LoadControl.Parameters(
            PlayerId.UNSET,
            timeline,
            MediaPeriodId(timeline.getUidOfPeriod(0)),
            /* playbackPositionUs = */ 0,
            /* bufferedDurationUs = */ bufferedMs * 1_000L,
            /* playbackSpeed = */ 1f,
            /* playWhenReady = */ true,
            rebuffering,
            /* targetLiveOffsetUs = */ C.TIME_UNSET,
            /* lastRebufferRealtimeMs = */ C.TIME_UNSET,
        )
    }

    private companion object {
        const val LADDER_URI = "data:application/x-mpegURL;base64,I0VYVE0zVQ=="
        const val STREAM_URI = "https://public.example/live/event15/playlist.m3u8"
    }
}
