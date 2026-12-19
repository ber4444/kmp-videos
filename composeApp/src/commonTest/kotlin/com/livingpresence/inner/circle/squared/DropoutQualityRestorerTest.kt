package com.livingpresence.inner.circle.squared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DropoutQualityRestorerTest {
    private val p720 = 1_059_712.0
    private val p360 = 600_000.0
    private val p160 = 288_000.0
    private val audio = 51_000.0

    /** The player at [nowMs] on [tier], and the restorer's answer. */
    private class Driver(private val restorer: DropoutQualityRestorer) {
        var bytes = 0.0
        var transferSeconds = 0.0
        var nowMs = 0L
        var reloads = 0

        /**
         * Plays for [ms] at 4 Hz, downloading [bps] by the clock (0 for a cut link) over
         * a link that transfers at [linkBps] while a request runs.
         */
        fun play(
            ms: Long,
            tier: Double,
            bps: Double,
            stalled: Boolean = false,
            bufferAhead: Double = 10.0,
            linkBps: Double = bps,
        ) {
            val end = nowMs + ms
            while (nowMs < end) {
                nowMs += 250
                val loaded = bps / 8.0 / 4.0
                bytes += loaded
                if (linkBps > 0) transferSeconds += loaded * 8.0 / linkBps
                val sample = PlayerSample(
                    nowMs = nowMs,
                    wantsToPlay = true,
                    isPlaying = !stalled,
                    isStalled = stalled,
                    videoFrameRate = if (stalled) 0f else 30f,
                    indicatedBitrate = tier,
                    bufferedAheadSeconds = bufferAhead,
                )
                if (restorer.update(sample, bytes, transferSeconds)) {
                    reloads += 1
                    bytes = 0.0
                    transferSeconds = 0.0
                }
            }
        }
    }

    @Test
    fun aDropoutThatCostATierReloadsOnceTheLinkIsFastAgain() {
        val driver = Driver(DropoutQualityRestorer())
        driver.play(10_000, p720, bps = 3_000_000.0)
        driver.play(20_000, p720, bps = 0.0) // the cut; the buffer carries playback
        driver.play(1_000, p360, bps = 3_000_000.0) // AVPlayer steps down as it comes back
        assertEquals(0, driver.reloads, "not until the link has proved itself")
        driver.play(6_000, p360, bps = 3_000_000.0)
        assertEquals(1, driver.reloads)
        driver.play(30_000, p360, bps = 3_000_000.0)
        assertEquals(1, driver.reloads, "one reload per dropout")
    }

    @Test
    fun aStepDownWithNoDropoutIsLeftToAVPlayer() {
        val driver = Driver(DropoutQualityRestorer())
        driver.play(10_000, p720, bps = 3_000_000.0)
        driver.play(60_000, p360, bps = 3_000_000.0)
        assertEquals(0, driver.reloads)
    }

    @Test
    fun aLinkTooSlowForTheLostTierIsLeftAlone() {
        val driver = Driver(DropoutQualityRestorer())
        driver.play(10_000, p720, bps = 3_000_000.0)
        driver.play(20_000, p720, bps = 0.0)
        driver.play(60_000, p360, bps = 1_000_000.0) // below 1.5 x 720p's rate
        assertEquals(0, driver.reloads)
    }

    @Test
    fun avPlayerClimbingBackByItselfCancelsTheReload() {
        val driver = Driver(DropoutQualityRestorer())
        driver.play(10_000, p720, bps = 3_000_000.0)
        driver.play(20_000, p720, bps = 0.0)
        driver.play(2_000, p360, bps = 3_000_000.0)
        driver.play(30_000, p720, bps = 3_000_000.0)
        assertEquals(0, driver.reloads)
    }

    @Test
    fun repeatedCutsAimForTheTierBeforeTheFirst() {
        val driver = Driver(DropoutQualityRestorer())
        driver.play(10_000, p720, bps = 3_000_000.0)
        driver.play(5_000, p720, bps = 0.0)
        driver.play(1_000, p360, bps = 3_000_000.0, stalled = true)
        driver.play(5_000, p360, bps = 0.0)
        driver.play(1_000, p160, bps = 3_000_000.0, stalled = true)
        assertEquals(0, driver.reloads)
        // 1.5 x 720p's rate is about 1.6 Mbps: 1.2 Mbps would do for 360p, but not for 720p.
        driver.play(20_000, p160, bps = 1_200_000.0)
        assertEquals(0, driver.reloads, "the target is 720p, not 360p")
        driver.play(10_000, p160, bps = 3_000_000.0)
        assertEquals(1, driver.reloads)
    }

    @Test
    fun theAudioTierQualifiesByTransferRateNotByTheClock() {
        val driver = Driver(DropoutQualityRestorer())
        driver.play(10_000, p720, bps = 8_000_000.0)
        driver.play(5_000, p720, bps = 0.0)
        driver.play(1_000, p360, bps = 8_000_000.0)
        driver.play(5_000, p360, bps = 0.0)
        driver.play(1_000, p160, bps = 8_000_000.0)
        driver.play(5_000, p160, bps = 0.0)
        // Small audio segments one at a time: 0.65 Mbps by the clock on an 8 Mbps link.
        driver.play(20_000, audio, bps = 650_000.0, linkBps = 8_000_000.0)
        assertEquals(1, driver.reloads)
    }

    @Test
    fun aLongBufferAheadIsNotThrownAway() {
        val driver = Driver(DropoutQualityRestorer())
        driver.play(10_000, p720, bps = 3_000_000.0)
        driver.play(20_000, p720, bps = 0.0)
        driver.play(20_000, p360, bps = 3_000_000.0, bufferAhead = 90.0)
        assertEquals(0, driver.reloads)
    }

    @Test
    fun itGivesUpAfterAMinute() {
        val driver = Driver(DropoutQualityRestorer())
        driver.play(10_000, p720, bps = 3_000_000.0)
        driver.play(20_000, p720, bps = 0.0)
        driver.play(1_000, p360, bps = 3_000_000.0)
        driver.play(70_000, p360, bps = 3_000_000.0, stalled = true) // never healthy
        driver.play(10_000, p360, bps = 3_000_000.0)
        assertEquals(0, driver.reloads)
    }

    @Test
    fun aPausedPlayerIsNotADropout() {
        val restorer = DropoutQualityRestorer()
        var now = 0L
        fun sample(wantsToPlay: Boolean, tier: Double) = PlayerSample(
            nowMs = now, wantsToPlay = wantsToPlay, isPlaying = wantsToPlay, isStalled = false,
            videoFrameRate = 30f, indicatedBitrate = tier, bufferedAheadSeconds = 10.0,
        )
        var bytes = 0.0
        var seconds = 0.0
        repeat(40) { now += 250; bytes += 90_000.0; seconds += 0.1; assertFalse(restorer.update(sample(true, p720), bytes, seconds)) }
        repeat(40) { now += 250; assertFalse(restorer.update(sample(false, p720), bytes, seconds)) }
        var reloaded = false
        repeat(40) {
            now += 250; bytes += 90_000.0; seconds += 0.1
            reloaded = reloaded || restorer.update(sample(true, p360), bytes, seconds)
        }
        assertFalse(reloaded)
        assertTrue(bytes > 0)
    }
}
