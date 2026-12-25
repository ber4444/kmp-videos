package com.livingpresence.inner.circle.squared

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** When the Concerts page looks for a concert by itself. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LookForDueConcertTest {

    private val start = Instant.parse("2026-12-27T22:30:00Z")
    private var looks = 0
    private var isLive by mutableStateOf(false)

    private val screen = object : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
    }

    /** Shows the page at [opened], with a wall clock that moves with the test's own. */
    private fun page(opened: Instant, check: ComposeUiTest.() -> Unit) = runComposeUiTest {
        mainClock.autoAdvance = false
        val testClock = mainClock
        val zero = testClock.currentTime
        val clock = object : Clock {
            override fun now() = opened + (testClock.currentTime - zero).milliseconds
        }
        setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides screen) {
                LookForDueConcert(listOf(start), isLive, clock) { looks++ }
            }
        }
        pass(1.seconds)
        check()
    }

    private fun ComposeUiTest.pass(time: Duration) {
        mainClock.advanceTimeBy(time.inWholeMilliseconds)
        waitForIdle()
    }

    @Test
    fun itLooksOnceAMinuteFromTenMinutesBeforeUntilHalfAnHourAfter() = page(start - 20.minutes) {
        pass(9.minutes)
        assertEquals(0, looks)

        pass(6.minutes)
        assertEquals(6, looks, "at each minute from the tenth to the fifteenth")

        pass(60.minutes)
        assertEquals(40, looks, "ten minutes before and thirty after")
    }

    @Test
    fun itStopsOnceAConcertIsLive() = page(start) {
        assertEquals(1, looks, "someone who opens the page late is not kept waiting")
        pass(2.minutes)
        assertEquals(3, looks)

        isLive = true
        // The page has to be redrawn before the clock jumps, as it would be within a frame.
        waitForIdle()
        pass(1.seconds)
        pass(5.minutes)

        assertEquals(3, looks)
    }

    @Test
    fun itRestsWhileThePageIsOffScreenAndLooksAtOnceWhenItIsBack() = page(start) {
        screen.lifecycle.currentState = Lifecycle.State.CREATED
        pass(5.minutes)
        assertEquals(1, looks)

        screen.lifecycle.currentState = Lifecycle.State.RESUMED
        pass(1.seconds)

        assertEquals(2, looks)
    }
}
