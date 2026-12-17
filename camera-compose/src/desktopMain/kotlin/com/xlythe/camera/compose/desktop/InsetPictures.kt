package com.xlythe.camera.compose.desktop

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asComposeImageBitmap
import com.xlythe.camera.compose.CameraOverlay
import com.xlythe.camera.compose.media.PreparedOverlay
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Image
import org.jetbrains.skia.Matrix33
import org.jetbrains.skia.Paint
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A second camera's latest picture, read from its frames as they come, and drawn into the open
 * camera's frames as an overlay of the session's inset: its own colours, as its preview shows it,
 * mirrored where that is, cut to the inset's shape about its middle. Read at most
 * [READS_PER_SECOND] times a second and at most [MAX_SIDE] pixels on its longer side, as
 * camera-view reads its inset: an inset is a part of the frame, and each read costs a copy.
 */
internal class InsetPictures(
    /** Where the inset goes, as fractions of what the viewfinder shows. */
    val bounds: Rect,
    /** Whether the second camera's preview is mirrored, so its picture is too. */
    private val mirrored: Boolean,
) {
    /** The latest picture read, or null before the first. */
    @Volatile
    private var latest: Bitmap? = null

    /** When the latest picture was read, on the system's monotonic clock. */
    @Volatile
    private var readAt = 0L

    /** The overlay last made, for the picture and shape it was made of. */
    @Volatile
    private var made: Triple<Bitmap, Float, PreparedOverlay>? = null

    /** Reads [image], a second camera's frame, where it's time for another read. Any thread. */
    fun offer(image: Image) {
        val now = System.nanoTime()
        if (now - readAt < NANOS_PER_SECOND / READS_PER_SECOND) return
        readAt = now
        val scale = min(1f, MAX_SIDE.toFloat() / max(image.width, image.height))
        val width = max(1, (image.width * scale).roundToInt())
        val height = max(1, (image.height * scale).roundToInt())
        val bitmap = Bitmap().apply { allocN32Pixels(width, height, opaque = true) }
        Canvas(bitmap).use { canvas ->
            if (mirrored) canvas.concat(Matrix33.makeScale(-1f, 1f)).translate(-width.toFloat(), 0f)
            canvas.scale(scale, scale)
            canvas.drawImage(image, 0f, 0f, Paint())
        }
        bitmap.setImmutable()
        latest = bitmap
    }

    /**
     * The overlay that draws the latest picture into a frame whose shown part, the inset's
     * bounds measured against it, is [shownWidth] by [shownHeight] pixels; or null before the
     * second camera's first frame. Any thread.
     */
    fun overlay(shownWidth: Float, shownHeight: Float): PreparedOverlay? {
        val picture = latest ?: return null
        val shape = bounds.width * shownWidth / (bounds.height * shownHeight)
        made?.let { (from, madeShape, overlay) -> if (from === picture && madeShape == shape) return overlay }
        // Fills the inset, cutting the picture's longer side about its middle.
        val pictureShape = picture.width / picture.height.toFloat()
        val cropWidth = if (pictureShape > shape) picture.height * shape else picture.width.toFloat()
        val cropHeight = if (pictureShape > shape) picture.height.toFloat() else picture.width / shape
        val width = max(1, cropWidth.roundToInt())
        val height = max(1, cropHeight.roundToInt())
        val cropped = Bitmap().apply { allocN32Pixels(width, height, opaque = true) }
        Canvas(cropped).use { canvas ->
            canvas.translate(-(picture.width - cropWidth) / 2f, -(picture.height - cropHeight) / 2f)
            Image.makeFromBitmap(picture).use { canvas.drawImage(it, 0f, 0f, Paint()) }
        }
        val overlay = PreparedOverlay(CameraOverlay(cropped.asComposeImageBitmap(), bounds))
        made = Triple(picture, shape, overlay)
        return overlay
    }

    private companion object {
        /** How many times a second the second camera's picture is read. */
        const val READS_PER_SECOND = 15

        /** The longest side the picture is read at, in pixels. */
        const val MAX_SIDE = 480

        /** Nanoseconds in a second. */
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}
