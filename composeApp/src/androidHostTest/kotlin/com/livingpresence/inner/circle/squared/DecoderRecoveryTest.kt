package com.livingpresence.inner.circle.squared

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.ExoPlayerTestRunner
import androidx.media3.test.utils.FakeMediaSource
import androidx.media3.test.utils.FakeRenderer
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.RobolectricUtil.runMainLooperUntil
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [DecoderRecovery]'s rule, then [recoverLostDecoder] on a real player whose video renderer
 * loses its decoder the way Media3's does (#199).
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DecoderRecoveryTest {

    private val rule = DecoderRecovery(limit = 3, periodMs = 60_000)
    private val renderer = LosingRenderer()
    private lateinit var player: ExoPlayer
    private var nowMs = 0L
    private var failures = 0

    @Before
    fun setUp() {
        player = TestExoPlayerBuilder(ApplicationProvider.getApplicationContext<Context>())
            .setRenderers(renderer)
            .build()
        player.addListener(
            object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    failures++
                }
            },
        )
        player.recoverLostDecoder(rule, clock = { nowMs })
    }

    @After
    fun tearDown() {
        player.release()
    }

    @Test
    fun aDecoderTakenAwayOrFailedIsWorthAnotherTry() {
        assertTrue(rule.failed(RECLAIMED, nowMs = 0))
        assertTrue(rule.failed(PlaybackException.ERROR_CODE_DECODING_FAILED, nowMs = 0))
    }

    @Test
    fun anyOtherFailureIsLeftToTheViewer() {
        for (code in listOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_TIMEOUT,
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_UNSPECIFIED,
        )) {
            assertFalse(rule.failed(code, nowMs = 0), "error $code")
        }
    }

    @Test
    fun aStreamThatKeepsFailingIsGivenUpAndALaterLossIsNot() {
        for (second in 0..2) assertTrue(rule.failed(RECLAIMED, nowMs = second * 1_000L))
        assertFalse(rule.failed(RECLAIMED, nowMs = 3_000))
        assertFalse(rule.failed(RECLAIMED, nowMs = 59_999))

        assertTrue(rule.failed(RECLAIMED, nowMs = 60_000), "the first of them is a minute old")
        assertFalse(rule.failed(RECLAIMED, nowMs = 60_001), "the other two aren't")
    }

    @Test
    fun playbackCarriesOnWhereTheDecoderWasLost() {
        play(fromMs = 2_280_000)

        renderer.lose(RECLAIMED)
        runMainLooperUntil { failures == 1 && player.playbackState == Player.STATE_READY }

        assertNull(player.playerError)
        assertTrue(player.isPlaying)
        assertTrue(player.currentPosition >= 2_280_000, "at ${player.currentPosition}")
    }

    @Test
    fun aPausedVideoGetsItsDecoderBackAndStaysPaused() {
        play(fromMs = 4_000)
        player.pause()

        renderer.lose(RECLAIMED)
        runMainLooperUntil { failures == 1 && player.playbackState == Player.STATE_READY }

        assertNull(player.playerError)
        assertFalse(player.playWhenReady)
    }

    @Test
    fun aStreamNoDecoderCanPlayFailsForGood() {
        play(fromMs = 4_000)

        renderer.lose(PlaybackException.ERROR_CODE_DECODING_FAILED, times = 100)
        runMainLooperUntil { failures == 4 }

        assertEquals(PlaybackException.ERROR_CODE_DECODING_FAILED, player.playerError?.errorCode)
        assertEquals(Player.STATE_IDLE, player.playbackState, "the error overlay's turn")
    }

    @Test
    fun aFailureOfAnotherKindIsLeftAlone() {
        play(fromMs = 4_000)

        renderer.lose(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED)
        runMainLooperUntil { failures == 1 }

        assertEquals(Player.STATE_IDLE, player.playbackState)
        assertEquals(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, player.playerError?.errorCode)
    }

    private fun play(fromMs: Long) {
        // An hour, because the test's clock runs ahead of the test and would reach the end.
        val recording = FakeTimeline(
            FakeTimeline.TimelineWindowDefinition.Builder()
                .setSeekable(true)
                .setDurationUs(3_600_000_000)
                .setWindowPositionInFirstPeriodUs(0)
                .build(),
        )
        player.setMediaSource(FakeMediaSource(recording, ExoPlayerTestRunner.VIDEO_FORMAT), fromMs)
        player.prepare()
        player.play()
        runMainLooperUntil { player.playbackState == Player.STATE_READY }
        assertTrue(player.isPlaying)
    }

    /** A video renderer that fails with the error, as fatal, that Media3 gives a lost decoder. */
    private class LosingRenderer : FakeRenderer(C.TRACK_TYPE_VIDEO) {
        @Volatile
        private var errorCode = 0
        private val left = AtomicInteger()

        fun lose(errorCode: Int, times: Int = 1) {
            this.errorCode = errorCode
            left.set(times)
        }

        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            if (left.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) {
                throw createRendererException(
                    IllegalStateException("decoder lost"),
                    ExoPlayerTestRunner.VIDEO_FORMAT,
                    errorCode,
                )
            }
            super.render(positionUs, elapsedRealtimeUs)
        }
    }

    private companion object {
        const val RECLAIMED = PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED
    }
}
