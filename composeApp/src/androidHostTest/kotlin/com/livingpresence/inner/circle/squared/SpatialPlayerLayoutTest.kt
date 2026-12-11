package com.livingpresence.inner.circle.squared

import androidx.compose.ui.unit.dp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The size the Android XR video panel opens at, for the shapes of video the app plays. */
class SpatialPlayerLayoutTest {

    @Test
    fun landscapeVideo_opensAtFullWidth() {
        val (width, height) = spatialVideoPanelSize(16f / 9f)
        assertEquals(SpatialVideoPanelWidth, width)
        assertEquals(720.dp.value, height.value, 0.01f)
    }

    @Test
    fun portraitVideo_capsTheHeightAndNarrowsThePanel() {
        val (width, height) = spatialVideoPanelSize(9f / 16f)
        assertEquals(SpatialVideoPanelMaxHeight, height)
        assertEquals(450.dp.value, width.value, 0.01f)
    }

    @Test
    fun unknownAspectRatio_fallsBackTo16by9() {
        for (ratio in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val (width, height) = spatialVideoPanelSize(ratio)
            assertEquals(SpatialVideoPanelWidth, width, "ratio $ratio")
            assertEquals(720.dp.value, height.value, 0.01f, "ratio $ratio")
        }
    }

    @Test
    fun narrowerMaxWidth_shrinksTheLandscapePanelKeepingItsShape() {
        // The emulator's recommended box (1384 dp) less the caption panel (420 dp).
        val (width, height) = spatialVideoPanelSize(16f / 9f, maxWidth = 964.dp)
        assertEquals(964.dp.value, width.value, 0.01f)
        assertEquals(542.25f, height.value, 0.01f)
    }

    @Test
    fun widerMaxWidth_neverGrowsThePanelPastItsOpeningWidth() {
        val (width, _) = spatialVideoPanelSize(16f / 9f, maxWidth = 3000.dp)
        assertEquals(SpatialVideoPanelWidth, width)
    }

    @Test
    fun tinyMaxWidth_stopsAtTheMinimumWidth() {
        for (maxWidth in listOf(100.dp, 0.dp, (-50).dp)) {
            val (width, _) = spatialVideoPanelSize(16f / 9f, maxWidth = maxWidth)
            assertEquals(SpatialVideoPanelMinWidth, width, "maxWidth $maxWidth")
        }
    }

    @Test
    fun portraitVideo_isUnaffectedByAMaxWidthItAlreadyFits() {
        val (width, height) = spatialVideoPanelSize(9f / 16f, maxWidth = 964.dp)
        assertEquals(SpatialVideoPanelMaxHeight, height)
        assertEquals(450.dp.value, width.value, 0.01f)
    }

    @Test
    fun panelNeverExceedsItsBounds() {
        for (ratio in listOf(0.25f, 0.5f, 1f, 4f / 3f, 2.39f, 4f)) {
            val (width, height) = spatialVideoPanelSize(ratio)
            assertTrue(width <= SpatialVideoPanelWidth, "width for $ratio")
            assertTrue(height <= SpatialVideoPanelMaxHeight, "height for $ratio")
        }
    }
}
