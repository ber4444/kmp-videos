package com.livingpresence.inner.circle.squared

import com.livingpresence.mediakit.ProbedRendition
import com.livingpresence.mediakit.RenditionTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SlowLinkMonitorTest {
    private fun rendition(tier: RenditionTier, bandwidth: Int) = ProbedRendition(
        tier = tier,
        bandwidthBitsPerSecond = bandwidth,
        width = 0,
        height = 0,
        codecs = "mp4a.40.2",
        chunklistUri = "https://media.example/live/event16${tier.urlSuffix}/chunklist.m3u8",
    )

    private val ladder = listOf(
        rendition(RenditionTier.P720, 1_059_712),
        rendition(RenditionTier.P160, 288_000),
        rendition(RenditionTier.AUDIO, 51_000),
    )

    private fun playing(nowMs: Long, bitrate: Double = 1_059_712.0) = PlayerSample(
        nowMs = nowMs,
        wantsToPlay = true,
        isPlaying = true,
        isStalled = false,
        videoFrameRate = 30f,
        indicatedBitrate = bitrate,
        bufferedAheadSeconds = 20.0,
    )

    private fun stalled(nowMs: Long, bufferedAhead: Double = 0.0) = PlayerSample(
        nowMs = nowMs,
        wantsToPlay = true,
        isPlaying = false,
        isStalled = true,
        videoFrameRate = 0f,
        indicatedBitrate = 1_059_712.0,
        bufferedAheadSeconds = bufferedAhead,
    )

    @Test
    fun aStallAfterPlaybackStartedSaysTheConnectionIsSlowOnceItLasts() {
        val monitor = SlowLinkMonitor()
        monitor.update(playing(0), ladder)

        monitor.update(stalled(1_000), ladder)
        assertEquals(SlowLinkNotice.NONE, monitor.notice, "a short stall, such as after a seek, shows nothing")

        monitor.update(stalled(3_000), ladder)
        assertEquals(SlowLinkNotice.WAITING, monitor.notice)

        monitor.update(playing(4_000), ladder)
        assertEquals(SlowLinkNotice.NONE, monitor.notice)
    }

    @Test
    fun theFirstLoadIsNotAStall() {
        val monitor = SlowLinkMonitor()

        monitor.update(stalled(0, bufferedAhead = 10.0), ladder)
        assertFalse(monitor.update(stalled(5_000, bufferedAhead = 10.0), ladder))
        assertEquals(SlowLinkNotice.NONE, monitor.notice)
    }

    @Test
    fun aPausedPlayerIsNotStalled() {
        val monitor = SlowLinkMonitor()
        monitor.update(playing(0), ladder)

        val paused = stalled(0).copy(wantsToPlay = false, isStalled = false)
        monitor.update(paused.copy(nowMs = 1_000), ladder)
        monitor.update(paused.copy(nowMs = 9_000), ladder)
        assertEquals(SlowLinkNotice.NONE, monitor.notice)
    }

    @Test
    fun theAudioOnlyTierWithNoFramesSaysSoundOnly() {
        val monitor = SlowLinkMonitor()
        monitor.update(playing(0), ladder)

        monitor.update(playing(1_000, bitrate = 51_000.0).copy(videoFrameRate = 0f), ladder)
        assertEquals(SlowLinkNotice.SOUND_ONLY, monitor.notice)

        // The bitrate is back on a video tier before the picture moves again.
        monitor.update(playing(2_000).copy(videoFrameRate = 0f), ladder)
        assertEquals(SlowLinkNotice.SOUND_ONLY, monitor.notice)

        monitor.update(playing(3_000), ladder)
        assertEquals(SlowLinkNotice.NONE, monitor.notice)
    }

    @Test
    fun aLongStallOutranksSoundOnlyBecauseNothingPlays() {
        val monitor = SlowLinkMonitor()
        monitor.update(playing(0, bitrate = 51_000.0).copy(videoFrameRate = 0f), ladder)
        assertEquals(SlowLinkNotice.SOUND_ONLY, monitor.notice)

        monitor.update(stalled(1_000), ladder)
        monitor.update(stalled(3_500), ladder)
        assertEquals(SlowLinkNotice.WAITING, monitor.notice)
    }

    @Test
    fun aStallWithEnoughBufferAheadResumesFromIt() {
        val monitor = SlowLinkMonitor()
        monitor.update(playing(0), ladder)

        assertFalse(monitor.update(stalled(1_000, bufferedAhead = 6.0), ladder), "too soon")
        assertTrue(monitor.update(stalled(2_500, bufferedAhead = 6.0), ladder))
        assertFalse(monitor.update(stalled(3_000, bufferedAhead = 6.0), ladder), "not back to back")
        assertTrue(monitor.update(stalled(7_500, bufferedAhead = 6.0), ladder))
    }

    @Test
    fun aStallWithLittleBufferAheadKeepsWaiting() {
        val monitor = SlowLinkMonitor()
        monitor.update(playing(0), ladder)

        monitor.update(stalled(1_000, bufferedAhead = 1.0), ladder)
        assertFalse(monitor.update(stalled(6_000, bufferedAhead = 2.9), ladder))
    }

    /** Waiting on the audio-only tier, whose media AVPlayer doesn't count as loaded. */
    private fun waitingForSound(nowMs: Long, bytesLoaded: Double) =
        stalled(nowMs).copy(indicatedBitrate = 51_000.0, bytesLoaded = bytesLoaded)

    @Test
    fun soundThatHasComeInSinceTheStallIsPlayed() {
        val monitor = SlowLinkMonitor()
        monitor.update(playing(0), ladder)
        assertFalse(monitor.update(waitingForSound(1_000, bytesLoaded = 900_000.0), ladder))
        assertFalse(monitor.update(waitingForSound(3_000, bytesLoaded = 912_000.0), ladder), "one segment")
        assertTrue(monitor.update(waitingForSound(5_000, bytesLoaded = 924_000.0), ladder))
        assertFalse(monitor.update(waitingForSound(6_000, bytesLoaded = 936_000.0), ladder), "asked a second ago")
    }

    @Test
    fun aVideoTierIsJudgedByItsBufferAlone() {
        val monitor = SlowLinkMonitor()
        monitor.update(playing(0), ladder)
        monitor.update(stalled(1_000).copy(bytesLoaded = 900_000.0), ladder)
        assertFalse(monitor.update(stalled(5_000).copy(bytesLoaded = 1_900_000.0), ladder))
    }

    @Test
    fun aNewStallStartsItsOwnClock() {
        val monitor = SlowLinkMonitor()
        monitor.update(playing(0), ladder)
        monitor.update(stalled(1_000), ladder)
        monitor.update(stalled(4_000), ladder)
        assertEquals(SlowLinkNotice.WAITING, monitor.notice)

        monitor.update(playing(5_000), ladder)
        monitor.update(stalled(6_000), ladder)
        assertEquals(SlowLinkNotice.NONE, monitor.notice)
    }
}
