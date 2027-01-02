package com.livingpresence.inner.circle.squared

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper.advance
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [LostLinkPolicy]: which failed loads are tried until the connection is back, and which end
 * playback as they do by default. The player here is a real one, so the policy sees its
 * events in the order it really sends them.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LostLinkPolicyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val policy = LostLinkPolicy()
    private lateinit var listener: Player.Listener
    private lateinit var player: Player

    @Before
    fun setUp() {
        LostLink.over()
        player = TestExoPlayerBuilder(context).setMediaSourceFactory(FakeMediaSourceFactory()).build()
        policy.follow(
            object : ForwardingPlayer(player) {
                override fun addListener(listener: Player.Listener) {
                    this@LostLinkPolicyTest.listener = listener
                    super.addListener(listener)
                }
            },
        )
    }

    @After
    fun tearDown() {
        player.release()
        LostLink.over()
    }

    @Test
    fun aLostConnectionIsWaitedForHoweverLongItTakes() {
        playThenWait()

        assertEquals(0, retryDelay(offline(), errorCount = 1))
        assertEquals(1_000, retryDelay(offline(), errorCount = 2))
        for (errorCount in listOf(3, 4, 5, 300)) {
            assertEquals(2_000, retryDelay(offline(), errorCount), "try $errorCount")
        }
        assertEquals(2_000, retryDelay(timedOut(), errorCount = 300), "a connection that just goes quiet")
    }

    @Test
    fun noLoadFailsThePlayerByItselfSinceTheLimitIsSetBeforeTheErrorIsKnown() {
        for (type in listOf(C.DATA_TYPE_MEDIA, C.DATA_TYPE_MANIFEST, C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE)) {
            assertEquals(Int.MAX_VALUE, policy.getMinimumLoadableRetryCount(type))
        }
    }

    @Test
    fun anEventOpenedWithoutAConnectionStillFailsAfterTheUsualTries() {
        open("event:7")

        assertEquals(2_000, retryDelay(offline(), errorCount = 3))
        assertEquals(C.TIME_UNSET, retryDelay(offline(), errorCount = 4))
        assertFalse(LostLink.isLost.value, "the error overlay speaks for an event that never opened")
    }

    @Test
    fun aRefusalFromTheServerStillEndsPlaybackOnceNothingIsLeftToPlay() {
        playThenWait()

        assertEquals(2_000, retryDelay(refused(), errorCount = 3))
        assertEquals(C.TIME_UNSET, retryDelay(refused(), errorCount = 4))
        assertFalse(LostLink.isLost.value, "the server answered, so there is a connection")
    }

    @Test
    fun aRefusalIsTriedAgainWhileThereIsStillSomethingToPlay() {
        play("event:7")

        assertEquals(5_000, retryDelay(refused(), errorCount = 12))
    }

    @Test
    fun aRefusalThatLastsIsKnownBeforeThePlayerFails() {
        play("event:7")

        retryDelay(refused(), errorCount = 3)
        assertFalse(LostLink.isRefused, "it may still be a hiccup")
        retryDelay(refused(), errorCount = 4)
        assertTrue(LostLink.isRefused)

        policy.onLoadTaskConcluded(1)
        assertFalse(LostLink.isRefused, "the stream was loaded again")
    }

    @Test
    fun aRefusalAfterALongOutageGetsAsManyTriesAsWithoutOne() {
        playThenWait()
        for (errorCount in 1..20) retryDelay(offline(), errorCount)

        for (errorCount in 21..23) {
            assertEquals(5_000.coerceAtMost((errorCount - 1) * 1_000), retryDelay(refused(), errorCount).toInt())
        }
        assertEquals(C.TIME_UNSET, retryDelay(refused(), errorCount = 24))
    }

    @Test
    fun anOutageIsForgottenWithItsLoad() {
        playThenWait()
        for (errorCount in 1..20) retryDelay(offline(), errorCount)

        policy.onLoadTaskConcluded(1)

        assertEquals(C.TIME_UNSET, retryDelay(refused(), errorCount = 4))
    }

    @Test
    fun aPlaylistThatDoesNotParseIsNeverTriedAgain() {
        playThenWait()

        val broken = ParserException.createForMalformedManifest("not a playlist", null)
        assertEquals(C.TIME_UNSET, retryDelay(broken, errorCount = 1))
    }

    @Test
    fun theSwapToTheAudioRenditionIsStillTheSameEvent() {
        play("event:7")

        open("event:7", uri = "https://streams.example/event7_aac/chunklist.m3u8")

        assertEquals(2_000, retryDelay(offline(), errorCount = 300))
    }

    @Test
    fun anotherEventStartsOver() {
        play("event:7")

        open("event:9")

        assertEquals(C.TIME_UNSET, retryDelay(offline(), errorCount = 4))
    }

    @Test
    fun aVideoOutsideTheFeedIsNeverTakenForTheOneBeforeIt() {
        play(mediaId = "")

        open(mediaId = "", uri = "https://streams.example/other.m3u8")

        assertEquals(C.TIME_UNSET, retryDelay(offline(), errorCount = 4))
    }

    @Test
    fun retryAfterAnErrorOpensTheEventFromScratch() {
        playThenWait()

        listener.onPlayerError(PlaybackException("refused", null, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))

        assertEquals(C.TIME_UNSET, retryDelay(offline(), errorCount = 4))
    }

    @Test
    fun theLinkIsLostFromAFailedLoadUntilOneGetsThrough() {
        playThenWait()
        assertFalse(LostLink.isLost.value)

        retryDelay(offline(), errorCount = 1)
        assertTrue(LostLink.isLost.value)

        policy.onLoadTaskConcluded(1)
        assertFalse(LostLink.isLost.value)
    }

    @Test
    fun onlyAMissingConnectionCountsAsOne() {
        assertTrue(offline().isLostLink)
        assertTrue(timedOut().isLostLink)
        assertTrue(IOException("wrapped by the cache", offline()).isLostLink)
        assertFalse(refused().isLostLink)
        assertFalse(IOException("the disk is full").isLostLink)
    }

    @Test
    fun aTierAnOverloadedServerRefusedIsSoonTriedAgain() {
        assertEquals(500L, exclusionMs(answer(503)))
        assertEquals(500L, exclusionMs(answer(500)))
    }

    @Test
    fun aTierThatIsGoneIsLeftAloneForAsLongAsMedia3Says() {
        assertEquals(DefaultLoadErrorHandlingPolicy.DEFAULT_TRACK_EXCLUSION_MS, exclusionMs(answer(404)))
    }

    @Test
    fun theLastTierLeftIsNeverBarred() {
        assertNull(exclusionMs(answer(503), excludedTiers = 2))
    }

    /** How long the policy bars one of three tiers after [error], or null if it doesn't. */
    private fun exclusionMs(error: IOException, excludedTiers: Int = 0): Long? = policy.getFallbackSelectionFor(
        LoadErrorHandlingPolicy.FallbackOptions(
            /* numberOfLocations = */ 1,
            /* numberOfExcludedLocations = */ 0,
            /* numberOfTracks = */ 3,
            /* numberOfExcludedTracks = */ excludedTiers,
        ),
        loadError(error, errorCount = 1),
    )?.exclusionDurationMs

    /** Opens the event, plays it, and has it wait for media, as it does once its buffer is empty. */
    private fun playThenWait() {
        play("event:7")
        player.seekTo(5_000)
        assertEquals(Player.STATE_BUFFERING, player.playbackState)
    }

    private fun play(mediaId: String) {
        open(mediaId)
        advance(player).untilState(Player.STATE_READY)
        assertTrue(player.isPlaying)
    }

    private fun open(mediaId: String, uri: String = "https://streams.example/event7/playlist.m3u8") {
        player.setMediaItem(MediaItem.Builder().setMediaId(mediaId).setUri(uri).build())
        player.prepare()
        player.play()
    }

    private fun retryDelay(error: IOException, errorCount: Int): Long =
        policy.getRetryDelayMsFor(loadError(error, errorCount))

    private fun loadError(error: IOException, errorCount: Int) = LoadErrorHandlingPolicy.LoadErrorInfo(
        LoadEventInfo.Builder(/* loadTaskId = */ 1, SPEC, /* elapsedRealtimeMs = */ 0).build(),
        MediaLoadData(C.DATA_TYPE_MEDIA),
        error,
        errorCount,
    )

    private fun offline(): IOException = httpError(UnknownHostException("no network"))

    private fun timedOut(): IOException = httpError(SocketTimeoutException("timeout"))

    private fun httpError(cause: IOException): IOException =
        HttpDataSource.HttpDataSourceException.createForIOException(
            cause,
            SPEC,
            HttpDataSource.HttpDataSourceException.TYPE_OPEN,
        )

    private fun refused(): IOException = answer(404)

    private fun answer(status: Int): IOException =
        HttpDataSource.InvalidResponseCodeException(status, null, null, emptyMap(), SPEC, ByteArray(0))

    private companion object {
        val SPEC = DataSpec(Uri.parse("https://streams.example/event7/media_1.ts"))
    }
}
