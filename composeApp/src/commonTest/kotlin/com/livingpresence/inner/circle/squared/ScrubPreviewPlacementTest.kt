package com.livingpresence.inner.circle.squared

import androidx.compose.ui.geometry.Offset
import kotlin.test.Test
import kotlin.test.assertEquals

class ScrubPreviewPlacementTest {
    /** A 1000 px wide page whose controls start at 556, both in CSS pixels. */
    private fun at(thumbCss: Float, density: Float = 1f, widthCss: Float = 1000f) = scrubPreviewOffset(
        thumbCenterPx = thumbCss * density,
        controlsTopPx = 556f * density,
        windowWidthPx = widthCss * density,
        density = density,
    )

    @Test
    fun itSitsOverTheThumbJustAboveTheControls() {
        assertEquals(Offset(428f, 464f), at(thumbCss = 500f))
    }

    @Test
    fun aDenserScreenDoesNotMoveIt() {
        assertEquals(at(thumbCss = 500f), at(thumbCss = 500f, density = 2f))
        assertEquals(at(thumbCss = 500f), at(thumbCss = 500f, density = 3f))
    }

    @Test
    fun itStaysOnThePageAtBothEndsOfTheSlider() {
        assertEquals(8f, at(thumbCss = 26f).x)
        assertEquals(848f, at(thumbCss = 974f).x)
    }

    @Test
    fun aPageTooNarrowForItKeepsItsLeftSide() {
        assertEquals(8f, at(thumbCss = 60f, widthCss = 120f).x)
    }
}
