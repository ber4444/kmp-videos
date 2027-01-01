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
        var nowMs = 0L
        var reloads = 0
        var measurements = 0
        var serverRefuses = false
        var refusals = 0

        /** What a measurement of the link finds, a second after it is asked for. */
        var linkBps = 0.0
        private var answerAtMs: Long? = null

        /** The end of a live event, in seconds. Null for a recording. */
        var liveEdge: Double? = null
        var transferSeconds = 0.0

        /** The best tier AVPlayer may load. */
        var highestTier = Double.MAX_VALUE

        /**
         * Plays for [ms] at 4 Hz, downloading at [bps] (0 for a cut link). With a full buffer
         * that is what the tier takes, however fast the link: that is [link], if given.
         */
        fun play(
            ms: Long,
            tier: Double,
            bps: Double,
            stalled: Boolean = false,
            bufferAhead: Double = 10.0,
            link: Double? = null,
        ) {
            val end = nowMs + ms
            while (nowMs < end) {
                nowMs += 250
                bytes += bps / 8.0 / 4.0
                if (link != null) transferSeconds += bps / 4.0 / link
                val sample = PlayerSample(
                    nowMs = nowMs,
                    wantsToPlay = true,
                    isPlaying = !stalled,
                    isStalled = stalled,
                    videoFrameRate = if (stalled) 0f else 30f,
                    indicatedBitrate = tier,
                    bufferedAheadSeconds = bufferAhead,
                )
                if (answerAtMs?.let { nowMs >= it } == true) {
                    answerAtMs = null
                    restorer.linkMeasured(linkBps)
                }
                val step = restorer.update(sample, bytes, lowestVideoTier = 288_000.0, transferSeconds, liveEdge, highestTier)
                when (step) {
                    RestoreStep.RELOAD -> if (serverRefuses) {
                        refusals += 1
                        restorer.notReloaded(nowMs)
                    } else {
                        reloads += 1
                        bytes = 0.0
                        transferSeconds = 0.0
                    }
                    RestoreStep.MEASURE_LINK -> {
                        measurements += 1
                        answerAtMs = nowMs + 1_000
                    }
                    RestoreStep.NONE -> Unit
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
    fun aServerWithoutTimeForTheReloadIsAskedAgain() {
        val driver = Driver(DropoutQualityRestorer())
        driver.play(10_000, p720, bps = 3_000_000.0)
        driver.play(20_000, p720, bps = 0.0)
        driver.serverRefuses = true
        driver.play(20_000, p360, bps = 3_000_000.0)
        assertEquals(2, driver.refusals, "after 5 s, and 10 s later")
        assertEquals(0, driver.reloads)

        driver.serverRefuses = false
        driver.play(11_000, p360, bps = 3_000_000.0)
        assertEquals(1, driver.reloads)
    }

    /** A live event as it goes on: the edge moves every 2 s, and the buffer is always full. */
    private fun Driver.playLive(ms: Long, tier: Double, link: Double) = repeat((ms / 2_000).toInt()) {
        liveEdge = (liveEdge ?: 300.0) + 2.0
        play(2_000, tier, bps = tier, bufferAhead = 5.0, link = link)
    }

    @Test
    fun atTheLiveEdgeTheSpeedOfTheLinkCountsNotThatOfTheEvent() {
        val driver = Driver(DropoutQualityRestorer())
        driver.playLive(10_000, p720, link = 300_000_000.0)
        driver.play(11_000, p720, bps = 0.0)
        driver.playLive(12_000, p360, link = 300_000_000.0)
        assertEquals(1, driver.reloads)
    }

    @Test
    fun atTheLiveEdgeALinkTooSlowForTheLostTierIsLeftAlone() {
        val driver = Driver(DropoutQualityRestorer())
        driver.playLive(10_000, p720, link = 3_000_000.0)
        driver.play(11_000, p720, bps = 0.0)
        driver.playLive(58_000, p360, link = 1_200_000.0)
        assertEquals(0, driver.reloads)
    }

    @Test
    fun aTierTakenFromAVPlayerOnPurposeIsNotReloadedFor() {
        val driver = Driver(DropoutQualityRestorer())
        driver.playLive(10_000, p720, link = 2_000_000.0)
        driver.play(3_000, p720, bps = 0.0) // between two segments, which looks like a cut
        driver.highestTier = p360
        driver.playLive(20_000, p360, link = 2_000_000.0)
        driver.highestTier = Double.MAX_VALUE
        driver.playLive(20_000, p360, link = 2_000_000.0)
        assertEquals(0, driver.reloads)
    }

    @Test
    fun aDropoutBelowTheHighestTierAllowedIsStillMadeUpFor() {
        val driver = Driver(DropoutQualityRestorer())
        driver.highestTier = p360
        driver.playLive(10_000, p360, link = 2_000_000.0)
        driver.play(11_000, p360, bps = 0.0)
        driver.playLive(12_000, p160, link = 2_000_000.0)
        assertEquals(1, driver.reloads)
    }

    @Test
    fun anEventThatStandsStillIsNotReloadedBeforeItGoesOn() {
        val driver = Driver(DropoutQualityRestorer())
        driver.linkBps = 300_000_000.0
        driver.playLive(10_000, p720, link = 300_000_000.0)
        // Nothing new to load, and then AVPlayer steps down and plays the end of the event again.
        driver.play(5_000, p720, bps = 0.0)
        driver.play(8_000, audio, bps = audio, link = 300_000_000.0)
        assertEquals(0, driver.measurements)
        assertEquals(0, driver.reloads, "a fresh item would run dry at once")
        driver.playLive(12_000, audio, link = 300_000_000.0)
        assertEquals(1, driver.reloads)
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
        repeat(40) { now += 250; bytes += 90_000.0; assertEquals(RestoreStep.NONE, restorer.update(sample(true, p720), bytes)) }
        // Paused for 10 s, with downloads stopped.
        repeat(40) { now += 250; assertEquals(RestoreStep.NONE, restorer.update(sample(false, p720), bytes)) }
        // The first sample after Play brings no bytes yet, and a step down follows.
        var reloaded = restorer.update(sample(true, p720), bytes) == RestoreStep.RELOAD
        repeat(40) { now += 250; bytes += 90_000.0; reloaded = reloaded || restorer.update(sample(true, p360), bytes) == RestoreStep.RELOAD }
        assertFalse(reloaded, "a pause is not a dropout")
        assertTrue(bytes > 0)
    }

    /** Four cuts of 5 s, 12 s apart: one reload after the first, then down to sound only. */
    private fun Driver.repeatedCuts() {
        play(10_000, p720, bps = 8_000_000.0)
        play(5_000, p720, bps = 0.0)
        play(12_000, p360, bps = 8_000_000.0)
        assertEquals(1, reloads, "the first cut is the ordinary case")
        play(1_000, p720, bps = 8_000_000.0)
        play(5_000, p720, bps = 0.0)
        play(12_000, p360, bps = 600_000.0)
        play(5_000, p360, bps = 0.0)
        play(12_000, p160, bps = 600_000.0)
        play(5_000, p160, bps = 0.0)
    }

    @Test
    fun soundOnlyAfterRepeatedCutsReloadsOnceTheLinkIsMeasuredFast() {
        val driver = Driver(DropoutQualityRestorer())
        driver.linkBps = 5_000_000.0
        driver.repeatedCuts()
        // Fetched one small segment at a time, sound reads as a slow link on a fast one.
        driver.play(60_000, audio, bps = 650_000.0, bufferAhead = 120.0)
        assertEquals(2, driver.reloads)
        assertEquals(1, driver.measurements)
    }

    @Test
    fun soundOnlyOnALinkTooSlowForVideoNeverReloads() {
        val driver = Driver(DropoutQualityRestorer())
        driver.linkBps = 300_000.0
        driver.repeatedCuts()
        driver.play(300_000, audio, bps = 100_000.0)
        assertEquals(1, driver.reloads, "only the one after the first cut")
        assertTrue(driver.measurements in 5..15, "measured ${driver.measurements} times in 5 minutes")
        // However long that took, the picture comes back once the link does.
        driver.linkBps = 5_000_000.0
        driver.play(25_000, audio, bps = 650_000.0)
        assertEquals(2, driver.reloads)
    }

    @Test
    fun soundOnlyWithNoDropoutIsLeftToAVPlayer() {
        val driver = Driver(DropoutQualityRestorer())
        driver.linkBps = 5_000_000.0
        driver.play(10_000, p720, bps = 3_000_000.0)
        driver.play(60_000, audio, bps = 100_000.0)
        assertEquals(0, driver.reloads)
        assertEquals(0, driver.measurements)
    }
}
