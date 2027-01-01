package com.livingpresence.inner.circle.squared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When the player drops to sound only on a slow link, and when the picture comes back. */
class SoundOnlyFallbackTest {

    private val fallback = SoundOnlyFallback(lowestVideoTier = 262_000)
    private var nowMs = 0L

    /** The times the link was measured. */
    private val measuredAtMs = mutableListOf<Long>()

    /**
     * Looks at the player every half second for [seconds]. As in the app, the sound loads as
     * soon as it is asked for, unless [soundComes] is false. A measurement gives [measured].
     */
    private fun watch(
        seconds: Int,
        estimate: Long,
        aheadMs: Long = 20_000,
        isPlaying: Boolean = true,
        wantsToPlay: Boolean = true,
        soundComes: Boolean = true,
        measured: Double = 0.0,
    ) {
        repeat(seconds * 2) {
            nowMs += 500
            val sample = LinkSample(nowMs, fallback.tooSlow && soundComes, wantsToPlay, isPlaying, aheadMs, estimate)
            if (fallback.look(sample)) {
                measuredAtMs += nowMs
                fallback.linkMeasured(nowMs, measured)
            }
        }
    }

    private fun dropToSound() {
        watch(seconds = 2, estimate = SLOW, aheadMs = 2_000)
        assertTrue(fallback.tooSlow)
    }

    @Test
    fun aSlowLinkThatHasRunTheBufferDownLeavesOnlySound() {
        watch(seconds = 20, estimate = SLOW, aheadMs = 10_000)
        assertFalse(fallback.tooSlow, "there is still a lot to play")

        watch(seconds = 2, estimate = SLOW, aheadMs = 2_500)
        assertTrue(fallback.tooSlow)
    }

    @Test
    fun anEmptyBufferOnALinkThatCarries160pIsLeftToFill() {
        watch(seconds = 30, estimate = 400_000, aheadMs = 500)
        assertFalse(fallback.tooSlow)
    }

    @Test
    fun theFirstLoadAndAPauseSayNothing() {
        watch(seconds = 20, estimate = SLOW, aheadMs = 0, isPlaying = false)
        assertFalse(fallback.tooSlow, "nothing has played yet")

        watch(seconds = 1, estimate = SLOW)
        watch(seconds = 20, estimate = SLOW, aheadMs = 0, isPlaying = false, wantsToPlay = false)
        assertFalse(fallback.tooSlow, "paused")
    }

    @Test
    fun thePictureComesBackOnceAVideoSegmentArrivesFastEnough() {
        dropToSound()
        watch(seconds = 19, estimate = FAST, measured = 3_000_000.0)
        assertTrue(fallback.tooSlow, "not before 20 s of sound")

        watch(seconds = 3, estimate = FAST, measured = 3_000_000.0)
        assertFalse(fallback.tooSlow)
        assertEquals(1, measuredAtMs.size)
    }

    @Test
    fun aLinkThatOnlyJustCarries160pStaysOnSound() {
        dropToSound()
        watch(seconds = 120, estimate = FAST, measured = 400_000.0)
        assertTrue(fallback.tooSlow)
    }

    @Test
    fun aLinkThatStillLooksSlowIsMeasuredOnlyOnceAMinute() {
        dropToSound()
        watch(seconds = 185, estimate = SLOW)
        assertEquals(3, measuredAtMs.size, "$measuredAtMs")
        val gaps = measuredAtMs.zipWithNext { a, b -> b - a }
        assertTrue(gaps.all { it >= 60_000 }, "$gaps")
    }

    @Test
    fun aLinkThatLooksFastIsMeasuredEveryTwentySeconds() {
        dropToSound()
        watch(seconds = 81, estimate = FAST)
        assertEquals(listOf(20_000L, 20_000L, 20_000L), measuredAtMs.zipWithNext { a, b -> b - a })
    }

    @Test
    fun nothingIsMeasuredWhilePaused() {
        dropToSound()
        watch(seconds = 200, estimate = FAST, isPlaying = false, wantsToPlay = false)
        assertEquals(emptyList(), measuredAtMs)
    }

    @Test
    fun aPictureThatDoesNotLastMakesTheNextTryWaitLonger() {
        fun secondsOfSound(): Long {
            val from = nowMs
            while (fallback.tooSlow) watch(seconds = 1, estimate = FAST, measured = 3_000_000.0)
            return (nowMs - from) / 1_000
        }
        dropToSound()
        val waits = mutableListOf(secondsOfSound())
        repeat(4) {
            watch(seconds = 10, estimate = FAST)
            dropToSound()
            waits += secondsOfSound()
        }
        assertEquals(listOf(20L, 40L, 80L, 160L, 160L), waits.map { it / 10 * 10 })

        watch(seconds = 90, estimate = FAST)
        dropToSound()
        assertEquals(20, secondsOfSound() / 10 * 10, "that picture lasted")
    }

    @Test
    fun aSoundThatNeverComesIsNotAskedForAgainAtOnce() {
        watch(seconds = 2, estimate = SLOW, aheadMs = 0, soundComes = false)
        assertTrue(fallback.tooSlow)

        watch(seconds = 11, estimate = SLOW, aheadMs = 0, soundComes = false)
        assertFalse(fallback.tooSlow, "the server doesn't answer")
        watch(seconds = 8, estimate = SLOW, aheadMs = 0, soundComes = false)
        assertFalse(fallback.tooSlow)
        watch(seconds = 5, estimate = SLOW, aheadMs = 0, soundComes = false)
        assertTrue(fallback.tooSlow)
    }

    @Test
    fun aPictureThatRecoversBeforeTheSoundComesIsKept() {
        watch(seconds = 2, estimate = SLOW, aheadMs = 0, soundComes = false)
        watch(seconds = 1, estimate = SLOW, aheadMs = 8_000, soundComes = false)
        assertFalse(fallback.tooSlow)
    }

    @Test
    fun aCarThatTakesOverEndsIt() {
        dropToSound()
        fallback.takenOver()
        assertFalse(fallback.tooSlow)
    }

    @Test
    fun theWaitForAnAnswerCountsAndSoundSaysNothing() {
        assertEquals(256_000, segmentRate(bytes = 96_000, tookMs = 3_000), "2 s of 160p that took 3 s")
        assertEquals(null, segmentRate(bytes = 12_000, tookMs = 1_000))
        assertEquals(768_000_000, segmentRate(bytes = 96_000, tookMs = 0))
    }

    @Test
    fun soundThatComesInQuicklyShowsALinkThatIsFastAgain() {
        fun estimate(tookMs: Long, soundOnly: Boolean) = linkEstimate(419_000, 13_724, tookMs, soundOnly)
        assertEquals(2_287_333, estimate(tookMs = 48, soundOnly = true))
        assertEquals(419_000, estimate(tookMs = 1_270, soundOnly = true), "still slow")
        assertEquals(419_000, estimate(tookMs = 48, soundOnly = false), "too small to say anything of a picture")
    }

    private companion object {
        /** Too slow for 160p, which takes about 356 kbps however it is declared. */
        const val SLOW = 250_000L
        const val FAST = 3_000_000L
    }
}
