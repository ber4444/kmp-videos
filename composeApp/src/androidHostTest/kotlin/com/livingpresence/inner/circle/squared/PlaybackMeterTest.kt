package com.livingpresence.inner.circle.squared

import android.app.Application
import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper.advance
import androidx.test.core.app.ApplicationProvider
import com.livingpresence.mediakit.MediaKitConfig
import com.livingpresence.mediakit.RenditionTier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The meter behind `-PplaybackMeter=true`: its arithmetic, its labels, and that it is off without it. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackMeterTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val config = MediaKitConfig("https://streams.example")

    @Test
    fun bytesOverTheElapsedTimeGiveKilobitsPerSecond() {
        assertEquals(51, receivedKbps(fromBytes = 1_000_000, toBytes = 1_063_750, elapsedMs = 10_000))
        assertEquals(0, receivedKbps(fromBytes = 1_000_000, toBytes = 1_000_000, elapsedMs = 10_000))
    }

    @Test
    fun aSampleTheLoopReachedLateIsDividedByTheTimeThatReallyPassed() {
        assertEquals(1_600, receivedKbps(fromBytes = 0, toBytes = 2_400_000, elapsedMs = 12_000))
    }

    @Test
    fun aCountThatMeansNothingGivesNoRate() {
        assertNull(receivedKbps(fromBytes = -1, toBytes = 5_000, elapsedMs = 10_000), "unsupported before")
        assertNull(receivedKbps(fromBytes = 5_000, toBytes = -1, elapsedMs = 10_000), "unsupported after")
        assertNull(receivedKbps(fromBytes = 5_000, toBytes = 4_000, elapsedMs = 10_000), "a counter reset")
        assertNull(receivedKbps(fromBytes = 0, toBytes = 5_000, elapsedMs = 0), "no time passed")
    }

    @Test
    fun theLadderIsToldFromTheAudioRenditionHiddenBehindIt() {
        val event = CarMediaIds.forEvent(7)
        assertEquals("ladder", loadedLabel("data:application/x-mpegURL;base64,I0VYVE0zVQ==", event, inCar = false))

        val audio = config.renditionUrl(7, RenditionTier.AUDIO)
        assertEquals("audio", loadedLabel(audio, event, inCar = false))
        assertEquals("audio", loadedLabel(audio.replace("playlist", "chunklist_w1"), event, inCar = false))
        assertEquals("car", loadedLabel(audio, event, inCar = true))
    }

    @Test
    fun aDownloadsRowIsADownloadWhateverRenditionItStored() {
        val download = CarMediaIds.forDownload(7)
        assertEquals("download", loadedLabel(config.renditionUrl(7, RenditionTier.P360), download, inCar = true))
        assertEquals("download", loadedLabel(config.renditionUrl(7, RenditionTier.AUDIO), download, inCar = true))
    }

    @Test
    fun anythingElseIsPlainOrNothing() {
        assertEquals("plain", loadedLabel(config.eventUrl(7), CarMediaIds.forEvent(7), inCar = false))
        assertEquals("plain", loadedLabel(config.renditionUrl(7, RenditionTier.P360), null, inCar = false))
        // A query isn't the rendition.
        assertEquals("plain", loadedLabel("https://streams.example/a/playlist.m3u8?from=/x_aac", null, inCar = false))
        assertEquals("none", loadedLabel(null, null, inCar = false))
    }

    @Test
    fun aWaitAfterPlayingIsAStallAndItsLengthIsTimed() {
        val watch = StallWatch()
        watch.playing()

        assertTrue(watch.buffering(nowMs = 10_000))
        assertFalse(watch.buffering(nowMs = 10_500), "the same stall started twice")
        assertEquals(8_100L, watch.ended(nowMs = 18_100, restart = false))
        assertNull(watch.ended(nowMs = 19_000, restart = false), "a stall ended twice")

        assertTrue(watch.buffering(nowMs = 30_000), "a second stall on the same item")
        assertEquals(1_700L, watch.ended(nowMs = 31_700, restart = false))
    }

    @Test
    fun theWaitAsAnItemOpensIsNoStall() {
        val watch = StallWatch()
        assertFalse(watch.buffering(nowMs = 0))
        assertNull(watch.ended(nowMs = 2_000, restart = false))
    }

    @Test
    fun theWaitAfterASeekOrAnotherItemIsNoStallUntilItPlaysAgain() {
        val watch = StallWatch()
        watch.playing()

        assertTrue(watch.buffering(nowMs = 10_000))
        // A seek mid-stall ends the freeze where the seek was.
        assertEquals(500L, watch.ended(nowMs = 10_500, restart = true))
        assertFalse(watch.buffering(nowMs = 10_600), "the seek's own wait counted as a stall")

        watch.playing()
        assertTrue(watch.buffering(nowMs = 20_000))
    }

    @Test
    fun aPauseEndsAStallButNotTheFactThatItPlayed() {
        val watch = StallWatch()
        watch.playing()

        assertTrue(watch.buffering(nowMs = 10_000))
        assertEquals(2_000L, watch.ended(nowMs = 12_000, restart = false))
        assertTrue(watch.buffering(nowMs = 15_000), "play pressed again while it still waits")
    }

    /** One test for both, in this order: [PlaybackMeter] is process-wide and has no way back to off. */
    @Test
    fun itLogsOnlyOnceTheHostTurnsItOnAndNeverAnAddress() {
        assertTrue(meterLinesWhilePlaying().isEmpty(), "the meter logged in a build without the property")

        PlaybackMeter.enable(context as Application)
        val lines = meterLinesWhilePlaying()

        assertTrue(lines.any { it.startsWith("rate kbps=") && " loaded=plain " in it }, "no rate line in $lines")
        assertTrue(lines.any { it.startsWith("car connected=false") }, "no connection line in $lines")
        assertTrue(lines.any { it.startsWith("play ready=true reason=user") }, "no play line in $lines")
        assertFalse(lines.any { "streams.example" in it || "://" in it }, "an address in $lines")
        assertFalse(lines.any { it.startsWith("stall ") }, "the wait as the item opened logged as a stall: $lines")
    }

    private fun meterLinesWhilePlaying(): List<String> {
        ShadowLog.clear()
        val player = TestExoPlayerBuilder(context).setMediaSourceFactory(FakeMediaSourceFactory()).build()
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        try {
            PlaybackMeter.attach(player, scope, inCar = MutableStateFlow(false))
            player.setMediaItem(MediaItem.fromUri(config.eventUrl(7)))
            player.prepare()
            player.play()
            advance(player).untilState(androidx.media3.common.Player.STATE_READY)
            shadowOf(context.mainLooper).idleFor(Duration.ofSeconds(11))
            return ShadowLog.getLogsForTag(PlaybackMeter.TAG).orEmpty().map { it.msg }
        } finally {
            scope.cancel()
            player.release()
        }
    }
}
