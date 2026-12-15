package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Draws a picture with its edits, the one way both the preview and an export made here draw it,
 * and as camera-view's editor draws one on Android: bilinear filtering, the colour matrix on the
 * picture, then the overlay, filtered or not.
 */
internal object PictureRenderer {
    /**
     * Draws [stored], whose pixels turn upright as [orientation] says, with [edits], onto [canvas],
     * the edited picture's pixels mapped by [outputToCanvas]. [stored] may be a smaller decode of
     * the picture: every edit is a fraction of it, so only the scale differs.
     */
    fun draw(
        canvas: Canvas,
        stored: ImageBitmap,
        orientation: MediaOrientation,
        edits: PictureEdits,
        outputToCanvas: Matrix3,
    ) {
        val geometry = EditGeometry(stored.width, stored.height, orientation, edits)
        val filter = edits.drawnColorMatrix?.let { ColorFilter.colorMatrix(it) }

        canvas.save()
        canvas.concat(geometry.storedToOutput.then(outputToCanvas).toCompose())
        canvas.drawImage(stored, Offset.Zero, paint(filter))
        canvas.restore()

        val overlay = edits.overlay ?: return
        canvas.save()
        canvas.concat(geometry.uprightToOutput.then(outputToCanvas).toCompose())
        canvas.drawImageRect(
            overlay,
            srcOffset = IntOffset.Zero,
            srcSize = IntSize(overlay.width, overlay.height),
            dstOffset = IntOffset.Zero,
            dstSize = IntSize(geometry.uprightWidth, geometry.uprightHeight),
            paint = paint(if (edits.overlayFiltered) filter else null),
        )
        canvas.restore()
    }

    /**
     * [stored] edited, at [scale] of its resolution: a new picture, white beneath where [opaque],
     * as a format with no transparency is written.
     */
    fun render(
        stored: ImageBitmap,
        orientation: MediaOrientation,
        edits: PictureEdits,
        opaque: Boolean,
        scale: Float = 1f,
    ): ImageBitmap {
        val size = outputSize(IntSize(stored.width, stored.height), orientation, edits, scale)
        val output = ImageBitmap(size.width, size.height, ImageBitmapConfig.Argb8888)
        val canvas = Canvas(output)
        if (opaque) {
            canvas.drawRect(Rect(0f, 0f, size.width.toFloat(), size.height.toFloat()), Paint().apply { color = Color.White })
        }
        val geometry = EditGeometry(stored.width, stored.height, orientation, edits)
        draw(
            canvas, stored, orientation, edits,
            Matrix3.scale(size.width / geometry.outputWidth.toDouble(), size.height / geometry.outputHeight.toDouble()),
        )
        return output
    }

    /** [image] drawn at [size], smoothly, as a thumbnail is made. */
    fun scaled(image: ImageBitmap, size: IntSize): ImageBitmap {
        val output = ImageBitmap(size.width, size.height, ImageBitmapConfig.Argb8888)
        Canvas(output).drawImageRect(
            image,
            srcOffset = IntOffset.Zero,
            srcSize = IntSize(image.width, image.height),
            dstOffset = IntOffset.Zero,
            dstSize = size,
            paint = Paint().apply { filterQuality = FilterQuality.Medium },
        )
        return output
    }

    /**
     * The size of a thumbnail of a picture of [picture] size whose longer side is [longer], or
     * the picture's own where that's smaller.
     */
    fun thumbnailSize(picture: IntSize, longer: Int): IntSize {
        val scale = min(1f, longer / max(picture.width, picture.height).toFloat())
        return IntSize(max(1, (picture.width * scale).roundToInt()), max(1, (picture.height * scale).roundToInt()))
    }

    /** The edited picture's size, for a stored picture of [stored] size, at [scale] of it. */
    fun outputSize(stored: IntSize, orientation: MediaOrientation, edits: PictureEdits, scale: Float = 1f): IntSize {
        val geometry = EditGeometry(stored.width, stored.height, orientation, edits)
        return IntSize(
            max(1, (geometry.outputWidth * scale).roundToInt()),
            max(1, (geometry.outputHeight * scale).roundToInt()),
        )
    }

    /** Bilinear filtering, as Android's FILTER_BITMAP_FLAG asks, with [filter]. */
    private fun paint(filter: ColorFilter?) = Paint().apply {
        isAntiAlias = true
        filterQuality = FilterQuality.Low
        colorFilter = filter
    }
}
