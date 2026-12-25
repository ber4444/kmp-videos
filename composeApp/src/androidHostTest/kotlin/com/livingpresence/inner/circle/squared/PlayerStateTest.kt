package com.livingpresence.inner.circle.squared

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.media3.common.FlagSet
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.StubPlayer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What the Android player screen says about the connection, and how far behind live it is,
 * through [rememberPlayerState] as the screen runs it. [SlowLinkMonitorTest] and
 * [BehindLiveTest] cover the rules themselves.
 */
@UnstableApi
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerStateTest {

    private val player = FakePlayer()
    private lateinit var state: PlayerState
    private var soundOnly = false

    @Before
    fun setUp() = LostLink.over()

    @After
    fun tearDown() = LostLink.over()

    @Test
    fun aStallMidConcertSaysTheConnectionIsSlowUntilPlaybackCarriesOn() = runComposeUiTest {
        openPlayer()
        playFor(5_000)
        assertEquals(SlowLinkNotice.NONE, notice())

        player.now(Player.STATE_BUFFERING)
        mainClock.advanceTimeBy(1_000)
        assertEquals(SlowLinkNotice.NONE, notice(), "a short stall, such as after a seek, shows nothing")

        mainClock.advanceTimeBy(2_000)
        assertEquals(SlowLinkNotice.WAITING, notice())

        playFor(1_000)
        assertEquals(SlowLinkNotice.NONE, notice())
    }

    @Test
    fun aSlowStartHasOnlyItsSpinner() = runComposeUiTest {
        openPlayer()
        player.now(Player.STATE_BUFFERING)
        mainClock.advanceTimeBy(30_000)
        assertEquals(SlowLinkNotice.NONE, notice())
    }

    @Test
    fun soDoesAnEventOpenedOverSoundThatWasPlayingAlready() = runComposeUiTest {
        player.size = VideoSize.UNKNOWN
        openPlayer()
        playFor(1_000)
        player.now(Player.STATE_BUFFERING)
        mainClock.advanceTimeBy(5_000)
        assertEquals(SlowLinkNotice.NONE, notice(), "no frame yet, so the spinner is still up")
    }

    @Test
    fun pausingDuringAStallTakesTheNoticeAway() = runComposeUiTest {
        openPlayer()
        playFor(1_000)
        player.now(Player.STATE_BUFFERING)
        mainClock.advanceTimeBy(3_000)
        assertEquals(SlowLinkNotice.WAITING, notice())

        player.now(Player.STATE_BUFFERING, playWhenReady = false)
        mainClock.advanceTimeBy(1_000)
        assertEquals(SlowLinkNotice.NONE, notice())
    }

    @Test
    fun aLostConnectionSaysSoInsteadAndDoesNotTurnIntoASlowOneAsItReturns() = runComposeUiTest {
        openPlayer()
        playFor(1_000)
        player.now(Player.STATE_BUFFERING)
        LostLink.lost()
        mainClock.advanceTimeBy(20_000)
        assertEquals(SlowLinkNotice.RECONNECTING, notice())

        LostLink.over()
        mainClock.advanceTimeBy(1_500)
        assertEquals(SlowLinkNotice.NONE, notice(), "playback is about to carry on")

        mainClock.advanceTimeBy(2_000)
        assertEquals(SlowLinkNotice.WAITING, notice(), "the connection is back, but slow")
    }

    @Test
    fun soundOnlySaysSoUnlessNothingPlaysAtAll() = runComposeUiTest {
        openPlayer()
        soundOnly = true
        playFor(1_000)
        assertEquals(SlowLinkNotice.SOUND_ONLY, notice())

        player.now(Player.STATE_BUFFERING)
        mainClock.advanceTimeBy(3_000)
        assertEquals(SlowLinkNotice.WAITING, notice(), "the sound has stopped too")
        LostLink.lost()
        assertEquals(SlowLinkNotice.RECONNECTING, notice())
    }

    @Test
    fun soundOnlySaysSoEvenIfThePictureNeverCame() = runComposeUiTest {
        player.size = VideoSize.UNKNOWN
        openPlayer()
        soundOnly = true
        playFor(1_000)
        assertEquals(SlowLinkNotice.SOUND_ONLY, notice())
    }

    @Test
    fun theErrorOverlaySpeaksForItself() = runComposeUiTest {
        openPlayer()
        playFor(1_000)
        player.now(Player.STATE_BUFFERING)
        mainClock.advanceTimeBy(3_000)
        assertEquals(SlowLinkNotice.NONE, state.linkNotice(linkLost = false, soundOnly = true, hasFailed = true))
        assertEquals(SlowLinkNotice.NONE, state.linkNotice(linkLost = true, soundOnly = true, hasFailed = true))
    }

    @Test
    fun aLiveViewerFarBehindIsToldHowFarUntilTheyAreLiveAgain() = runComposeUiTest {
        player.timeline = liveWindow(liveMs = 600_000)
        player.positionMs = 560_000
        openPlayer()
        playFor(1_000)
        assertEquals(40.0, state.behindLiveSeconds)

        player.positionMs = 590_000
        mainClock.advanceTimeBy(1_000)
        assertEquals(10.0, state.behindLiveSeconds, "still behind, if less")

        player.positionMs = 600_000
        mainClock.advanceTimeBy(1_000)
        assertNull(state.behindLiveSeconds)
    }

    @Test
    fun aLiveViewerAtTheLivePositionIsToldNothing() = runComposeUiTest {
        player.timeline = liveWindow(liveMs = 600_000)
        player.positionMs = 603_000
        openPlayer()
        playFor(1_000)
        assertNull(state.behindLiveSeconds)
    }

    @Test
    fun aRecordingIsNeverBehindLive() = runComposeUiTest {
        player.timeline = FakeTimeline()
        player.positionMs = 0
        openPlayer()
        playFor(1_000)
        assertNull(state.behindLiveSeconds)
    }

    /** A growing live window whose live position is [liveMs], 12 s before its end. */
    private fun liveWindow(liveMs: Long): Timeline = FakeTimeline(
        FakeTimeline.TimelineWindowDefinition.Builder()
            .setSeekable(true)
            .setDynamic(true)
            .setLive(true)
            .setDurationUs((liveMs + 12_000) * 1_000)
            .setDefaultPositionUs(liveMs * 1_000)
            .setWindowPositionInFirstPeriodUs(0)
            .setMediaItem(MediaItem.fromUri("https://example.com/live"))
            .build(),
    )

    private fun ComposeUiTest.openPlayer() {
        mainClock.autoAdvance = false
        setContent { state = rememberPlayerState(player, clock = { mainClock.currentTime }) }
        mainClock.advanceTimeByFrame()
    }

    private fun ComposeUiTest.playFor(ms: Long) {
        player.now(Player.STATE_READY)
        mainClock.advanceTimeBy(ms)
    }

    private fun notice() = state.linkNotice(linkLost = LostLink.isLost.value, soundOnly = soundOnly, hasFailed = false)

    /** Says it is in whatever state [now] puts it in. */
    private class FakePlayer : StubPlayer() {
        private val listeners = mutableListOf<Player.Listener>()
        private var state = Player.STATE_IDLE
        private var wantsToPlay = true
        var size = VideoSize(1280, 720)
        var timeline: Timeline = Timeline.EMPTY
        var positionMs = 1_200_000L

        fun now(state: Int, playWhenReady: Boolean = true) {
            this.state = state
            wantsToPlay = playWhenReady
            val changes = FlagSet.Builder().add(EVENT_PLAYBACK_STATE_CHANGED).build()
            listeners.forEach { it.onEvents(this, Player.Events(changes)) }
        }

        override fun addListener(listener: Player.Listener) {
            listeners += listener
        }

        override fun removeListener(listener: Player.Listener) {
            listeners -= listener
        }

        override fun getPlaybackState() = state
        override fun getPlayWhenReady() = wantsToPlay
        override fun getPlaybackSuppressionReason() = PLAYBACK_SUPPRESSION_REASON_NONE

        // The first frame arrives with the first media, not while the player still waits.
        override fun getVideoSize() = if (state == STATE_READY) size else VideoSize.UNKNOWN
        override fun getCurrentTimeline(): Timeline = timeline
        override fun getCurrentMediaItemIndex() = 0
        override fun getDuration() = 3_600_000L
        override fun getCurrentPosition() = positionMs
        override fun getBufferedPosition() = positionMs
    }
}
