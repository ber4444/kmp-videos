package com.livingpresence.inner.circle.squared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * When the player says a live viewer is behind, and what it says. The edge is Media3's live
 * position on Android and AVPlayer's seekable end on iOS, as for [LiveEdgeKeeperTest].
 */
internal class BehindLiveTest {

    private val rule = BehindLive()

    private fun look(position: Double, edge: Double?): Double? = rule.look(position, edge)

    @Test
    fun a_live_viewer_is_told_nothing() {
        // Android plays 0 to 5 s past the live position, iOS 1 to 7 s past the seekable end.
        assertNull(look(607.0, 600.0))
        assertNull(look(600.0, 600.0))
        // Where a seek to the seekable end leaves an iOS viewer.
        assertNull(look(594.4, 600.0))
    }

    @Test
    fun a_short_stall_is_told_nothing() {
        assertNull(look(590.0, 600.0))
        assertNull(look(600.0 - BEHIND_LIVE_SHOW_SECONDS, 600.0), "only more than that")
    }

    @Test
    fun the_slow_link_freeze_of_224_is_told_how_far_behind() {
        // 30 to 35 s behind the end of the window, which Media3 keeps 12 s ahead of its
        // live position.
        assertEquals(18.0, BehindLive().look(582.0, 600.0))
        assertEquals(23.0, BehindLive().look(577.0, 600.0))
    }

    @Test
    fun a_pause_or_going_back_is_told_too() {
        assertEquals(60.0, look(940.0, 1_000.0))
        assertEquals(900.0, look(100.0, 1_000.0), "at once, for a seek back")
    }

    @Test
    fun a_viewer_keeping_pace_sees_a_steady_number() {
        assertEquals(22.0, look(578.0, 600.0))
        assertEquals(22.0, look(579.0, 600.0))
        assertEquals(22.0, look(581.0, 600.0), "not 19, while the edge stands between steps")
        assertEquals(22.0, look(582.0, 604.0))
        assertEquals(22.0, look(585.0, 604.0))
        assertEquals(22.5, look(585.5, 608.0), "a step a little late")
    }

    @Test
    fun a_paused_viewer_sees_it_grow_with_each_step() {
        assertEquals(20.0, look(580.0, 600.0))
        assertEquals(24.0, look(580.0, 604.0))
        assertEquals(28.0, look(580.0, 608.0))
    }

    @Test
    fun a_seek_back_shows_at_once() {
        assertEquals(22.0, look(578.0, 600.0))
        assertEquals(52.0, look(548.0, 600.0))
    }

    @Test
    fun in_an_outage_it_counts_down_in_steps_as_the_buffer_plays_out() {
        // The edge stands still without a connection: the distance read is too short, but
        // it is all the player knows.
        assertEquals(30.0, look(570.0, 600.0))
        assertEquals(30.0, look(575.0, 600.0))
        assertEquals(19.0, look(581.0, 600.0))
        assertEquals(19.0, look(590.0, 600.0))
        assertNull(look(594.5, 600.0))
    }

    @Test
    fun once_shown_it_stays_until_the_viewer_is_live_again() {
        assertEquals(20.0, look(580.0, 600.0))
        assertEquals(10.0, look(594.0, 604.0), "no flicker below the threshold")
        assertEquals(6.5, look(601.5, 608.0))
        assertNull(look(606.0, 612.0), "live again, by LiveEdgeKeeper's rule")
        assertNull(look(606.0, 616.0), "and it takes the full threshold to show again")
        assertEquals(16.0, look(604.0, 620.0))
    }

    @Test
    fun jumping_to_live_takes_it_away() {
        look(560.0, 600.0)
        assertNull(look(600.0, 600.0))
    }

    @Test
    fun a_stream_that_is_not_live_or_not_loaded_starts_over() {
        look(560.0, 600.0)
        assertNull(look(560.0, null))
        assertNull(rule.secondsBehind)
        assertNull(look(590.0, 600.0), "a stream that comes back has to be far behind again")
        assertEquals(40.0, look(560.0, 600.0))
    }

    @Test
    fun an_unknown_position_starts_over() {
        look(560.0, 600.0)
        assertNull(look(Double.NaN, 600.0))
        assertNull(look(590.0, 600.0))
    }

    @Test
    fun the_last_look_is_what_it_shows() {
        look(560.0, 600.0)
        assertEquals(40.0, rule.secondsBehind)
        look(562.5, 604.0)
        assertEquals(41.5, rule.secondsBehind)
    }

    // ── What it says ──────────────────────────────────────────────────────────────

    @Test
    fun under_a_minute_in_seconds() {
        assertEquals("15 s behind · Jump to live", behindLiveText(15.9))
        assertEquals("45 s behind · Jump to live", behindLiveText(45.0))
        assertEquals("59 s behind · Jump to live", behindLiveText(59.99))
    }

    @Test
    fun under_an_hour_in_whole_minutes() {
        assertEquals("1 min behind · Jump to live", behindLiveText(60.0))
        assertEquals("1 min behind · Jump to live", behindLiveText(119.0))
        assertEquals("3 min behind · Jump to live", behindLiveText(3 * 60.0 + 20.0))
        assertEquals("59 min behind · Jump to live", behindLiveText(3_599.0))
    }

    @Test
    fun beyond_in_hours_and_minutes() {
        assertEquals("1 h behind · Jump to live", behindLiveText(3_600.0))
        assertEquals("1 h behind · Jump to live", behindLiveText(3_659.0))
        assertEquals("1 h 5 min behind · Jump to live", behindLiveText(3_900.0))
        assertEquals("2 h 1 min behind · Jump to live", behindLiveText(7_260.0))
    }

    @Test
    fun screen_readers_hear_words() {
        assertEquals("45 seconds behind live. Jump to live", behindLiveSpokenLabel(45.0))
        assertEquals("1 minute behind live. Jump to live", behindLiveSpokenLabel(60.0))
        assertEquals("3 minutes behind live. Jump to live", behindLiveSpokenLabel(180.0))
        assertEquals("1 hour behind live. Jump to live", behindLiveSpokenLabel(3_600.0))
        assertEquals("1 hour 1 minute behind live. Jump to live", behindLiveSpokenLabel(3_660.0))
        assertEquals("2 hours 5 minutes behind live. Jump to live", behindLiveSpokenLabel(7_500.0))
    }

    @Test
    fun nonsense_reads_as_nothing_behind() {
        assertEquals("0 s behind · Jump to live", behindLiveText(-3.0))
        assertEquals("0 s behind · Jump to live", behindLiveText(Double.NaN))
    }
}
