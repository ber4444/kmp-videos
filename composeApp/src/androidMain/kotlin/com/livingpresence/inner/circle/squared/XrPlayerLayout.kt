package com.livingpresence.inner.circle.squared

import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.xr.compose.platform.LocalSession
import androidx.xr.compose.platform.LocalSpatialCapabilities
import androidx.xr.compose.spatial.Orbiter
import androidx.xr.compose.spatial.OrbiterDefaults
import androidx.xr.compose.spatial.OrbiterPosition
import androidx.xr.compose.spatial.Subspace
import androidx.xr.compose.subspace.SpatialPanel
import androidx.xr.compose.subspace.SpatialRow
import androidx.xr.compose.subspace.SubspaceComposable
import androidx.xr.compose.subspace.layout.SubspaceModifier
import androidx.xr.compose.subspace.layout.height
import androidx.xr.compose.subspace.layout.movable
import androidx.xr.compose.subspace.layout.resizable
import androidx.xr.compose.subspace.layout.width
import androidx.xr.compose.unit.DpVolumeOffset
import androidx.xr.scenecore.scene

// Android XR layout for the player. Everything here is drawn only in Full Space,
// where LocalSpatialCapabilities reports spatial UI. On every other device the
// player screen keeps its flat layout, and XrSpaceToggle draws nothing.

/** The video panel's width as it opens. Its height follows the video's aspect ratio. */
internal val SpatialVideoPanelWidth: Dp = 1280.dp

/**
 * Tallest the video panel opens at. A 9:16 phone video at the full width would be
 * 2276 dp tall, far past what fits in view; capping the height and narrowing the
 * panel keeps the whole frame in front of the viewer.
 */
internal val SpatialVideoPanelMaxHeight: Dp = 800.dp

/**
 * Narrowest the video panel opens at when it makes room for the caption panel. It
 * only matters where Android XR recommends a very narrow content box.
 */
internal val SpatialVideoPanelMinWidth: Dp = 480.dp

/** The caption panel sits beside the video at this width, as a rolling transcript. */
internal val SpatialCaptionPanelWidth: Dp = 420.dp

/**
 * Least height of the Orbiter that carries the player controls under the video panel:
 * what their two bars take at the default text size. Starting there keeps the Orbiter
 * from growing when the slider appears, which is once the video's length is known.
 */
internal val SpatialControlsMinHeight: Dp = 200.dp

/** Gap between the bottom edge of the video panel and the controls Orbiter. */
private val SpatialControlsGap = 24.dp

/**
 * The flat overlay keeps three rows so the captions never cover much of the video.
 * The spatial caption panel covers nothing, so it shows a longer transcript. 30 cues
 * is all CaptionAccumulator keeps, so asking for more would change nothing.
 */
internal const val SPATIAL_CAPTION_MAX_CUES: Int = 30
internal const val SPATIAL_CAPTION_MAX_ROWS: Int = 14

/**
 * The size the video panel opens at for a video of [aspectRatio] (width / height):
 * [SpatialVideoPanelWidth] wide, or [maxWidth] if that is narrower, unless that
 * would make it taller than [SpatialVideoPanelMaxHeight]. [maxWidth] is held to
 * [SpatialVideoPanelMinWidth] at least. A ratio that isn't a positive number (no
 * video size reported yet) falls back to 16:9, the shape of the app's streams.
 */
internal fun spatialVideoPanelSize(
    aspectRatio: Float,
    maxWidth: Dp = SpatialVideoPanelWidth,
): Pair<Dp, Dp> {
    val ratio = if (aspectRatio.isFinite() && aspectRatio > 0f) aspectRatio else 16f / 9f
    val width = minOf(SpatialVideoPanelWidth, maxOf(maxWidth, SpatialVideoPanelMinWidth))
    val heightAtFullWidth = width / ratio
    return if (heightAtFullWidth <= SpatialVideoPanelMaxHeight) {
        width to heightAtFullWidth
    } else {
        SpatialVideoPanelMaxHeight * ratio to SpatialVideoPanelMaxHeight
    }
}

/**
 * Width of the content box Android XR recommends for Full Space, sized to the
 * viewer's primary field of view; null without an XR session. A Subspace holds its
 * content to this box, so a row of panels wider than it squeezes the last panel.
 */
@Composable
private fun recommendedContentWidth(): Dp? {
    val session = LocalSession.current ?: return null
    val density = LocalDensity.current
    return remember(session, density) {
        val box = session.scene.activitySpace.recommendedContentBoxInFullSpace
        val widthPx = session.scene.virtualPixelDensity.convertMetersToPixels(box.max.x - box.min.x)
        with(density) { widthPx.toDp() }
    }
}

/**
 * Takes the content of a SpatialPanel or an Orbiter out of its window when whoever
 * remembered this host leaves the composition.
 *
 * Both draw into a window of their own, and androidx.xr.compose (1.0.0-rc01 to
 * 1.1.0-alpha01) leaves releasing that window to the garbage collector. It also
 * never disposes a panel's content when the panel goes; that waits for the window
 * to be released. An Orbiter declared in the panel's content therefore never learns
 * that it is gone. Its own window, still attached, keeps the Orbiter reachable from
 * the activity's lifecycle, and the Orbiter keeps the panel. Neither was ever
 * collected, so every player closed in Full Space left two windows behind, with
 * their content still running.
 *
 * Removing the content's view disposes its composition on the spot and leaves nothing
 * holding the window, so the next garbage collection releases it. Calling
 * disposeComposition() alone is not enough: a view that is still attached composes
 * its content again at the next layout.
 */
