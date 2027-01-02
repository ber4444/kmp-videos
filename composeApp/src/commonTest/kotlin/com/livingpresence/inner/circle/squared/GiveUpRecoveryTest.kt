package com.livingpresence.inner.circle.squared

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
internal class GiveUpRecoveryTest {

    /** Behaves as AVPlayer did when measured: giving up also drops the rate to zero. */
    private class FakePlayer(private val scope: TestScope) : GiveUpPlayer {
        var gaveUp = false
        var rate = 1f
        var moving = true
        var progress = 0.0
        val reloadedAt = mutableListOf<Long>()
        var onReload: () -> Unit = { moving = true }
        var reloadTakesMs = 0L

        override fun hasGivenUp() = gaveUp
        override fun wantsToPlay() = rate > 0f
        override fun isPlaying() = moving
        override fun isStalled() = rate > 0f && !moving
        override fun loadProgress() = progress
        override suspend fun reloadAndPlay() {
            delay(reloadTakesMs)
            reloadedAt += scope.currentTime
            gaveUp = false
            rate = 1f
            onReload()
        }

        fun giveUp() {
            gaveUp = true
            rate = 0f
            moving = false
        }

        /** Waits for data that never comes, and reports nothing. */
        fun goSilent() {
            moving = false
        }

        fun pause() {
            rate = 0f
            moving = false
        }
    }

    private class Rig(val scope: TestScope, answer: suspend () -> StreamAnswer) {
        var asked = 0
        val player = FakePlayer(scope)
        val recovery = GiveUpRecovery(player, askForStream = { asked++; answer() })
        private lateinit var poll: Job

        fun start() {
            poll = scope.launch {
                while (true) {
                    recovery.check(scope.currentTime, scope = this)
                    delay(250)
                }
            }
        }

        fun stop() = poll.cancel()
    }

    private fun rigTest(
        answer: suspend TestScope.() -> StreamAnswer = { StreamAnswer.SERVED },
        body: suspend TestScope.(Rig) -> Unit,
    ) = runTest {
        val rig = Rig(this) { answer() }
        rig.start()
        advanceTimeBy(1_000)
        body(rig)
        rig.stop()
    }

    @Test
    fun a_player_that_gave_up_is_reloaded_at_once_when_the_stream_answers() = rigTest { rig ->
        rig.player.giveUp()
        advanceTimeBy(500)
        assertEquals(1, rig.player.reloadedAt.size)
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
    }

    @Test
    fun the_look_that_finds_the_player_given_up_already_says_so() = runTest {
        val player = FakePlayer(this)
        val recovery = GiveUpRecovery(player, askForStream = { awaitCancellation() })
        recovery.check(0, backgroundScope)
        player.giveUp()
        recovery.check(250, backgroundScope)
        assertEquals(RecoveryState.RECONNECTING, recovery.state)
    }

    @Test
    fun normal_playback_never_asks_for_the_stream() = rigTest { rig ->
        advanceTimeBy(60_000)
        assertEquals(0, rig.asked)
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
    }

    @Test
    fun it_waits_for_the_connection_before_reloading() {
        var back = false
        rigTest(answer = { if (back) StreamAnswer.SERVED else StreamAnswer.NONE }) { rig ->
            rig.player.giveUp()
            advanceTimeBy(60_000)
            assertEquals(RecoveryState.RECONNECTING, rig.recovery.state)
            assertEquals(0, rig.player.reloadedAt.size)
            assertTrue(rig.asked in 14..18, "asked ${rig.asked} times in a minute")

            back = true
            advanceTimeBy(4_500)
            assertEquals(1, rig.player.reloadedAt.size)
        }
    }

    @Test
    fun it_goes_on_recovering_until_the_reloaded_stream_plays() = rigTest { rig ->
        rig.player.onReload = {}
        rig.player.giveUp()
        advanceTimeBy(5_000)
        assertEquals(1, rig.player.reloadedAt.size)
        assertEquals(RecoveryState.RECONNECTING, rig.recovery.state)

        rig.player.moving = true
        advanceTimeBy(300)
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
    }

    @Test
    fun a_player_paused_before_it_gave_up_stays_paused() = rigTest { rig ->
        rig.player.pause()
        advanceTimeBy(500)
        rig.player.giveUp()
        advanceTimeBy(30_000)
        assertEquals(0, rig.asked)
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
    }

    @Test
    fun pausing_calls_off_a_recovery_even_while_it_waits_for_an_answer() = rigTest(answer = { awaitCancellation() }) { rig ->
        rig.player.giveUp()
        advanceTimeBy(2_000)
        assertEquals(RecoveryState.RECONNECTING, rig.recovery.state)

        rig.recovery.viewerPaused()
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
        advanceTimeBy(30_000)
        assertEquals(1, rig.asked)
        assertEquals(0, rig.player.reloadedAt.size)
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
    }

