package com.xlythe.camera.compose.photo

import androidx.compose.ui.geometry.Offset
import com.xlythe.camera.compose.MediaOrientation

/** Whether a picture stored this way shows with its width and height swapped. */
internal val MediaOrientation.swapsSides: Boolean
    get() = rotationDegrees % 180 != 0

/**
 * Where a point of the stored picture is in the picture shown upright, both as a share of each
 * side.
 */
internal fun MediaOrientation.toUpright(u: Float, v: Float): Offset = when (this) {
    MediaOrientation.NORMAL -> Offset(u, v)
    MediaOrientation.FLIP_HORIZONTAL -> Offset(1 - u, v)
    MediaOrientation.ROTATE_180 -> Offset(1 - u, 1 - v)
    MediaOrientation.FLIP_VERTICAL -> Offset(u, 1 - v)
    MediaOrientation.TRANSPOSE -> Offset(v, u)
    MediaOrientation.ROTATE_90 -> Offset(1 - v, u)
    MediaOrientation.TRANSVERSE -> Offset(1 - v, 1 - u)
    MediaOrientation.ROTATE_270 -> Offset(v, 1 - u)
}

/**
 * Where a point of the picture shown upright is in the stored picture, both as a share of each
 * side.
 */
internal fun MediaOrientation.toStored(u: Float, v: Float): Offset = when (this) {
    MediaOrientation.NORMAL -> Offset(u, v)
    MediaOrientation.FLIP_HORIZONTAL -> Offset(1 - u, v)
    MediaOrientation.ROTATE_180 -> Offset(1 - u, 1 - v)
    MediaOrientation.FLIP_VERTICAL -> Offset(u, 1 - v)
    MediaOrientation.TRANSPOSE -> Offset(v, u)
    MediaOrientation.ROTATE_90 -> Offset(v, 1 - u)
    MediaOrientation.TRANSVERSE -> Offset(1 - v, 1 - u)
    MediaOrientation.ROTATE_270 -> Offset(1 - v, u)
}
