package com.livingpresence.inner.circle.squared

import android.content.Context
import android.media.AudioManager
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper.advance
import androidx.test.core.app.ApplicationProvider
import com.livingpresence.mediakit.EventInfo
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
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
 * Plugging the phone into Android Auto while it plays: what the phone shows goes to the
 * car's audio-only item at the same position, as if the car had picked it, and plays on
 * through the pause Android Auto's audio focus causes.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CarConnectTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val feed = listOf(EventInfo(eventNumber = 7, isLive = false, durationMs = 3_600_000, title = "Spring concert"))
    private lateinit var player: ExoPlayer
    private var connected = true
    private var captionStops = 0
    private val resolved = mutableListOf<Int>()
    private val carConnection = MutableStateFlow(false)
    private var nowMs = 0L
    private var following: Job? = null

    /** Completes the car's resolution when the test says so; complete it up front to skip the wait. */
    private var resolution = CompletableDeferred<Unit>().apply { complete(Unit) }

    @Before
    fun setUp() {
        player = TestExoPlayerBuilder(context).setMediaSourceFactory(FakeMediaSourceFactory()).build()
    }

    @After
    fun tearDown() {
        following?.cancel()
        player.release()
    }

    private fun callback() = CarLibraryCallback(
        appPackageName = context.packageName,
        scope = CoroutineScope(Dispatchers.Unconfined),
        catalog = CarCatalog(
            HttpClient(MockEngine { respond("", HttpStatusCode.InternalServerError) }),
            publishedFeed = MutableStateFlow(feed),
        ),
        downloads = CarDownloads(states = { emptyMap() }, indexChanges = emptyFlow(), memberSignedIn = MutableStateFlow(false)),
        resolveItem = { event ->
            resolution.await()
            resolved += event.eventNumber
            playbackMediaItem(uri = CAR_AUDIO, title = event.title, mediaId = CarMediaIds.forEvent(event.eventNumber))
        },
        lastPlayed = LastPlayedStore(context.getSharedPreferences("car_connect_test", Context.MODE_PRIVATE)),
        stopCaptions = { captionStops++ },
        carConnected = { connected },
    )

    private val Player.uri: String? get() = currentMediaItem?.localConfiguration?.uri?.toString()

    /** The player screen's ladder for Event 7, loaded at [positionMs]. */
    private fun screenPlays(mediaId: String? = "event:7", positionMs: Long = 1_200_000, playing: Boolean = true) {
        player.setMediaItem(playbackMediaItem(uri = LADDER, title = "Spring concert", mediaId = mediaId), positionMs)
        player.prepare()
        player.playWhenReady = playing
    }

    /** The service's wiring: the car's connection feeds the hand-over and the focus resume. */
    private fun followCar() {
        val callback = callback()
        following = CoroutineScope(Dispatchers.Unconfined).launch {
            player.followCarConnection(carConnection, callback::onCarConnected, CarFocusResume(clock = { nowMs }))
        }
    }

    /** The screen's ladder playing and holding the audio focus, as the service's player does. */
    private fun screenPlaysWithFocus() {
        player.setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus = */ true)
        screenPlays(positionMs = 2_000, playing = true)
        advance(player).untilState(Player.STATE_READY)
    }

    /** Another app takes the audio focus for good, as Android Auto does as it connects. */
    private fun focusLost() {
        val audioManager = context.getSystemService(AudioManager::class.java)
        shadowOf(audioManager).lastAudioFocusRequest.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        advance(player).untilPendingCommandsAreFullyHandled()
    }

    private fun connect() {
        carConnection.value = true
        advance(player).untilPendingCommandsAreFullyHandled()
    }

    @Test
    fun onlyALoadedStreamWithVideoOnIsHandedOver() {
        fun now(state: Int) = NowPlaying("event:7", LADDER, state, 0, 3_600_000, isLive = false)

        assertTrue(handsOverOnConnect(now(Player.STATE_READY), videoTrackDisabled = false))
        assertTrue(handsOverOnConnect(now(Player.STATE_BUFFERING), videoTrackDisabled = false))
        assertFalse(handsOverOnConnect(now(Player.STATE_IDLE), videoTrackDisabled = false), "nothing loaded")
        assertFalse(handsOverOnConnect(now(Player.STATE_ENDED), videoTrackDisabled = false), "finished")
        assertFalse(handsOverOnConnect(now(Player.STATE_READY), videoTrackDisabled = true), "already audio, as a car's item is")
    }

    @Test
    fun connectingHandsTheScreensEventToTheCarsAudioWhereItWas() {
        screenPlays(positionMs = 1_200_000, playing = true)

        callback().onCarConnected(player)

        assertEquals(CAR_AUDIO, player.uri)
        assertEquals("event:7", player.currentMediaItem?.mediaId)
        assertEquals(1_200_000, player.currentPosition)
        assertTrue(player.playWhenReady, "playing stays playing")
        assertTrue(player.videoTrackDisabled)
        assertEquals(1, captionStops)
    }

    @Test
    fun connectingLeavesAnIdlePlayerAndOneAlreadyOnAudioAlone() {
        player.setMediaItem(playbackMediaItem(uri = LADDER, title = "Spring concert", mediaId = "event:7"))
        callback().onCarConnected(player)
        assertEquals(LADDER, player.uri, "idle")
        assertFalse(player.videoTrackDisabled)

        player.prepare()
        player.setVideoTrackDisabled(true)
        callback().onCarConnected(player)
        assertEquals(LADDER, player.uri, "video already off")

        assertEquals(0, captionStops)
        assertTrue(resolved.isEmpty())
    }

    @Test
    fun connectingWithAVideoOutsideTheFeedOnlyTurnsVideoOff() {
        screenPlays(mediaId = null)

        callback().onCarConnected(player)

        assertEquals(LADDER, player.uri)
        assertTrue(player.videoTrackDisabled)
        assertEquals(1, captionStops)
        assertTrue(resolved.isEmpty())
    }

    @Test
    fun aViewerWhoMovedOnWhileTheCarsItemResolvedIsLeftAlone() {
        screenPlays()
        resolution = CompletableDeferred()

        callback().onCarConnected(player)
        assertTrue(player.videoTrackDisabled, "video goes off at once")
        player.setMediaItem(playbackMediaItem(uri = OTHER, title = "Another concert", mediaId = "event:9"))
        resolution.complete(Unit)

        assertEquals(OTHER, player.uri)
    }

    @Test
    fun aCarThatLeftWhileItsItemResolvedLeavesTheScreensStream() {
        screenPlays()
        resolution = CompletableDeferred()

        callback().onCarConnected(player)
        connected = false
        resolution.complete(Unit)

        assertEquals(LADDER, player.uri)
        assertEquals(1_200_000, player.currentPosition)
    }

    @Test
    fun aFocusLossJustBeforeTheConnectionPlaysOnInTheCar() {
        followCar()
        screenPlaysWithFocus()

        focusLost()
        assertFalse(player.playWhenReady, "the player pauses on the loss")
        nowMs += 700
        connect()

        assertEquals(CAR_AUDIO, player.uri)
        assertTrue(player.playWhenReady, "plays on with nobody pressing play")
    }

    @Test
    fun aFocusLossJustAfterTheConnectionPlaysOnInTheCar() {
        followCar()
        screenPlaysWithFocus()

        connect()
        assertEquals(CAR_AUDIO, player.uri)
        nowMs += 700
        focusLost()

        assertTrue(player.playWhenReady, "plays on with nobody pressing play")
        assertEquals(CAR_AUDIO, player.uri)
    }

    @Test
    fun aViewerWhoPausedBeforeConnectingStaysPaused() {
        followCar()
        screenPlaysWithFocus()
        player.pause()
        advance(player).untilPendingCommandsAreFullyHandled()

        nowMs += 700
        connect()

        assertEquals(CAR_AUDIO, player.uri, "still handed over")
        assertFalse(player.playWhenReady)
    }

    @Test
    fun aFocusLossLongBeforeConnectingStaysPaused() {
        followCar()
        screenPlaysWithFocus()

        focusLost()
        nowMs += CarFocusResume.WINDOW_MS + 1
        connect()

        assertFalse(player.playWhenReady)
    }

    @Test
    fun aFocusLossLongAfterConnectingStaysPaused() {
        followCar()
        screenPlaysWithFocus()

        connect()
        nowMs += CarFocusResume.WINDOW_MS + 1
        focusLost()

        assertFalse(player.playWhenReady)
    }

    @Test
    fun aPauseForAnotherReasonRightAfterConnectingStaysPaused() {
        followCar()
        screenPlaysWithFocus()

        connect()
        nowMs += 700
        player.pause()
        advance(player).untilPendingCommandsAreFullyHandled()

        assertFalse(player.playWhenReady)
    }

    @Test
    fun itPlaysOnOnlyOnce() {
        followCar()
        screenPlaysWithFocus()

        connect()
        nowMs += 700
        focusLost()
        assertTrue(player.playWhenReady)
        nowMs += 500
        focusLost()

        assertFalse(player.playWhenReady, "a second loss is left alone")
    }

    @Test
    fun onlyAFocusLossNearAConnectionCounts() {
        assertTrue(resumesAfterCarFocus(focusPausedAtMs = 1_000, connectedAtMs = 1_700, windowMs = 5_000))
        assertTrue(resumesAfterCarFocus(focusPausedAtMs = 1_700, connectedAtMs = 1_000, windowMs = 5_000))
        assertTrue(resumesAfterCarFocus(focusPausedAtMs = 0, connectedAtMs = 5_000, windowMs = 5_000), "at the edge")
        assertFalse(resumesAfterCarFocus(focusPausedAtMs = 0, connectedAtMs = 5_001, windowMs = 5_000))
        assertFalse(resumesAfterCarFocus(focusPausedAtMs = 5_001, connectedAtMs = 0, windowMs = 5_000))
        assertFalse(resumesAfterCarFocus(focusPausedAtMs = null, connectedAtMs = 1_000, windowMs = 5_000))
        assertFalse(resumesAfterCarFocus(focusPausedAtMs = 1_000, connectedAtMs = null, windowMs = 5_000))
    }

    @Test
    fun eachConnectionPlaysOnOnceAndOtherPausesNeverDo() {
        val resume = CarFocusResume(clock = { nowMs })
        val focusLoss = Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS

        assertFalse(resume.onConnectionChanged(true))
        assertFalse(resume.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST))
        assertFalse(resume.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY))
        assertTrue(resume.onPlayWhenReadyChanged(false, focusLoss))
        assertFalse(resume.onPlayWhenReadyChanged(false, focusLoss), "once per connection")

        assertFalse(resume.onConnectionChanged(false))
        assertFalse(resume.onPlayWhenReadyChanged(false, focusLoss), "not connected")
        nowMs += 60_000
        assertFalse(resume.onConnectionChanged(true), "that loss is long past")
        nowMs += 700
        assertTrue(resume.onPlayWhenReadyChanged(false, focusLoss), "a new connection plays on again")
    }

    private companion object {
        const val LADDER = "data:application/x-mpegURL;base64,LADDER"
        const val CAR_AUDIO = "https://streams.example/live/event7_aac/chunklist_wCAR.m3u8"
        const val OTHER = "https://streams.example/live/event9_aac/chunklist_w1.m3u8"
    }
}
