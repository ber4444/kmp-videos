package com.livingpresence.inner.circle.squared

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.FakeMediaSource
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.RobolectricUtil.runMainLooperUntil
import androidx.test.core.app.ApplicationProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Staying live through a lost connection: [LiveCatchUp]'s rule, then [keepLive] on a real
 * player. The distances are the ones measured on a live event, 2026-12-19.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class LiveEdgeTest {

    private val rule = LiveCatchUp()

    private fun refreshed(position: Long, live: Long, playing: Boolean = true) = rule.refreshed(position, live, playing)

    @Test
    fun aLiveViewerGoesBackToLiveAfterAnOutage() {
        assertFalse(refreshed(600_000, 600_000))
        assertFalse(refreshed(604_000, 604_000))
        // 20 s without a connection: the 12 s of buffer played out, then it froze.
        assertTrue(refreshed(616_000, 624_000))
        assertFalse(refreshed(628_000, 628_000), "once is enough")
    }

    @Test
    fun soDoesSomeoneListeningToTheAudioOnlyRendition() {
        refreshed(608_000, 600_000)
        assertTrue(refreshed(610_000, 624_000))
    }

    @Test
    fun anOutageTheBufferCoveredChangesNothing() {
        refreshed(600_000, 600_000)
        assertFalse(refreshed(612_000, 612_000))
    }

    @Test
    fun aViewerWhoHadGoneBackKeepsTheirPlace() {
        refreshed(500_000, 600_000)
        assertFalse(refreshed(512_000, 900_000))
    }

    @Test
    fun goingBackCountsFromTheMomentOfTheSeek() {
        refreshed(600_000, 600_000)
        rule.moved(550_000, 600_000)
        assertFalse(refreshed(562_000, 624_000))
    }

    @Test
    fun jumpingToLiveMakesTheViewerLiveAgain() {
        refreshed(500_000, 600_000)
        rule.moved(600_000, 600_000)
        assertTrue(refreshed(612_000, 624_000))
    }

    @Test
    fun whatTheViewerPausedIsStillThereWhenTheyPressPlay() {
        refreshed(600_000, 600_000)
        rule.paused()
        assertFalse(refreshed(602_000, 900_000, playing = false))
        assertFalse(refreshed(606_000, 920_000), "paused through the outage")
    }

    @Test
    fun aSlowLinkThatLosesGroundBitByBitIsLeftAlone() {
        assertFalse(refreshed(600_000, 600_000))
        assertFalse(refreshed(601_000, 604_000))
        assertFalse(refreshed(602_000, 608_000))
        assertFalse(refreshed(603_000, 612_000), "no outage, so nothing to make up for")
        assertFalse(refreshed(604_000, 632_000), "and by now no longer live")
    }

    @Test
    fun anotherItemStartsOver() {
        refreshed(600_000, 600_000)
        rule.itemChanged()
        assertFalse(refreshed(10_000, 900_000))
    }

    // ── On a real player ────────────────────────────────────────────────────────

    private lateinit var player: ExoPlayer
    private val source = FakeMediaSource(liveWindow(liveMs = 600_000))

    @Before
    fun setUp() {
        player = TestExoPlayerBuilder(ApplicationProvider.getApplicationContext<Context>()).build()
        player.keepLive()
    }

    @After
    fun tearDown() = player.release()

    /** A growing live window whose live position is [liveMs], 12 s before its end. */
    private fun liveWindow(liveMs: Long): Timeline = FakeTimeline(
        FakeTimeline.TimelineWindowDefinition.Builder()
            .setUid(0)
            .setSeekable(true)
            .setDynamic(true)
            .setLive(true)
            .setDurationUs((liveMs + 12_000) * 1_000)
            .setDefaultPositionUs(liveMs * 1_000)
            .setWindowPositionInFirstPeriodUs(0)
            .setMediaItem(MediaItem.fromUri("https://example.com/live"))
            .build(),
    )

    private fun open(atMs: Long) {
        player.setMediaSource(source, atMs)
        player.prepare()
        player.playWhenReady = true
        runMainLooperUntil { player.livePositionMs() != C.TIME_UNSET }
    }

    private fun refresh(liveMs: Long) {
        source.setNewSourceInfo(liveWindow(liveMs))
        runMainLooperUntil { player.livePositionMs() == liveMs }
    }

    @Test
    fun thePlayerGoesBackToLiveWhenThePlaylistReturns() {
        open(atMs = 600_000)
        refresh(liveMs = 900_000)
        assertTrue(player.currentPosition >= 900_000, "at ${player.currentPosition}")
    }

    @Test
    fun thePlayerStaysWhereAViewerWentBackTo() {
        open(atMs = 600_000)
        player.seekTo(300_000)
        refresh(liveMs = 900_000)
        assertTrue(player.currentPosition in 300_000..330_000, "at ${player.currentPosition}")
    }

    @Test
    fun aPausedPlayerStaysWhereItIs() {
        open(atMs = 600_000)
        player.pause()
        val pausedAt = player.currentPosition
        refresh(liveMs = 900_000)
        assertEquals(pausedAt, player.currentPosition)
    }

    @Test
    fun onlyALoadedLiveStreamHasALivePosition() {
        assertEquals(C.TIME_UNSET, player.livePositionMs(), "nothing loaded")
        player.setMediaSource(FakeMediaSource(FakeTimeline()))
        player.prepare()
        runMainLooperUntil { player.playbackState == Player.STATE_READY }
        assertEquals(C.TIME_UNSET, player.livePositionMs(), "a recording")
    }
}