    @Test
    fun play_pressed_outside_the_app_waits_for_the_stream_too() {
        var back = false
        rigTest(answer = { if (back) StreamAnswer.SERVED else StreamAnswer.NONE }) { rig ->
            rig.recovery.viewerPaused()
            rig.player.pause()
            rig.player.giveUp()
            advanceTimeBy(5_000)
            assertEquals(RecoveryState.IDLE, rig.recovery.state)

            rig.player.rate = 1f
            advanceTimeBy(20_000)
            assertEquals(RecoveryState.RECONNECTING, rig.recovery.state)
            assertEquals(0, rig.player.reloadedAt.size, "a reload now would fail")

            back = true
            advanceTimeBy(10_000)
            assertEquals(1, rig.player.reloadedAt.size)
        }
    }

    @Test
    fun a_viewer_who_returns_does_not_sit_out_the_wait() {
        var back = false
        rigTest(answer = { if (back) StreamAnswer.SERVED else StreamAnswer.NONE }) { rig ->
            rig.player.giveUp()
            advanceTimeBy(7_500) // Asked at 0, 1, 3 and 7 s; the next one is due at 11 s.
            assertEquals(4, rig.asked)

            back = true
            rig.recovery.viewerReturned()
            assertEquals(RecoveryState.RECONNECTING, rig.recovery.state)
            advanceTimeBy(300)
            assertEquals(1, rig.player.reloadedAt.size)
        }
    }

    @Test
    fun returning_to_a_paused_player_leaves_it_paused() = rigTest { rig ->
        rig.recovery.viewerPaused()
        rig.player.pause()
        rig.player.giveUp()
        rig.recovery.viewerReturned()
        advanceTimeBy(30_000)
        assertEquals(0, rig.asked)
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
    }

    @Test
    fun pause_pressed_outside_the_app_calls_the_recovery_off() {
        var back = false
        rigTest(answer = { if (back) StreamAnswer.SERVED else StreamAnswer.NONE }) { rig ->
            rig.player.giveUp()
            advanceTimeBy(5_000)
            rig.player.rate = 1f
            advanceTimeBy(5_000)
            assertEquals(RecoveryState.RECONNECTING, rig.recovery.state)

            rig.player.rate = 0f
            advanceTimeBy(300)
            assertEquals(RecoveryState.IDLE, rig.recovery.state)
            back = true
            advanceTimeBy(60_000)
            assertEquals(0, rig.player.reloadedAt.size)
        }
    }

    @Test
    fun a_reload_that_fails_after_play_was_pressed_outside_the_app_is_no_pause() = rigTest { rig ->
        var failures = 0
        rig.player.onReload = { if (failures++ < 2) rig.player.giveUp() else rig.player.moving = true }
        rig.recovery.viewerPaused()
        rig.player.pause()
        rig.player.giveUp()
        advanceTimeBy(2_000)
        rig.player.rate = 1f
        advanceTimeBy(30_000)
        assertEquals(3, rig.player.reloadedAt.size)
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
    }

    @Test
    fun one_press_of_play_outside_the_app_gives_a_refused_stream_one_more_try() =
        rigTest(answer = { StreamAnswer.REFUSED }) { rig ->
            rig.player.giveUp()
            advanceTimeBy(2_000)
            assertEquals(RecoveryState.STOPPED, rig.recovery.state)
            assertEquals(1, rig.asked)

            rig.player.rate = 1f // And AVPlayer leaves it there.
            advanceTimeBy(60_000)
            assertEquals(2, rig.asked)
            assertEquals(RecoveryState.STOPPED, rig.recovery.state)
        }

    @Test
    fun pausing_while_the_reload_looks_for_the_ladder_leaves_the_player_paused() = rigTest { rig ->
        rig.player.reloadTakesMs = 3_000
        rig.player.giveUp()
        advanceTimeBy(2_000)
        assertEquals(RecoveryState.RECONNECTING, rig.recovery.state)

        rig.recovery.viewerPaused()
        advanceTimeBy(30_000)
        assertEquals(0, rig.player.reloadedAt.size)
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
    }

    @Test
    fun a_reload_that_takes_its_time_is_made_only_once() = rigTest { rig ->
        rig.player.reloadTakesMs = 3_000
        rig.player.giveUp()
        advanceTimeBy(30_000)
        assertEquals(1, rig.player.reloadedAt.size)
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
    }

    @Test
    fun pausing_while_the_reloaded_stream_loads_ends_the_recovery() = rigTest { rig ->
        rig.player.onReload = {}
        rig.player.giveUp()
        advanceTimeBy(2_000)
        assertEquals(RecoveryState.RECONNECTING, rig.recovery.state)

        // From Picture in Picture, say, so the screen hears nothing of it.
        rig.player.pause()
        advanceTimeBy(300)
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
    }

