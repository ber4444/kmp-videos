package com.livingpresence.inner.circle.squared

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The positions and edges are the ones measured on a live event, 2026-12-19. */
internal class LiveEdgeKeeperTest {

    private val rule = LiveEdgeKeeper()

    private fun watch(position: Double, edge: Double?) = rule.look(position, edge, playing = true)

    @Test
    fun a_live_viewer_goes_back_to_the_live_edge() {
        watch(94.3, 93.1)
        assertTrue(rule.returnsToLive(96.5, 93.1, paused = false))
    }

    @Test
    fun a_live_viewer_still_counts_as_live_after_playing_out_the_buffer_in_an_outage() {
        watch(92.25, 91.1)
        watch(94.3, 93.1)
        assertTrue(rule.returnsToLive(101.95, 93.1, paused = false))
    }

    @Test
    fun a_viewer_who_went_back_keeps_the_place() {
        watch(126.0, 163.2)
        assertFalse(rule.returnsToLive(128.0, 163.2, paused = false))
    }

    @Test
    fun a_viewer_who_went_back_keeps_the_place_after_playing_out_the_buffer_in_an_outage() {
        watch(127.3, 165.2)
        watch(129.6, 167.2)
        watch(176.1, 167.2)
        assertFalse(rule.returnsToLive(176.1, 167.2, paused = false))
    }

    @Test
    fun going_back_counts_before_the_edge_moves_again() {
        watch(94.3, 93.1)
        assertFalse(rule.returnsToLive(79.3, 93.1, paused = false))
    }

    @Test
    fun returning_to_the_edge_makes_the_viewer_live_again() {
        watch(126.0, 163.2)
        watch(166.0, 165.2)
        assertTrue(rule.returnsToLive(167.0, 165.2, paused = false))
    }

    @Test
    fun a_few_seconds_lost_to_a_short_stall_still_count_as_live() {
        watch(90.0, 95.0)
        assertTrue(rule.returnsToLive(91.0, 95.0, paused = false))
    }

    @Test
    fun a_paused_viewer_keeps_the_place_even_at_the_edge() {
        watch(94.3, 93.1)
        assertFalse(rule.returnsToLive(94.3, 93.1, paused = true))
    }

    @Test
    fun a_recording_always_resumes_where_it_was() {
        watch(3770.0, null)
        assertFalse(rule.returnsToLive(3770.0, null, paused = false))
        assertFalse(rule.returnsToLive(12.0, null, paused = false))
    }

    @Test
    fun an_item_that_is_still_loading_does_not_count() {
        watch(126.0, 163.2)
        rule.look(0.0, 165.2, playing = false)
        assertFalse(rule.returnsToLive(176.0, 163.2, paused = false))
    }

    // ── What Android feeds it as well: seeks, pauses, and the threshold ─────────

    @Test
    fun six_seconds_behind_still_counts_as_live_and_a_little_more_does_not() {
        assertTrue(watchingLive(position = 594.0, liveEdge = 600.0))
        assertFalse(watchingLive(position = 593.9, liveEdge = 600.0))
        assertTrue(watchingLive(position = 608.0, liveEdge = 600.0), "the audio rendition plays past the edge")
    }

    @Test
    fun jumping_to_the_edge_makes_the_viewer_live_at_once() {
        watch(500.0, 600.0)
        rule.moved(600.0, 600.0)
        assertTrue(rule.returnsToLive(612.0, 600.0, paused = false))
    }

    @Test
    fun going_back_counts_from_the_moment_of_the_seek() {
        watch(600.0, 600.0)
        rule.moved(550.0, 600.0)
        assertFalse(rule.returnsToLive(562.0, 600.0, paused = false))
    }

    @Test
    fun a_seek_where_the_edge_is_unknown_counts_as_behind() {
        watch(600.0, 600.0)
        rule.moved(600.0, null)
        assertFalse(rule.returnsToLive(601.0, 600.0, paused = false))
    }

    @Test
    fun a_pause_counts_as_behind_until_the_next_look() {
        watch(600.0, 600.0)
        rule.paused()
        assertFalse(rule.returnsToLive(601.0, 600.0, paused = false))
        watch(602.0, 604.0)
        assertTrue(rule.returnsToLive(603.0, 604.0, paused = false))
    }
}
