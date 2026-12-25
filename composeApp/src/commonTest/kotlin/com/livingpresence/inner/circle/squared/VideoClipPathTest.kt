package com.livingpresence.inner.circle.squared

import androidx.compose.ui.geometry.Rect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VideoClipPathTest {

    @Test
    fun withoutAMenuTheWholeVideoShows() {
        assertEquals("none", videoClipPath(hole = null, videoTopPx = 112f, density = 2f))
        assertEquals("none", videoClipPath(hole = Rect.Zero, videoTopPx = 112f, density = 2f))
    }

    /** Window pixels become CSS pixels, measured from the video's own top edge. */
    @Test
    fun theHoleIsPlacedRelativeToTheVideo() {
        val path = videoClipPath(Rect(200f, 212f, 500f, 612f), videoTopPx = 112f, density = 2f)

        val points = path.removeSurrounding("polygon(evenodd, ", ")").split(", ")
        assertEquals(listOf("0 0", "100% 0", "100% 100%", "0 100%", "0 0"), points.take(5))
        assertEquals(
            listOf(100f to 50f, 250f to 50f, 250f to 250f, 100f to 250f, 100f to 50f),
            points.drop(5).map(::cssPoint),
        )
    }

    /** The menu opens over the top bar, so its hole starts above the video. */
    @Test
    fun aHoleMayStartAboveTheVideo() {
        val path = videoClipPath(Rect(200f, 0f, 500f, 612f), videoTopPx = 112f, density = 2f)

        assertTrue((100f to -56f) in path.removeSuffix(")").split(", ").drop(6).map(::cssPoint))
    }

    /** Numbers, not strings: JavaScript targets print a whole float without its ".0". */
    private fun cssPoint(point: String): Pair<Float, Float> {
        val (x, y) = point.split(" ").map { it.removeSuffix("px").toFloat() }
        return x to y
    }
}