    @Test
    fun play_after_a_pause_recovers_even_if_the_reload_fails_before_the_next_look() {
        var back = false
        rigTest(answer = { if (back) StreamAnswer.SERVED else StreamAnswer.NONE }) { rig ->
            rig.player.giveUp()
            advanceTimeBy(1_000)
            rig.recovery.viewerPaused()
            advanceTimeBy(1_000)

            // Play reloads the item, which fails at once: there is still no connection.
            rig.recovery.viewerPlayed()
            rig.player.giveUp()
            advanceTimeBy(1_000)
            assertEquals(RecoveryState.RECONNECTING, rig.recovery.state)

            back = true
            advanceTimeBy(5_000)
            assertEquals(1, rig.player.reloadedAt.size)
        }
    }

    @Test
    fun a_stream_the_server_refuses_is_not_reloaded() = rigTest(answer = { StreamAnswer.REFUSED }) { rig ->
        rig.player.giveUp()
        advanceTimeBy(60_000)
        assertEquals(1, rig.asked)
        assertEquals(0, rig.player.reloadedAt.size)
        assertEquals(RecoveryState.STOPPED, rig.recovery.state)
    }

    @Test
    fun reloads_that_never_hold_are_spaced_out_and_then_stop() = rigTest { rig ->
        rig.player.onReload = { rig.player.giveUp() }
        rig.player.giveUp()
        advanceTimeBy(120_000)
        assertEquals(5, rig.player.reloadedAt.size)
        val gaps = rig.player.reloadedAt.zipWithNext { a, b -> b - a }
        assertTrue(gaps[0] >= 1_000 && gaps[1] >= 2_000 && gaps[2] >= 4_000, "gaps were $gaps")
        assertEquals(RecoveryState.STOPPED, rig.recovery.state)

        // Play gives it a fresh set of tries.
        rig.recovery.viewerPlayed()
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
        advanceTimeBy(60_000)
        assertEquals(10, rig.player.reloadedAt.size)
    }

    @Test
    fun a_stream_that_plays_after_all_clears_the_stopped_state() = rigTest(answer = { StreamAnswer.REFUSED }) { rig ->
        rig.player.giveUp()
        advanceTimeBy(1_000)
        assertEquals(RecoveryState.STOPPED, rig.recovery.state)

        // Started from Picture in Picture, so the screen hears nothing of it.
        rig.player.reloadAndPlay()
        advanceTimeBy(300)
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
    }

    @Test
    fun a_player_that_goes_silent_is_reloaded_once_it_had_its_chance() {
        var back = false
        rigTest(answer = { if (back) StreamAnswer.SERVED else StreamAnswer.NONE }) { rig ->
            rig.player.goSilent()
            advanceTimeBy(9_000)
            assertEquals(0, rig.asked, "a stall this short is nothing unusual")
            assertEquals(RecoveryState.IDLE, rig.recovery.state)

            advanceTimeBy(30_000)
            assertEquals(RecoveryState.RECONNECTING, rig.recovery.state)
            assertEquals(0, rig.player.reloadedAt.size, "the connection is still down")

            back = true
            advanceTimeBy(8_000)
            assertEquals(0, rig.player.reloadedAt.size, "it may still carry on by itself")
            advanceTimeBy(8_000)
            assertEquals(1, rig.player.reloadedAt.size)
            assertEquals(RecoveryState.IDLE, rig.recovery.state)
        }
    }

    @Test
    fun a_silent_player_that_carries_on_by_itself_is_left_alone() = rigTest { rig ->
        rig.player.goSilent()
        advanceTimeBy(15_000)
        assertEquals(RecoveryState.RECONNECTING, rig.recovery.state)

        rig.player.progress += 1
        advanceTimeBy(300)
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
        rig.player.moving = true
        advanceTimeBy(60_000)
        assertEquals(0, rig.player.reloadedAt.size)
    }

    @Test
    fun a_slow_link_that_still_delivers_is_never_reloaded() = rigTest { rig ->
        rig.player.goSilent()
        repeat(20) {
            advanceTimeBy(8_000)
            rig.player.progress += 1
        }
        assertEquals(0, rig.asked)
        assertEquals(0, rig.player.reloadedAt.size)
    }

    @Test
    fun a_reloaded_stream_gets_longer_to_load_than_a_silent_one() = rigTest { rig ->
        rig.player.onReload = {}
        rig.player.giveUp()
        advanceTimeBy(39_000)
        assertEquals(1, rig.player.reloadedAt.size)
        assertEquals(RecoveryState.RECONNECTING, rig.recovery.state)

        advanceTimeBy(15_000)
        assertEquals(2, rig.player.reloadedAt.size)
    }

