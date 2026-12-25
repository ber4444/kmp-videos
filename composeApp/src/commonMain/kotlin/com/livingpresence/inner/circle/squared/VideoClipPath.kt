package com.livingpresence.inner.circle.squared

import androidx.compose.ui.geometry.Rect

/**
 * The CSS `clip-path` that cuts [hole] out of the web player's `<video>`, or `none` without one.
 *
 * On the web the video is an HTML element above the Compose canvas, so it hides whatever the
 * canvas draws there, such as an open menu. A clipped-away area is neither painted nor clickable,
 * so the canvas shows through and gets the clicks. The outline runs around the whole element, then
 * around the hole, and `evenodd` leaves the hole out. The parts of a hole beyond the video's edges
 * have nothing to cut.
 *
 * Kept in `commonMain` so it is tested on every target.
 *
 * @param hole the area to cut away, in window pixels.
 * @param videoTopPx the video's top edge in window pixels. Its left edge is the window's.
 * @param density window pixels per CSS pixel.
 */
internal fun videoClipPath(hole: Rect?, videoTopPx: Float, density: Float): String {
    if (hole == null || hole.isEmpty) return "none"
    val left = "${hole.left / density}px"
    val right = "${hole.right / density}px"
    val top = "${(hole.top - videoTopPx) / density}px"
    val bottom = "${(hole.bottom - videoTopPx) / density}px"
    return "polygon(evenodd, 0 0, 100% 0, 100% 100%, 0 100%, 0 0, " +
        "$left $top, $right $top, $right $bottom, $left $bottom, $left $top)"
}