internal class SpatialContentHost : RememberObserver {
    private var contentView: AbstractComposeView? = null

    /** Call inside the panel's or Orbiter's content. */
    @Composable
    fun Attach() {
        val view = LocalView.current
        SideEffect { contentView = view.parent as? AbstractComposeView }
    }

    override fun onRemembered() = Unit

    override fun onForgotten() = release()

    override fun onAbandoned() = release()

    private fun release() {
        val view = contentView ?: return
        contentView = null
        (view.parent as? ViewGroup)?.removeView(view)
        view.disposeComposition()
    }
}

/**
 * A SpatialPanel that lets go of its window when it leaves the composition; see
 * [SpatialContentHost]. Use it instead of SpatialPanel.
 */
@Composable
@SubspaceComposable
private fun ReleasingSpatialPanel(
    modifier: SubspaceModifier,
    content: @Composable () -> Unit,
) {
    val host = remember { SpatialContentHost() }
    SpatialPanel(modifier = modifier) {
        host.Attach()
        content()
    }
}

/**
 * An Orbiter that lets go of its window when it leaves the composition; see
 * [SpatialContentHost]. Use it instead of Orbiter.
 */
@Composable
private fun ReleasingOrbiter(
    position: OrbiterPosition,
    content: @Composable () -> Unit,
) {
    val host = remember { SpatialContentHost() }
    Orbiter(position = position) {
        host.Attach()
        content()
    }
}

/**
 * The player in Android XR's Full Space: [video] in a movable, resizable
 * SpatialPanel, [controls] in an Orbiter anchored under that panel, and, while
 * captions are on, [captions] in a panel of their own beside the video.
 *
 * Unlike the flat layout, nothing is drawn over the picture, so the controls stay
 * up instead of hiding after a few seconds, and the captions don't make way for
 * them.
 */
@Composable
internal fun SpatialPlayerLayout(
    videoAspectRatio: Float,
    video: @Composable () -> Unit,
    controls: @Composable () -> Unit,
    captions: (@Composable () -> Unit)?,
) {
    // With captions on, the video panel narrows so that it and the caption panel
    // both fit in the recommended box. Otherwise the caption panel got only what the
    // video left: 104 dp of the emulator's 1384 dp box.
    val contentWidth = recommendedContentWidth()
    val maxVideoWidth = if (captions != null && contentWidth != null) {
        contentWidth - SpatialCaptionPanelWidth
    } else {
        SpatialVideoPanelWidth
    }
    val (panelWidth, panelHeight) = spatialVideoPanelSize(videoAspectRatio, maxVideoWidth)
    Subspace {
        SpatialRow {
            ReleasingSpatialPanel(
                modifier = SubspaceModifier
                    .width(panelWidth)
                    .height(panelHeight)
                    .movable()
                    .resizable(),
            ) {
                video()
                // Declared inside the panel's content, so it anchors to this panel
                // and moves with it.
                ReleasingOrbiter(
                    position = OrbiterPosition.BottomCenter(
                        verticalEdgeAlignment = OrbiterPosition.EdgeAlignment.Outside,
                        // Spatial y points up, so the gap below the panel is negative. z
                        // restores the default elevation, which any offset replaces.
                        offset = DpVolumeOffset(
                            y = -SpatialControlsGap,
                            z = OrbiterDefaults.Elevation,
                        ),
                    ),
                ) {
                    SpatialControlsSurface(controls)
                }
            }
            if (captions != null) {
                ReleasingSpatialPanel(
                    modifier = SubspaceModifier
                        .width(SpatialCaptionPanelWidth)
                        .height(panelHeight)
                        .movable(),
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize().background(Color.Black),
                        // Newest lines at the bottom, as in the flat overlay.
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        captions()
                    }
                }
            }
        }
    }
}

/**
 * What the controls Orbiter holds: [controls] on a rounded dark surface, at least
 * [SpatialControlsMinHeight] tall and taller if they need it, as with large text. At a
 * fixed 168 dp the bottom bar covered part of the top one and dimmed Close.
 */
@Composable
internal fun SpatialControlsSurface(controls: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            // The Orbiter measures its content against the panel's current size, so this
            // follows the panel as the viewer resizes it. A fixed width stayed at the
            // opening width when the panel grew.
            .fillMaxWidth()
            .heightIn(min = SpatialControlsMinHeight)
            .clip(RoundedCornerShape(24.dp))
            .background(Color.Black.copy(alpha = 0.7f)),
        propagateMinConstraints = true,
    ) {
        controls()
    }
}

/**
 * Moves the app between Android XR's Home Space (a flat window among others) and
 * Full Space (the app alone, with spatial panels). Draws nothing where there is
 * no XR session, which is every phone and tablet.
 */
@Composable
internal fun XrSpaceToggle() {
    val session = LocalSession.current ?: return
    val inFullSpace = LocalSpatialCapabilities.current.isSpatialUiEnabled
    TextButton(
        onClick = {
            if (inFullSpace) session.scene.requestHomeSpace() else session.scene.requestFullSpace()
        },
    ) {
        Text(if (inFullSpace) "Home Space" else "Full Space", color = Color.White)
    }
}
