package com.livingpresence.inner.circle.squared

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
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
 * How the player screen sets its item: fresh when it opens an event, carrying on when the
 * service already plays that event, as it does under a screen Android destroyed and rebuilt.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerScreenItemTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var player: ExoPlayer

    @Before
    fun setUp() {
        player = TestExoPlayerBuilder(context).setMediaSourceFactory(FakeMediaSourceFactory()).build()
    }

    @After
    fun tearDown() {
        player.release()
    }

    private fun now(
        mediaId: String? = "event:7",
        state: Int = Player.STATE_READY,
        positionMs: Long = 1_200_000,
        durationMs: Long = 3_600_000,
        isLive: Boolean = false,
    ) = NowPlaying(
        mediaId,
        AUDIO,
        state,
        positionMs,
        durationMs,
        isLive,
        livePositionMs = if (isLive) durationMs - 12_000 else C.TIME_UNSET,
    )

    @Test
    fun anEventTheServiceIsNotPlayingStartsFresh() {
        assertEquals(ScreenStart.Fresh, screenStart(now(mediaId = null, state = Player.STATE_IDLE), "event:7"), "nothing playing")
        assertEquals(ScreenStart.Fresh, screenStart(now(mediaId = "event:9"), "event:7"), "another event")
        assertEquals(ScreenStart.Fresh, screenStart(now(), mediaId = null), "a video outside the feed has no ID to match")
    }

    @Test
    fun theEventTheServiceIsPlayingCarriesOnWhereItIs() {
        assertEquals(ScreenStart.Continue(1_200_000), screenStart(now(), "event:7"))
        assertEquals(ScreenStart.Continue(1_200_000), screenStart(now(state = Player.STATE_BUFFERING), "event:7"))
        assertEquals(
            ScreenStart.Continue(null),
            screenStart(now(isLive = true, positionMs = 3_590_000), "event:7"),
            "a live viewer stays live",
        )
    }

    @Test
    fun aFailedOrFinishedPlayerStartsFreshSoRetryStartsOver() {
        for (state in listOf(Player.STATE_IDLE, Player.STATE_ENDED)) {
            assertEquals(ScreenStart.Fresh, screenStart(now(state = state), "event:7"), "state $state")
        }
    }

    // ── Against a real player ───────────────────────────────────────────────────

    private fun item(uri: String, mediaId: String = "event:7"): MediaItem =
        playbackMediaItem(uri = uri, title = "Spring concert", mediaId = mediaId)

    private val Player.uri: String? get() = currentMediaItem?.localConfiguration?.uri?.toString()

    /** The service, playing on with no screen: paused at [positionMs], or playing. */
    private fun servicePlays(uri: String, mediaId: String = "event:7", positionMs: Long = 1_200_000, playing: Boolean = false) {
        player.setMediaItem(item(uri, mediaId), positionMs)
        player.prepare()
        player.playWhenReady = playing
    }

    @Test
    fun openingAnEventOnAnIdlePlayerPlaysItFromTheStart() {
        player.openScreenItem(item(LADDER))

        assertEquals(LADDER, player.uri)
        assertEquals(0, player.currentPosition)
        assertTrue(player.playWhenReady)
    }

    @Test
    fun aRebuiltScreenOverItsOwnEventTakesItsLadderBackWhereTheAudioHadReached() {
        servicePlays(AUDIO, positionMs = 1_200_000, playing = false)

        player.openScreenItem(item(LADDER))

        assertEquals(LADDER, player.uri, "video again")
        assertEquals(1_200_000, player.currentPosition)
        assertFalse(player.playWhenReady, "paused stays paused")
    }

    @Test
    fun aRebuiltScreenOverTheStreamAlreadyPlayingLeavesItAlone() {
        servicePlays(LADDER, positionMs = 1_200_000, playing = true)
        var replaced = 0
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                replaced++
            }
        })

        player.openScreenItem(item(LADDER))

        assertEquals(0, replaced)
        assertEquals(1_200_000, player.currentPosition)
        assertTrue(player.playWhenReady)
    }

    @Test
    fun openingAnotherEventThanTheOnePlayingStartsItFresh() {
        servicePlays(AUDIO, mediaId = "event:9", positionMs = 1_200_000, playing = false)

        player.openScreenItem(item(LADDER))

        assertEquals(LADDER, player.uri)
        assertEquals("event:7", player.currentMediaItem?.mediaId)
        assertEquals(0, player.currentPosition)
        assertTrue(player.playWhenReady)
    }

    private companion object {
        const val LADDER = "data:application/x-mpegURL;base64,LADDER"
        const val AUDIO = "https://streams.example/live/event7_aac/chunklist_w1.m3u8"
    }
}
