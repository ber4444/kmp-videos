package com.livingpresence.inner.circle.squared

import androidx.compose.ui.geometry.Offset

/** The web scrub preview's size in CSS pixels, its border included. */
internal const val SCRUB_PREVIEW_WIDTH_CSS = 144f
internal const val SCRUB_PREVIEW_HEIGHT_CSS = 84f

/** Room between the preview and the controls under it, and at the sides of the page. */
private const val MARGIN_CSS = 8f

/**
 * Where the web player puts the top left corner of its scrub preview, in CSS pixels: centred
 * on the slider's thumb, just above the controls, and never past the sides of the page.
 *
 * The preview is an HTML image over the Compose canvas. Compose measures in window pixels,
 * and unconverted the image lay below the page at a pixel ratio of 2.
 *
 * Kept in `commonMain` so it is tested on every target.
 *
 * @param thumbCenterPx the middle of the slider's thumb, in window pixels.
 * @param controlsTopPx the top of the bottom controls, in window pixels.
 * @param windowWidthPx the page's width, in window pixels.
 * @param density window pixels per CSS pixel.
 */
internal fun scrubPreviewOffset(
    thumbCenterPx: Float,
    controlsTopPx: Float,
    windowWidthPx: Float,
    density: Float,
): Offset {
    val rightmost = windowWidthPx / density - SCRUB_PREVIEW_WIDTH_CSS - MARGIN_CSS
    return Offset(
        x = (thumbCenterPx / density - SCRUB_PREVIEW_WIDTH_CSS / 2)
            .coerceIn(MARGIN_CSS, rightmost.coerceAtLeast(MARGIN_CSS)),
        y = controlsTopPx / density - SCRUB_PREVIEW_HEIGHT_CSS - MARGIN_CSS,
    )
}
