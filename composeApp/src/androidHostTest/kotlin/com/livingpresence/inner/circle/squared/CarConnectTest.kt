package com.livingpresence.inner.circle.squared

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
import com.livingpresence.mediakit.EventInfo
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Plugging the phone into Android Auto while it plays: what the phone shows goes to the
 * car's audio-only item at the same position, as if the car had picked it.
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

    /** Completes the car's resolution when the test says so; complete it up front to skip the wait. */
    private var resolution = CompletableDeferred<Unit>().apply { complete(Unit) }

    @Before
    fun setUp() {
        player = TestExoPlayerBuilder(context).setMediaSourceFactory(FakeMediaSourceFactory()).build()
    }

    @After
    fun tearDown() {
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

    private companion object {
        const val LADDER = "data:application/x-mpegURL;base64,LADDER"
        const val CAR_AUDIO = "https://streams.example/live/event7_aac/chunklist_wCAR.m3u8"
        const val OTHER = "https://streams.example/live/event9_aac/chunklist_w1.m3u8"
    }
}
