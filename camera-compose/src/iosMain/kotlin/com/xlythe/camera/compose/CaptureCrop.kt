package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** A region of a picture or frame, in whole pixels from its top left. */
internal data class PixelRect(
    /** Its left edge. */
    val x: Int,
    /** Its top edge. */
    val y: Int,
    /** Its width. */
    val width: Int,
    /** Its height. */
    val height: Int,
)

/**
 * [frame], a region in frame coordinates from (0, 0) at the top left to (1, 1) at the bottom
 * right, in whole pixels of a [width] x [height] image: grown out to whole pixels, and to even
 * ones where [even] says, as 4:2:0 video's chroma needs. Null where it's the whole image, or
 * holds no pixel of it.
 */
internal fun pixelRect(frame: Rect, width: Int, height: Int, even: Boolean): PixelRect? {
    val step = if (even) 2 else 1
    // A hair inside each edge first, so a float's rounding never grows it by a pixel.
    var left = floor(max(frame.left, 0f) * width.toDouble() + EDGE).toInt()
    var top = floor(max(frame.top, 0f) * height.toDouble() + EDGE).toInt()
    var right = ceil(min(frame.right, 1f) * width.toDouble() - EDGE).toInt()
    var bottom = ceil(min(frame.bottom, 1f) * height.toDouble() - EDGE).toInt()
    left -= left % step
    top -= top % step
    right = min(right + (step - right % step) % step, width - width % step)
    bottom = min(bottom + (step - bottom % step) % step, height - height % step)
    if (right <= left || bottom <= top) return null
    if (left == 0 && top == 0 && right >= width - width % step && bottom >= height - height % step) {
        return null
    }
    return PixelRect(left, top, right - left, bottom - top)
}

/** How far inside a pixel's edge a crop's edge may fall and still be on it, in pixels. */
private const val EDGE = 1e-3
