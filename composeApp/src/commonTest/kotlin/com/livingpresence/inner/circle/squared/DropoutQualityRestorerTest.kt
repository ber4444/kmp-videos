package com.livingpresence.inner.circle.squared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DropoutQualityRestorerTest {
    private val p720 = 1_059_712.0
    private val p360 = 600_000.0
    private val p160 = 288_000.0

    /** The player at [nowMs] on [tier], and the restorer's answer. */
    private class Driver(private val restorer: DropoutQualityRestorer) {
        var bytes = 0.0
        var nowMs = 0L
        var reloads = 0

        /** Plays for [ms] at 4 Hz, downloading at [bps] (0 for a cut link). */
        fun play(ms: Long, tier: Double, bps: Double, stalled: Boolean = false, bufferAhead: Double = 10.0) {
            val end = nowMs + ms
            while (nowMs < end) {
                nowMs += 250
                bytes += bps / 8.0 / 4.0
                val sample = PlayerSample(
                    nowMs = nowMs,
                    wantsToPlay = true,
                    isPlaying = !stalled,
                    isStalled = stalled,
                    videoFrameRate = if (stalled) 0f else 30f,
                    indicatedBitrate = tier,
                    bufferedAheadSeconds = bufferAhead,
                )
                if (restorer.update(sample, bytes)) {
                    reloads += 1
                    bytes = 0.0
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
        repeat(40) { now += 250; bytes += 90_000.0; assertFalse(restorer.update(sample(true, p720), bytes)) }
        // Paused for 10 s, with downloads stopped.
        repeat(40) { now += 250; assertFalse(restorer.update(sample(false, p720), bytes)) }
        // The first sample after Play brings no bytes yet, and a step down follows.
        var reloaded = restorer.update(sample(true, p720), bytes)
        repeat(40) { now += 250; bytes += 90_000.0; reloaded = reloaded || restorer.update(sample(true, p360), bytes) }
        assertFalse(reloaded, "a pause is not a dropout")
        assertTrue(bytes > 0)
    }
}
