package com.livingpresence.inner.circle.squared

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class LargerTierRoomTest {

    private val room = LargerTierRoom()
    private var now = 0L

    /** Looks for [seconds] at a link of [kbps], and answers what it says at the end. */
    private fun link(kbps: Int, seconds: Int): Boolean {
        repeat(seconds * 4) {
            now += 250
            room.look(now, kbps * 1000.0, TIER)
        }
        return room.hasRoom
    }

    @Test
    fun aFastLinkHasRoomFromTheStart() {
        assertTrue(room.hasRoom)
        assertTrue(link(kbps = 20_000, seconds = 30))
    }

    @Test
    fun aLinkThatTurnsSlowHasNoneAtOnce() {
        link(kbps = 20_000, seconds = 30)
        assertFalse(link(kbps = 1_500, seconds = 1), "before AVPlayer takes it for a slower one still")
    }

    @Test
    fun aLinkInBetweenKeepsWhatThereIs() {
        assertTrue(link(kbps = 1_900, seconds = 60))
        link(kbps = 850, seconds = 1)
        assertFalse(link(kbps = 1_900, seconds = 60))
    }

    @Test
    fun theWayBackTakesALinkThatStaysFast() {
        link(kbps = 850, seconds = 5)
        assertFalse(link(kbps = 8_000, seconds = 7))
        assertFalse(link(kbps = 1_200, seconds = 1))
        assertFalse(link(kbps = 8_000, seconds = 7), "counts from the start again")
        assertTrue(link(kbps = 8_000, seconds = 2))
    }

    @Test
    fun anUnknownRateChangesNothing() {
        assertTrue(link(kbps = 0, seconds = 30))
        link(kbps = 850, seconds = 5)
        assertFalse(link(kbps = 0, seconds = 30))
    }

    private companion object {
        const val TIER = 1_060_000
    }
}
