package com.livingpresence.inner.circle.squared

import android.content.Context
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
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
        playWhenReady: Boolean = true,
        errorCode: Int? = null,
    ) = NowPlaying(
        mediaId,
        AUDIO,
        state,
        positionMs,
        durationMs,
        isLive,
        livePositionMs = if (isLive) durationMs - 12_000 else C.TIME_UNSET,
        playWhenReady = playWhenReady,
        errorCode = errorCode,
    )

    private fun failed(errorCode: Int, isLive: Boolean = false, positionMs: Long = 1_200_000, playWhenReady: Boolean = true) =
        now(state = Player.STATE_IDLE, errorCode = errorCode, isLive = isLive, positionMs = positionMs, playWhenReady = playWhenReady)

    /** What keeps a download from being removed while it plays. */
    @Test
    fun thePlayerTellsWhatItPlaysUntilItIsEmptied() {
        val playing = MutableStateFlow<String?>(null)
        player.reportUriTo(playing)

        player.setMediaItem(MediaItem.fromUri("https://public.example/live/event15_360p/playlist.m3u8?DVR#recording=60000"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("https://public.example/live/event15_360p/playlist.m3u8?DVR#recording=60000", playing.value)

        player.clearMediaItems()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(null, playing.value)
    }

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
    fun retryAfterALostConnectionCarriesOnWhereTheRecordingStopped() {
        for (code in listOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        )) {
            assertEquals(ScreenStart.Recover(1_200_000), screenStart(failed(code), "event:7"), "error $code")
        }
    }

    @Test
    fun retryAfterMedia3sTenMinuteBufferingLimitCarriesOnToo() {
        assertEquals(
            ScreenStart.Recover(1_200_000),
            screenStart(failed(PlaybackException.ERROR_CODE_TIMEOUT), "event:7"),
        )
    }

    @Test
    fun retryAfterAndroidTookTheDecoderAwayCarriesOnToo() {
        assertEquals(
            ScreenStart.Recover(1_200_000),
            screenStart(failed(PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED), "event:7"),
        )
    }

    @Test
    fun retryOnALiveEventAfterALostConnectionGoesBackToLive() {
        val code = PlaybackException.ERROR_CODE_TIMEOUT
        assertEquals(
            ScreenStart.Recover(null),
            screenStart(failed(code, isLive = true, positionMs = 3_590_000), "event:7"),
            "a live viewer goes back to live",
        )
        assertEquals(
            ScreenStart.Recover(1_200_000),
            screenStart(failed(code, isLive = true, positionMs = 1_200_000), "event:7"),
            "one who had gone back keeps their place",
        )
        assertEquals(
            ScreenStart.Recover(3_590_000),
            screenStart(failed(code, isLive = true, positionMs = 3_590_000, playWhenReady = false), "event:7"),
            "and so does one who had paused",
        )
    }

    @Test
    fun retryAfterAnyOtherFailureStartsOver() {
        for (code in listOf(
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
            PlaybackException.ERROR_CODE_UNSPECIFIED,
        )) {
            assertEquals(ScreenStart.Fresh, screenStart(failed(code), "event:7"), "error $code")
        }
    }

    @Test
    fun aStoppedOrFinishedPlayerStartsFresh() {
        assertEquals(ScreenStart.Fresh, screenStart(now(state = Player.STATE_IDLE), "event:7"), "stopped")
        assertEquals(ScreenStart.Fresh, screenStart(now(state = Player.STATE_ENDED), "event:7"), "finished")
        assertEquals(
            ScreenStart.Fresh,
            screenStart(failed(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED).copy(mediaId = "event:9"), "event:7"),
            "a lost connection on another event",
        )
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

    /**
     * The service's player as it is after a failure: idle with [error], everything else as it
     * was. Preparing it again clears the error, as it does on a real player.
     */
    private class FailedPlayer(player: Player, var error: PlaybackException?) : ForwardingPlayer(player) {
        override fun getPlayerError(): PlaybackException? = error

        override fun getPlaybackState(): Int = if (error != null) Player.STATE_IDLE else super.getPlaybackState()

        override fun prepare() {
            error = null
            super.prepare()
        }
    }

    private fun failure(code: Int) = PlaybackException("failed", null, code)

    @Test
    fun retryAfterALostConnectionPreparesTheSameStreamAgainWhereItStoppedAndPlays() {
        servicePlays(LADDER, positionMs = 1_200_000, playing = false)
        val failed = FailedPlayer(player, failure(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))

        failed.openScreenItem(item(LADDER))

        assertEquals(LADDER, player.uri)
        assertEquals(1_200_000, player.currentPosition)
        assertTrue(player.playWhenReady, "Retry plays")
        assertEquals(null, failed.playerError, "prepared again")
    }

    @Test
    fun retryAfterALostConnectionTakesTheFreshLadderWhereTheOldOneStopped() {
        servicePlays(LADDER, positionMs = 1_200_000, playing = true)
        val failed = FailedPlayer(player, failure(PlaybackException.ERROR_CODE_TIMEOUT))

        failed.openScreenItem(item(FRESH_LADDER))

        assertEquals(FRESH_LADDER, player.uri)
        assertEquals(1_200_000, player.currentPosition)
        assertTrue(player.playWhenReady)
    }

    @Test
    fun retryAfterAnyOtherFailureStartsTheRecordingOver() {
        servicePlays(LADDER, positionMs = 1_200_000, playing = true)
        val failed = FailedPlayer(player, failure(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))

        failed.openScreenItem(item(FRESH_LADDER))

        assertEquals(FRESH_LADDER, player.uri)
        assertEquals(0, player.currentPosition)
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
        const val FRESH_LADDER = "data:application/x-mpegURL;base64,FRESHLADDER"
        const val AUDIO = "https://streams.example/live/event7_aac/chunklist_w1.m3u8"
    }
}
