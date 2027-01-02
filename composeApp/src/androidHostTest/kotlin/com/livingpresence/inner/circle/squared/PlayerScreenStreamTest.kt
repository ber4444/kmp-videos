package com.livingpresence.inner.circle.squared

import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
import com.livingpresence.mediakit.EventInfo
import com.livingpresence.mediakit.ProbedRendition
import com.livingpresence.mediakit.RenditionTier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours

/**
 * The service's side of the background swap: it goes on after the player screen's activity,
 * which published the stream, is gone. The swap itself is in [BackgroundAudioPolicyTest].
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerScreenStreamTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val service = CoroutineScope(Dispatchers.Main.immediate)
    private val inCar = MutableStateFlow(false)
    private lateinit var player: ExoPlayer

    /** The stream URLs the player was given, in order. */
    private val played = mutableListOf<String?>()

    /** Every resolution hands out new `w` tokens, as Wowza does. The screens' own are 100 up. */
    private var resolutions = 0

    @Before
    fun setUp() {
        // Robolectric moves the clock on by 15 ms for every frame anything draws, so enough
        // of them ran out the grace period on CI. Held, only [pass] moves it.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        PublishedFeed.publish(
            listOf(EventInfo(eventNumber = 7, isLive = false, durationMs = 3_600_000, title = "Spring concert", streamUrl = EVENT)),
        )
        // An hour long, as in BackgroundAudioPolicyTest, so that positions aren't clamped.
        val anEvent = FakeTimeline.TimelineWindowDefinition.Builder().setDurationUs(1.hours.inWholeMicroseconds)
        player = TestExoPlayerBuilder(context).setMediaSourceFactory(FakeMediaSourceFactory(anEvent)).build()
        player.addListener(
            object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    played += mediaItem?.localConfiguration?.uri?.toString()
                }
            },
        )
        service.launch {
            player.followPlayerScreen(PlayerScreenStream.state, inCar) { url ->
                assertEquals(EVENT, url)
                ladder(++resolutions)
            }
        }
    }

    @After
    fun tearDown() {
        service.cancel()
        player.release()
        PlayerScreenStream.close()
        PublishedFeed.clear()
    }

    /** A player screen in an activity of its own, having resolved [result] and set its item. */
    private fun openScreen(result: LadderMediaSourceBuilder.ItemResult): ActivityController<ComponentActivity> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        controller.get().setContent { BackgroundAudioPolicy(result, sourceUrl = EVENT, reloadToken = 0) }
        controller.start().resume().visible()
        pass(seconds = 0)
        player.openScreenItem(playbackMediaItem(uri = result.mediaItemUri, sourceUrl = EVENT))
        pass(seconds = 0)
        return controller
    }

    /** In small steps, as a held frame is drawn only when the clock stops after it is due. */
    private fun pass(seconds: Int) = repeat(seconds * 20 + 1) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
    }

    @Test
    fun anActivityDestroyedWithinTheGracePeriodStillDropsToAudio() {
        val screen = openScreen(ladder(100))

        screen.pause().stop()
        pass(seconds = 1)
        screen.destroy()
        pass(seconds = 2)
        assertEquals(listOf<String?>(ladderUri(100)), played, "within the grace period")

        pass(seconds = 3)
        assertEquals(listOf<String?>(ladderUri(100), audioUri(1)), played)
    }

    @Test
    fun aScreenThatGoesWhileItIsSeenCountsAsHidden() {
        val screen = openScreen(ladder(100))

        // Its composition is disposed with the activity still started.
        screen.get().setContent { }
        pass(seconds = 6)

        assertEquals(listOf<String?>(ladderUri(100), audioUri(1)), played)
    }

    @Test
    fun anActivityRecreatedWhileItIsSeenDoesNotSwap() {
        openScreen(ladder(100)).pause().stop().destroy()
        pass(seconds = 1)
        openScreen(ladder(101))
        pass(seconds = 20)

        assertEquals(listOf<String?>(ladderUri(100), ladderUri(101)), played, "the screens' own items and no other")
        assertEquals(0, resolutions)
    }

    @Test
    fun aScreenRebuiltAfterTheSwapTakesItsLadderBackOnceAndWhereTheAudioHadReached() {
        openScreen(ladder(100)).pause().stop().destroy()
        player.seekTo(600_000)
        pass(seconds = 6)
        assertEquals(audioUri(1), played.last())
        player.seekTo(900_000)

        val rebuilt = openScreen(ladder(101))
        pass(seconds = 6)

        assertEquals(listOf<String?>(ladderUri(100), audioUri(1), ladderUri(101)), played)
        assertEquals(1, resolutions, "the service must not put a ladder of its own back as well")
        assertEquals(900_000, player.currentPosition / 100_000 * 100_000)

        // And the rebuilt screen is followed like the first.
        rebuilt.pause().stop()
        pass(seconds = 6)
        assertEquals(audioUri(2), played.last())
    }

    @Test
    fun theSameActivitySeenAgainGetsItsVideoBackFromTheService() {
        val screen = openScreen(ladder(100))
        screen.pause().stop()
        pass(seconds = 6)

        screen.restart().start().resume()
        pass(seconds = 1)

        assertEquals(listOf<String?>(ladderUri(100), audioUri(1), ladderUri(2)), played)
        assertFalse(player.videoTrackDisabled)
    }

    @Test
    fun aClosedPlayerIsNotStartedAgain() {
        val screen = openScreen(ladder(100))

        // What the screen's close button does, and then the activity goes.
        player.stop()
        player.clearMediaItems()
        PlayerScreenStream.close()
        screen.pause().stop().destroy()
        pass(seconds = 6)

        assertNull(PlayerScreenStream.state.value)
        assertEquals(listOf(ladderUri(100), null), played)
        assertEquals(0, resolutions)
    }

    private fun rendition(tier: RenditionTier, chunklistUri: String) = ProbedRendition(
        tier = tier,
        bandwidthBitsPerSecond = 1_000_000,
        width = 1280,
        height = 720,
        codecs = "avc1.4d401f,mp4a.40.2",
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
        const val EVENT = "https://streams.example/live/event7/playlist.m3u8?DVR"
        fun ladderUri(token: Int) = "data:application/x-mpegURL;base64,LADDER$token"
        fun audioUri(token: Int) = "https://streams.example/live/event7_aac/chunklist_w$token.m3u8"
    }
}