    @Test
    fun a_player_that_gives_up_after_going_silent_needs_no_more_grace() = rigTest { rig ->
        rig.player.goSilent()
        advanceTimeBy(12_000)
        assertEquals(0, rig.player.reloadedAt.size)
        rig.player.giveUp()
        advanceTimeBy(1_000)
        assertEquals(1, rig.player.reloadedAt.size)
    }

    @Test
    fun pausing_a_silent_player_calls_the_recovery_off() = rigTest { rig ->
        rig.player.goSilent()
        advanceTimeBy(12_000)
        rig.recovery.viewerPaused()
        rig.player.pause()
        advanceTimeBy(60_000)
        assertEquals(0, rig.player.reloadedAt.size)
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
    }

    @Test
    fun dropouts_with_steady_playback_between_them_never_use_up_the_reloads() = rigTest { rig ->
        repeat(8) {
            rig.player.giveUp()
            advanceTimeBy(12_000)
        }
        assertEquals(8, rig.player.reloadedAt.size)
        assertEquals(RecoveryState.IDLE, rig.recovery.state)
    }

    @Test
    fun a_busy_server_is_asked_again_and_the_viewer_is_told() {
        var busy = true
        rigTest(answer = { if (busy) StreamAnswer.BUSY else StreamAnswer.SERVED }) { rig ->
            rig.player.giveUp()
            advanceTimeBy(30_000)
            assertEquals(0, rig.player.reloadedAt.size)
            assertEquals(SlowLinkNotice.SERVER_BUSY, rig.recovery.notice)

            busy = false
            advanceTimeBy(5_000)
            assertEquals(1, rig.player.reloadedAt.size)
            assertEquals(null, rig.recovery.notice)
        }
    }

    @Test
    fun a_silent_player_is_left_alone_while_the_event_stands_still() {
        // The first question has nothing to compare the playlist with. The second has.
        var asked = 0
        rigTest(answer = { if (asked++ == 0) StreamAnswer.SERVED else StreamAnswer.STANDS_STILL }) { rig ->
            rig.player.goSilent()
            advanceTimeBy(120_000)
            assertEquals(0, rig.player.reloadedAt.size)
            assertEquals(SlowLinkNotice.STANDS_STILL, rig.recovery.notice)
        }
    }

    @Test
    fun a_live_event_gets_many_more_tries_further_apart() = runTest {
        val player = FakePlayer(this).apply { onReload = { giveUp() } }
        val recovery = GiveUpRecovery(
            player,
            askForStream = { StreamAnswer.SERVED },
            retryDelays = { GiveUpRecovery.LIVE_RETRY_DELAYS },
            maxReloads = { GiveUpRecovery.LIVE_MAX_RELOADS },
        )
        val poll = launch {
            while (true) {
                recovery.check(currentTime, scope = this)
                delay(250)
            }
        }
        advanceTimeBy(1_000)
        player.giveUp()
        advanceTimeBy(5 * 60_000)
        assertEquals(RecoveryState.RECONNECTING, recovery.state)
        assertTrue(player.reloadedAt.size in 30..40, "reloaded ${player.reloadedAt.size} times in 5 minutes")
        poll.cancel()
    }

    /** Android's player plays the new item before the reload that asked for it has returned. */
    @Test
    fun an_item_that_plays_for_a_moment_and_fails_waits_longer_each_time() = runTest {
        val starts = mutableListOf<Long>()
        val player = FakePlayer(this)
        val androidPlayer = object : GiveUpPlayer by player {
            override suspend fun reloadAndPlay() {
                starts += currentTime
                player.gaveUp = false
                player.rate = 1f
                player.moving = true
                backgroundScope.launch {
                    delay(600)
                    player.giveUp()
                }
                delay(1_000)
            }
        }
        val recovery = GiveUpRecovery(
            androidPlayer,
            askForStream = { StreamAnswer.SERVED },
            retryDelays = { GiveUpRecovery.LIVE_RETRY_DELAYS },
            maxReloads = { GiveUpRecovery.LIVE_MAX_RELOADS },
        )
        val poll = launch {
            while (true) {
                recovery.check(currentTime, scope = this)
                delay(250)
            }
        }
        advanceTimeBy(1_000)
        player.giveUp()
        advanceTimeBy(60_000)
        poll.cancel()
        val waits = starts.zipWithNext { a, b -> b - a }
        assertTrue(waits.size in 4..8, "waits of $waits ms")
        assertTrue(waits.zipWithNext().all { (a, b) -> b >= a - 500 }, "waits of $waits ms")
    }

    @Test
    fun viewers_do_not_all_come_back_at_the_same_moment() {
        val delays = List(200) { 10.seconds.spreadOut() }
        assertTrue(delays.all { it in 7.5.seconds..12.5.seconds })
        assertTrue(delays.distinct().size > 100)
    }
}
