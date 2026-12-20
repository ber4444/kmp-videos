package com.livingpresence.inner.circle.squared

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.media3.common.FlagSet
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.test.utils.StubPlayer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/**
 * What the Android player screen says about the connection, through [rememberPlayerState] as
 * the screen runs it. [SlowLinkMonitorTest] covers the monitor's own rules.
 */
@UnstableApi
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerStateTest {

    private val player = FakePlayer()
    private lateinit var state: PlayerState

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
    fun theErrorOverlaySpeaksForItself() = runComposeUiTest {
        openPlayer()
        playFor(1_000)
        player.now(Player.STATE_BUFFERING)
        mainClock.advanceTimeBy(3_000)
        assertEquals(SlowLinkNotice.NONE, state.linkNotice(linkLost = false, hasFailed = true))
        assertEquals(SlowLinkNotice.NONE, state.linkNotice(linkLost = true, hasFailed = true))
    }

    private fun ComposeUiTest.openPlayer() {
        mainClock.autoAdvance = false
        setContent { state = rememberPlayerState(player, clock = { mainClock.currentTime }) }
        mainClock.advanceTimeByFrame()
    }

    private fun ComposeUiTest.playFor(ms: Long) {
        player.now(Player.STATE_READY)
        mainClock.advanceTimeBy(ms)
    }

    private fun notice() = state.linkNotice(linkLost = LostLink.isLost.value, hasFailed = false)

    /** Says it is in whatever state [now] puts it in. */
    private class FakePlayer : StubPlayer() {
        private val listeners = mutableListOf<Player.Listener>()
        private var state = Player.STATE_IDLE
        private var wantsToPlay = true
        var size = VideoSize(1280, 720)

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
        override fun getCurrentTimeline(): Timeline = Timeline.EMPTY
        override fun getDuration() = 3_600_000L
        override fun getCurrentPosition() = 1_200_000L
        override fun getBufferedPosition() = 1_200_000L
    }
}
