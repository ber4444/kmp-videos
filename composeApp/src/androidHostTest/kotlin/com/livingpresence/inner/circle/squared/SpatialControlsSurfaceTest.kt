package com.livingpresence.inner.circle.squared

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The controls' two bars never overlap: the bottom bar's scrim is drawn second, so where
 * they did, it dimmed Close and the buttons beside it.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-mdpi")
class SpatialControlsSurfaceTest {

    /** Where the bars ended up, in pixels, which are dp at the density used here. */
    private class Bars {
        var surface = Rect.Zero
        var topBarBottom = 0f
        var bottomBarTop = 0f
        var bottomBarHeight = 0f
    }

    @Composable
    private fun Controls(bars: Bars, modifier: Modifier) {
        PlayerControlsOverlay(
            modifier = modifier.onGloballyPositioned { bars.surface = it.boundsInWindow() },
            isPlaying = true,
            durationMs = 4_793_000L,
            positionMs = 2_292_000L,
            isLive = false,
            isSeekable = true,
            isScrubbing = false,
            sliderFraction = 0.48f,
            onSliderValueChange = {},
            onSliderValueChangeFinished = {},
            onPlayPauseToggle = {},
            onJumpToLive = {},
            onClose = {},
            onTopBarBottomChanged = { bars.topBarBottom = it },
            onBottomBarTopChanged = { bars.bottomBarTop = it },
            onBottomBarHeightChanged = { bars.bottomBarHeight = it },
        )
    }

    private fun inTheOrbiter(fontScale: Float, check: (Bars) -> Unit) = runComposeUiTest {
        val bars = Bars()
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                InnerCircleSquaredTheme {
                    Box(Modifier.size(1280.dp, 720.dp)) {
                        SpatialControlsSurface { Controls(bars, Modifier.fillMaxWidth()) }
                    }
                }
            }
        }
        runOnIdle { check(bars) }
    }

    @Test
    fun inTheOrbiter_theBarsFitWithoutOverlapping() = inTheOrbiter(fontScale = 1f) { bars ->
        assertTrue(bars.topBarBottom <= bars.bottomBarTop, "${bars.topBarBottom} > ${bars.bottomBarTop}")
        assertTrue(bars.surface.height >= SpatialControlsMinHeight.value, "height ${bars.surface.height}")
        assertEquals(bars.surface.bottom, bars.bottomBarTop + bars.bottomBarHeight, 1f)
    }

    @Test
    fun inTheOrbiter_largeTextMakesItTallerInsteadOfOverlapping() = inTheOrbiter(fontScale = 2f) { bars ->
        assertTrue(bars.topBarBottom <= bars.bottomBarTop, "${bars.topBarBottom} > ${bars.bottomBarTop}")
        assertTrue(bars.surface.height > SpatialControlsMinHeight.value, "height ${bars.surface.height}")
        assertEquals(bars.surface.bottom, bars.bottomBarTop + bars.bottomBarHeight, 1f)
    }

    /** The flat player, on a phone held sideways. */
    @Test
    fun overTheVideo_theBarsSitAtItsEdges() = runComposeUiTest {
        val bars = Bars()
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                InnerCircleSquaredTheme {
                    Box(Modifier.size(800.dp, 360.dp)) { Controls(bars, Modifier.fillMaxSize()) }
                }
            }
        }
        runOnIdle {
            assertEquals(360f, bars.surface.height, 1f)
            // One row of buttons from the top, and the rest from the bottom.
            assertTrue(bars.topBarBottom - bars.surface.top in 48f..72f, "top bar ${bars.topBarBottom}")
            assertEquals(bars.surface.bottom, bars.bottomBarTop + bars.bottomBarHeight, 1f)
            assertTrue(bars.topBarBottom < bars.bottomBarTop, "${bars.topBarBottom} >= ${bars.bottomBarTop}")
        }
    }
}
