package com.livingpresence.inner.circle.squared

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class LiveLabelTest {

    private val label = LiveLabel()

    @Test
    fun a_recording_never_says_live_while_it_opens() {
        // AVPlayer gives an item that is still loading an indefinite duration.
        repeat(20) {
            label.look(itemReady = false, indefiniteDuration = true)
            assertFalse(label.isLive)
        }
        label.look(itemReady = true, indefiniteDuration = false)
        assertFalse(label.isLive)
    }

    @Test
    fun a_live_event_says_live_once_it_is_ready() {
        label.look(itemReady = false, indefiniteDuration = true)
        assertFalse(label.isLive)
        label.look(itemReady = true, indefiniteDuration = true)
        assertTrue(label.isLive)
    }

    @Test
    fun a_live_event_keeps_saying_live_while_its_stream_loads_again() {
        label.look(itemReady = true, indefiniteDuration = true)
        label.look(itemReady = false, indefiniteDuration = true)
        assertTrue(label.isLive)
        label.look(itemReady = true, indefiniteDuration = true)
        assertTrue(label.isLive)
    }

    @Test
    fun a_live_event_that_ended_stops_saying_live_once_its_recording_loads() {
        label.look(itemReady = true, indefiniteDuration = true)
        label.look(itemReady = false, indefiniteDuration = true)
        label.look(itemReady = true, indefiniteDuration = false)
        assertFalse(label.isLive)
    }
}
