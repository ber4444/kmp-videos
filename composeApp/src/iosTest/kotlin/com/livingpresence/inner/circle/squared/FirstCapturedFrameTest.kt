package com.livingpresence.inner.circle.squared

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

internal class FirstCapturedFrameTest {

    private val tried = mutableListOf<String>()

    private suspend fun search(results: Map<String, FrameCapture<String>>): String? =
        firstCapturedFrame(results.keys.toList()) { url ->
            tried += url
            results.getValue(url)
        }

    @Test
    fun aFrameFromTheCheapestRenditionEndsTheSearch() = runTest {
        val frame = search(
            mapOf(
                "160p" to FrameCapture.Captured("small"),
                "360p" to FrameCapture.Captured("medium"),
            ),
        )

        assertEquals("small", frame)
        assertEquals(listOf("160p"), tried)
    }

    @Test
    fun aRenditionThatCannotBePlayedHandsOverToTheNext() = runTest {
        val frame = search(
            mapOf(
                "160p" to FrameCapture.Unplayable,
                "360p" to FrameCapture.Unplayable,
                "720p" to FrameCapture.Captured("large"),
            ),
        )

        assertEquals("large", frame)
        assertEquals(listOf("160p", "360p", "720p"), tried)
    }

    @Test
    fun aTimeoutDoesNotMoveOnToAHeavierRendition() = runTest {
        val frame = search(
            mapOf(
                "160p" to FrameCapture.TimedOut,
                "360p" to FrameCapture.Captured("medium"),
            ),
        )

        assertNull(frame)
        assertEquals(listOf("160p"), tried)
    }
}
