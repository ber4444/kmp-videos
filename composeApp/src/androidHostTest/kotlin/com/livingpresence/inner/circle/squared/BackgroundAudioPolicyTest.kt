package com.livingpresence.inner.circle.squared

import android.content.Context
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.RobolectricUtil.runMainLooperUntil
import androidx.test.core.app.ApplicationProvider
import com.livingpresence.mediakit.ProbedRendition
import com.livingpresence.mediakit.RenditionTier
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The phone's background swap: the audio-only chunklist while the player screen is
 * hidden, the ladder again when it is seen, and what happens around a car taking over.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackgroundAudioPolicyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var player: ExoPlayer

    /** Every resolution hands out new `w` tokens, as Wowza does. */
    private var resolutions = 0
    private var ladderAvailable = true

    @Before
    fun setUp() {
        // Fake sources never touch the network, and prepare() still moves the player to
        // BUFFERING, which is all the swap decisions look at. They last an hour, like an event.
        // FakeTimeline's default window is 10 s, and once ExoPlayer's playback thread has
        // prepared it, a position such as 900_000 ms is clamped to its end (9_999 ms). Whether
        // an assertion read the position before or after that depended on the playback thread's
        // timing, so the position checks passed or failed from run to run.
        val anEvent = FakeTimeline.TimelineWindowDefinition.Builder().setDurationUs(1.hours.inWholeMicroseconds)
        player = TestExoPlayerBuilder(context).setMediaSourceFactory(FakeMediaSourceFactory(anEvent)).build()
    }

    @After
    fun tearDown() {
        player.release()
    }

    // ── The decision, as pure functions ─────────────────────────────────────────

    private val stream = ScreenStream(mediaId = "event:7", ladderUri = LADDER_0, audioOnlyUri = AUDIO_0)

    private fun now(
        uri: String? = LADDER_0,
        mediaId: String? = "event:7",
        state: Int = Player.STATE_READY,
        positionMs: Long = 600_000,
        durationMs: Long = 3_600_000,
        isLive: Boolean = false,
        livePositionMs: Long = if (isLive) durationMs - 12_000 else C.TIME_UNSET,
        playWhenReady: Boolean = true,
    ) = NowPlaying(mediaId, uri, state, positionMs, durationMs, isLive, livePositionMs, playWhenReady)

    @Test
    fun hiddenTheLadderDropsToTheAudioChunklistWhereItWas() {
        assertEquals(SwapDecision.AudioOnly(600_000), decideWhenHidden(stream, now()))
    }

    @Test
    fun hiddenALiveViewerHearsTheSoundCarryOnWithoutARepeat() {
        // Live video plays 8.5 to 12.5 s from the end of the window, measured.
        val live = now(isLive = true, positionMs = 3_590_000)
        val unknownWindow = now(isLive = true, livePositionMs = C.TIME_UNSET)

        assertEquals(SwapDecision.AudioOnly(3_590_000), decideWhenHidden(stream, live))
        assertEquals(SwapDecision.AudioOnly(null), decideWhenHidden(stream, unknownWindow))
    }

    @Test
    fun seenAgainALiveViewerIsLiveAndOthersKeepTheirPlace() {
        fun back(positionMs: Long, playWhenReady: Boolean = true) = decideWhenVisible(
            stream,
            now(uri = AUDIO_0, isLive = true, positionMs = positionMs, playWhenReady = playWhenReady),
            handoffPositionMs = null,
        )

        assertEquals(SwapDecision.Ladder(null), back(3_595_000), "live sound is 1 to 5 s from the end")
        assertEquals(SwapDecision.Ladder(null), back(3_583_000), "a few seconds lost to the swap")
        assertEquals(SwapDecision.Ladder(3_570_000), back(3_570_000), "gone back 18 s")
        assertEquals(SwapDecision.Ladder(1_200_000), back(1_200_000))
        assertEquals(SwapDecision.Ladder(3_595_000), back(3_595_000, playWhenReady = false), "paused")
    }

    @Test
    fun withNoAudioRenditionHidingOnlyStopsVideoDecode() {
        val download = ScreenStream(mediaId = "event:7", ladderUri = DOWNLOAD, audioOnlyUri = null)

        assertEquals(SwapDecision.DisableVideoTrack, decideWhenHidden(download, now(uri = DOWNLOAD)))
        assertEquals(SwapDecision.RestoreVideoTrack, decideWhenVisible(download, now(uri = DOWNLOAD), null))
    }

    @Test
    fun aFailedStoppedOrFinishedStreamIsNotRestartedInTheBackground() {
        for (state in listOf(Player.STATE_IDLE, Player.STATE_ENDED)) {
            assertEquals(SwapDecision.DisableVideoTrack, decideWhenHidden(stream, now(state = state)), "state $state")
        }
    }

    @Test
    fun hiddenTheScreenLeavesAnItemItDidNotSetAlone() {
        val carsItem = now(uri = AUDIO_CAR, mediaId = "event:9")

        assertEquals(SwapDecision.None, decideWhenHidden(stream, carsItem))
        assertEquals(SwapDecision.None, decideWhenHidden(stream, now(uri = AUDIO_0)), "already swapped")
    }

    @Test
    fun seenAgainTheLadderComesBackWhereTheAudioWas() {
        assertEquals(SwapDecision.Ladder(900_000), decideWhenVisible(stream, now(uri = AUDIO_0, positionMs = 900_000), 600_000))
        assertEquals(SwapDecision.RestoreVideoTrack, decideWhenVisible(stream, now(uri = LADDER_0), null), "back within the grace period")
    }

    @Test
    fun seenAgainAfterTheCarPlayedTheSameEventTheLadderTakesOverAtTheCarsPosition() {
        val carsItem = now(uri = AUDIO_CAR, mediaId = "event:7", positionMs = 1_500_000)

        assertEquals(SwapDecision.Ladder(1_500_000), decideWhenVisible(stream, carsItem, handoffPositionMs = 600_000))
    }

    @Test
    fun seenAgainAfterTheCarMovedToAnotherEventTheScreenReclaimsItsOwnWhereItLeftOff() {
        val carsItem = now(uri = AUDIO_CAR, mediaId = "event:9", positionMs = 1_500_000)

        assertEquals(SwapDecision.Ladder(600_000), decideWhenVisible(stream, carsItem, handoffPositionMs = 600_000))
    }

    @Test
    fun seenAgainWithNothingToSwapOnlyRestoresVideo() {
        assertEquals(SwapDecision.RestoreVideoTrack, decideWhenVisible(stream, now(uri = null, mediaId = null), 600_000))
        assertEquals(
            SwapDecision.RestoreVideoTrack,
            decideWhenVisible(stream, now(uri = AUDIO_0, state = Player.STATE_IDLE), 600_000),
            "a failed stream is the error overlay's to retry",
        )
    }

    // ── The swapper against a real player ──────────────────────────────────────

    private fun itemFor(uri: String): MediaItem = playbackMediaItem(uri = uri, title = "Spring concert", mediaId = "event:7")

    private fun resolveLadder(): LadderMediaSourceBuilder.ItemResult {
        resolutions++
        if (!ladderAvailable) return LadderMediaSourceBuilder.ItemResult(DOWNLOAD, renditions = null)
        return ladder(resolutions)
    }

    private fun swapper(initial: LadderMediaSourceBuilder.ItemResult = ladder(0)) = BackgroundAudioSwapper(
        player = player,
        initial = initial,
        itemFor = ::itemFor,
        resolveLadder = { resolveLadder() },
    )

    /** What the screen's own effect does before the policy starts. */
    private fun Player.playScreenItem(uri: String = LADDER_0, positionMs: Long = 600_000) {
        setMediaItem(itemFor(uri), positionMs)
        prepare()
    }

    private val Player.uri: String? get() = currentMediaItem?.localConfiguration?.uri?.toString()
    private val Player.videoDisabled: Boolean
        get() = C.TRACK_TYPE_VIDEO in trackSelectionParameters.disabledTrackTypes

    @Test
    fun theSwapToAudioUsesFreshTokensAndKeepsTitleMediaIdAndPosition() = runTest {
        player.playScreenItem(positionMs = 600_000)
        val swapper = swapper()

        swapper.onHidden()

        assertEquals(audioUri(1), player.uri, "freshly resolved, not the token from playback start")
        assertEquals("event:7", player.currentMediaItem?.mediaId)
        assertEquals("Spring concert", player.currentMediaItem?.mediaMetadata?.title)
        assertEquals(600_000, player.currentPosition)
        assertFalse(player.videoDisabled)
    }

    @Test
    fun theSwapBackResolvesTheLadderAgainAtTheCurrentPosition() = runTest {
        player.playScreenItem(positionMs = 600_000)
        val swapper = swapper()
        swapper.onHidden()
        player.seekTo(840_000)

        swapper.onVisible()

        assertEquals(ladderUri(2), player.uri)
        assertEquals(840_000, player.currentPosition)
        assertEquals("event:7", player.currentMediaItem?.mediaId)
        assertEquals(2, resolutions)
    }

    @Test
    fun withoutALadderBackgroundPlaybackFallsBackToDisablingVideo() = runTest {
        player.playScreenItem(uri = DOWNLOAD)
        val swapper = swapper(initial = LadderMediaSourceBuilder.ItemResult(DOWNLOAD, renditions = null))

        swapper.onHidden()
        assertEquals(DOWNLOAD, player.uri)
        assertTrue(player.videoDisabled)
        assertEquals(0, resolutions, "nothing to resolve for a download")

        swapper.onVisible()
        assertEquals(DOWNLOAD, player.uri)
        assertFalse(player.videoDisabled)
    }

    @Test
    fun aFailedResolutionKeepsTheLadderPlayingRatherThanRiskAStaleAudioToken() = runTest {
        player.playScreenItem()
        val swapper = swapper()
        ladderAvailable = false

        swapper.onHidden()

        assertEquals(LADDER_0, player.uri)
        assertTrue(player.videoDisabled)
    }

    @Test
    fun aCarThatTookOverIsAnsweredWithVideoAndTheLadderOnReturn() = runTest {
        player.playScreenItem()
        val swapper = swapper()
        swapper.onHidden()
        // What CarLibraryCallback does for a car playing the same event from its list.
        player.setVideoTrackDisabled(true)
        player.setMediaItem(itemFor(AUDIO_CAR), 1_500_000)
        player.prepare()

        swapper.onVisible()

        assertEquals(ladderUri(2), player.uri)
        assertEquals(1_500_000, player.currentPosition)
        assertFalse(player.videoDisabled, "video must not stay disabled after the car")
    }

    @Test
    fun hidingAfterTheCarTookOverLeavesTheCarsItemAlone() = runTest {
        player.setMediaItem(
            playbackMediaItem(uri = AUDIO_CAR, title = "Another concert", mediaId = "event:9"),
        )
        player.prepare()
        val swapper = swapper()

        swapper.onHidden()

        assertEquals(AUDIO_CAR, player.uri)
        assertEquals(0, resolutions)
    }

    @Test
    fun aShortTripAwayDoesNotSwapAndALongOneDoes() = runTest {
        player.playScreenItem()
        val visible = MutableStateFlow(true)
        val job = launch { swapper().follow(visible, grace = 5.seconds) }
        runCurrent()

        visible.value = false
        advanceTimeBy(4.seconds)
        runCurrent()
        visible.value = true
        runCurrent()
        assertEquals(LADDER_0, player.uri, "back from Recents within the grace period")
        assertEquals(0, resolutions)

        visible.value = false
        advanceTimeBy(6.seconds)
        runCurrent()
        assertEquals(audioUri(1), player.uri)

        visible.value = true
        runCurrent()
        assertEquals(ladderUri(2), player.uri)
        job.cancel()
    }

    @Test
    fun aLinkTooSlowForAPictureDropsToSoundAtOnceAndBackAgain() = runTest {
        player.playScreenItem(positionMs = 600_000)
        val swapper = swapper()
        val tooSlow = MutableStateFlow(false)
        val job = launch { swapper.follow(MutableStateFlow(true), grace = 5.seconds, tooSlow = tooSlow) }
        runCurrent()
        assertEquals(false, swapper.playsSoundOnly)

        tooSlow.value = true
        runCurrent()
        assertEquals(audioUri(1), player.uri, "without the grace period a hidden screen gets")
        assertEquals(600_000, player.currentPosition)
        assertEquals(true, swapper.playsSoundOnly)

        tooSlow.value = false
        runCurrent()
        assertEquals(ladderUri(2), player.uri)
        job.cancel()
    }

    @Test
    fun onASlowLinkHidingAndReturningLeavesTheSoundAlone() = runTest {
        player.playScreenItem()
        val visible = MutableStateFlow(true)
        val job = launch { swapper().follow(visible, grace = 5.seconds, tooSlow = MutableStateFlow(true)) }
        runCurrent()
        assertEquals(audioUri(1), player.uri)

        visible.value = false
        advanceTimeBy(6.seconds)
        runCurrent()
        visible.value = true
        runCurrent()

        assertEquals(audioUri(1), player.uri)
        assertEquals(1, resolutions)
        job.cancel()
    }

    @Test
    fun aSlowLinkWithNoSoundToBeHadKeepsWhatPictureThereIs() = runTest {
        player.playScreenItem()
        ladderAvailable = false

        swapper().onTooSlow()

        assertEquals(LADDER_0, player.uri)
        assertFalse(player.videoDisabled, "that would download as much, for no picture")
    }

    @Test
    fun aSlowLinkLeavesTheCarsItemAlone() = runTest {
        player.playScreenItem()
        val swapper = swapper()
        player.carPlays(mediaId = "event:9")

        swapper.onTooSlow()

        assertEquals(AUDIO_CAR, player.uri)
        assertEquals(null, swapper.playsSoundOnly)
    }

    /** Runs the coroutines due now and the player's posted callbacks, such as onEvents. */
    private fun TestScope.settle() {
        runCurrent()
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** What CarLibraryCallback does for an event picked from the car's browse list. */
    private fun Player.carPlays(mediaId: String) {
        setVideoTrackDisabled(true)
        setMediaItem(playbackMediaItem(uri = AUDIO_CAR, title = "Another concert", mediaId = mediaId))
        prepare()
    }

    /**
     * The sequence that showed the gap on a phone: an earlier lock and unlock, then the car
     * picking another event while the player screen was in front. The screen used to
     * reclaim its event where the lock had left it, minutes behind.
     */
    @Test
    fun aCarThatTakesOverWhileTheScreenIsInFrontIsReclaimedWhereItTookOver() = runTest {
        player.playScreenItem(positionMs = 600_000)
        val visible = MutableStateFlow(true)
        val job = launch { swapper().follow(visible, grace = 5.seconds) }
        settle()
        visible.value = false
        advanceTimeBy(6.seconds)
        settle()
        visible.value = true
        settle()
        assertEquals(ladderUri(2), player.uri, "back from the earlier lock")
        player.seekTo(1_200_000)
        settle()

        player.carPlays(mediaId = "event:9")
        settle()
        visible.value = false
        advanceTimeBy(6.seconds)
        settle()
        assertEquals(AUDIO_CAR, player.uri, "hidden, the car's item is left alone")
        visible.value = true
        settle()

        assertEquals(ladderUri(3), player.uri)
        assertEquals(1_200_000, player.currentPosition, "where the car took over, not where the lock left it")
        assertFalse(player.videoDisabled)
        job.cancel()
    }

    @Test
    fun aCarThatMovesOnWhileTheScreenIsHiddenIsReclaimedWhereTheAudioHadReached() = runTest {
        player.playScreenItem(positionMs = 600_000)
        val visible = MutableStateFlow(true)
        val job = launch { swapper().follow(visible, grace = 5.seconds) }
        settle()
        visible.value = false
        advanceTimeBy(6.seconds)
        settle()
        assertEquals(audioUri(1), player.uri)
        player.seekTo(750_000) // the audio plays on in the pocket
        settle()

        player.carPlays(mediaId = "event:9")
        settle()
        visible.value = true
        settle()

        assertEquals(ladderUri(2), player.uri)
        assertEquals(750_000, player.currentPosition)
        job.cancel()
    }

    @Test
    fun inTheCarTheScreenKeepsTheCarsAudioAndTakesVideoBackWhenTheCarIsGone() = runTest {
        player.playScreenItem(positionMs = 600_000)
        val started = MutableStateFlow(true)
        val inCar = MutableStateFlow(false)
        val job = launch { swapper().follow(screenSeen(started, inCar), grace = 5.seconds) }
        settle()

        // Plugged in: the service hands the screen's event to the car's audio.
        inCar.value = true
        player.setVideoTrackDisabled(true)
        player.setMediaItem(playbackMediaItem(uri = AUDIO_CAR, title = "Spring concert", mediaId = "event:7"), 900_000)
        player.prepare()
        settle()
        advanceTimeBy(6.seconds)
        settle()
        started.value = false
        advanceTimeBy(6.seconds)
        settle()
        started.value = true
        settle()
        assertEquals(AUDIO_CAR, player.uri, "no video in the car, even after a hide and a return")
        assertTrue(player.videoDisabled)
        assertEquals(0, resolutions)

        inCar.value = false
        settle()

        assertEquals(ladderUri(1), player.uri)
        assertEquals(900_000, player.currentPosition, "where the car's audio had reached")
        assertFalse(player.videoDisabled)
        job.cancel()
    }

    @Test
    fun theFirstLookOnlyClearsAVideoFlagACarLeftBehind() = runTest {
        player.setVideoTrackDisabled(true)
        player.playScreenItem()
        val job = launch { swapper().follow(MutableStateFlow(true)) }
        runCurrent()

        assertFalse(player.videoDisabled)
        assertEquals(LADDER_0, player.uri)
        assertEquals(0, resolutions)
        job.cancel()
    }

    /**
     * The screen drives the service's player through a [MediaController] in the same
     * process. The decisions compare item URIs, so this checks that an item someone else
     * set on the player (as the car does) reaches the controller with its URI, and that a
     * swap made through the controller lands on the player.
     */
    @Test
    fun throughAMediaControllerTheCarsItemIsVisibleAndTheSwapLands() = runTest {
        val session = MediaSession.Builder(context, player).setId("background-audio-test").build()
        val future = MediaController.Builder(context, session.token).buildAsync()
        runMainLooperUntil { future.isDone }
        val controller = future.get()
        try {
            controller.playScreenItem()
            shadowOf(Looper.getMainLooper()).idle()
            val swapper = BackgroundAudioSwapper(controller, ladder(0), ::itemFor) { resolveLadder() }

            swapper.onHidden()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(audioUri(1), player.uri)

            player.setVideoTrackDisabled(true)
            player.setMediaItem(itemFor(AUDIO_CAR), 1_500_000)
            player.prepare()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(AUDIO_CAR, controller.uri, "the controller sees the car's URI")

            swapper.onVisible()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(ladderUri(2), player.uri)
            assertFalse(player.videoDisabled)
        } finally {
            controller.release()
            session.release()
        }
    }

    /**
     * The takeover watch listens on the screen's [MediaController], so the car's replacement
     * has to reach it as a discontinuity that still carries the old position.
     */
    @Test
    fun throughAMediaControllerATakeoverIsSeenWithItsPosition() = runTest {
        val session = MediaSession.Builder(context, player).setId("takeover-test").build()
        val future = MediaController.Builder(context, session.token).buildAsync()
        runMainLooperUntil { future.isDone }
        val controller = future.get()
        try {
            controller.playScreenItem(positionMs = 900_000)
            settle()
            val visible = MutableStateFlow(true)
            val swapper = BackgroundAudioSwapper(controller, ladder(0), ::itemFor) { resolveLadder() }
            val job = launch { swapper.follow(visible, grace = 5.seconds) }
            settle()

            player.carPlays(mediaId = "event:9")
            settle()
            assertEquals(AUDIO_CAR, controller.uri)
            visible.value = false
            advanceTimeBy(6.seconds)
            settle()
            visible.value = true
            settle()

            assertEquals(ladderUri(1), player.uri)
            assertEquals(900_000, player.currentPosition)
            job.cancel()
        } finally {
            controller.release()
            session.release()
        }
    }

    private fun rendition(tier: RenditionTier, chunklistUri: String) = ProbedRendition(
        tier = tier,
        bandwidthBitsPerSecond = 1,
        width = 0,
        height = 0,
        codecs = "",
        chunklistUri = chunklistUri,
    )

    private fun ladder(token: Int) = LadderMediaSourceBuilder.ItemResult(
        mediaItemUri = ladderUri(token),
        renditions = listOf(
            rendition(RenditionTier.P720, "https://streams.example/live/event7/chunklist_w$token.m3u8"),
            rendition(RenditionTier.AUDIO, audioUri(token)),
        ),
    )

    private companion object {
        fun ladderUri(token: Int) = "data:application/x-mpegURL;base64,LADDER$token"
        fun audioUri(token: Int) = "https://streams.example/live/event7_aac/chunklist_w$token.m3u8"

        val LADDER_0 = ladderUri(0)
        val AUDIO_0 = audioUri(0)
        const val AUDIO_CAR = "https://streams.example/live/event7_aac/chunklist_wCAR.m3u8"
        const val DOWNLOAD = "https://streams.example/live/event7_360p/playlist.m3u8"
    }
}
