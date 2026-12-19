package com.livingpresence.inner.circle.squared

import android.app.Activity
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/**
 * Android XR's panels and Orbiters keep their content in a window of its own, which
 * outlives the composable that opened it. A plain FrameLayout stands in for that
 * window here: nothing but [SpatialContentHost] takes the content out of it.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpatialContentHostTest {
    private var composed = 0
    private var disposed = 0

    @Composable
    private fun CountedContent() {
        DisposableEffect(Unit) {
            composed++
            onDispose { disposed++ }
        }
    }

    @Test
    fun contentLeavesItsWindowForGoodWithTheComposableThatOpenedIt() = runComposeUiTest {
        var open by mutableStateOf(true)
        lateinit var window: FrameLayout
        setContent {
            val activity = LocalView.current.context as Activity
            if (open) {
                val host = remember { SpatialContentHost() }
                remember {
                    window = FrameLayout(activity)
                    window.addView(
                        ComposeView(activity).apply {
                            setContent {
                                host.Attach()
                                CountedContent()
                            }
                        },
                    )
                    activity.addContentView(
                        window,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                }
            }
        }
        runOnIdle {
            assertEquals(1, window.childCount)
            assertEquals(1, composed)
            assertEquals(0, disposed)
        }

        open = false
        // A disposed view that stayed in the window would compose again at this layout.
        runOnIdle { window.requestLayout() }

        runOnIdle {
            assertEquals(0, window.childCount)
            assertEquals(1, composed)
            assertEquals(1, disposed)
        }
    }
}
