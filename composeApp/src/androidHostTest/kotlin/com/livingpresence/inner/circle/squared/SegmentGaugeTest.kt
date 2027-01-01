package com.livingpresence.inner.circle.squared

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSchemeDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** What [SegmentGauge] makes of the segments the player loads, and of the one still loading. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SegmentGaugeTest {
    private var nowMs = 0L
    private val gauge = SegmentGauge { nowMs }
    private val source = DataSchemeDataSource()
    private val segment = DataSpec(Uri.parse("https://streams.example/media_1.ts"))
    private val eventTime =
        AnalyticsListener.EventTime(0, Timeline.EMPTY, 0, null, 0, Timeline.EMPTY, 0, null, 0, 0)

    private fun event(tookMs: Long = 0, bytes: Long = 0) =
        LoadEventInfo(1, segment, segment.uri, emptyMap(), nowMs, tookMs, bytes)

    private fun start(dataType: Int = C.DATA_TYPE_MEDIA) {
        gauge.onLoadStarted(eventTime, event(), MediaLoadData(dataType), 0)
        gauge.onTransferStart(source, segment, true)
    }

    private fun receive(bytes: Int, atMs: Long) {
        nowMs = atMs
        gauge.onBytesTransferred(source, segment, true, bytes)
    }

    @Test
    fun aSegmentIsJudgedWhileItStillLoads() {
        start()
        receive(28_000, atMs = 1_500)
        assertEquals(PLAYER, gauge.estimate(PLAYER, soundOnly = false), "it isn't late yet")
        receive(28_000, atMs = 2_000)
        assertEquals(224_000, gauge.estimate(PLAYER, soundOnly = false), "56 kB in 2 s, one of them a wait")
    }

    @Test
    fun aLinkThatHasGoneQuietIsNoSlowOne() {
        start()
        receive(56_000, atMs = 2_000)
        nowMs = 4_100
        assertEquals(PLAYER, gauge.estimate(PLAYER, soundOnly = false))
    }

    @Test
    fun theLastSegmentCountsOnceItIsIn() {
        start()
        receive(270_000, atMs = 6_000)
        gauge.onTransferEnd(source, segment, true)
        gauge.onLoadCompleted(eventTime, event(tookMs = 6_000, bytes = 270_000), MediaLoadData(C.DATA_TYPE_MEDIA))
        nowMs = 60_000
        assertEquals(360_000, gauge.estimate(PLAYER, soundOnly = false))
    }

    @Test
    fun aPlaylistSaysNothing() {
        start(C.DATA_TYPE_MANIFEST)
        receive(200_000, atMs = 9_000)
        assertEquals(PLAYER, gauge.estimate(PLAYER, soundOnly = false))
    }

    private companion object {
        /** The player's own estimate. */
        const val PLAYER = 3_000_000L
    }
}
