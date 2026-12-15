package com.xlythe.camera.compose

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap

/**
 * A picture drawn over what the camera sees, which [CameraSession.setOverlays] draws into the
 * preview, the pictures and the recordings alike, at the same place in each, so a capture shows
 * it where the viewfinder did: a watermark, a frame or a sticker.
 *
 * It's placed on the picture as the viewfinder shows it: upright, mirrored where a front
 * camera's preview is, and cut to the part of the frame the viewfinder shows, which every capture
 * keeps to. So text in an overlay reads the right way round in the preview and in every capture.
 * It's drawn over the look, which doesn't grade it, and analysis never sees it.
 */
@Immutable
public class CameraOverlay(
    /**
     * The picture, drawn with its own transparency. Its pixels are read as it's set, so drawing
     * into it afterwards shows only once it's set again.
     */
    public val image: ImageBitmap,
    /**
     * Where it's drawn, as fractions of the picture the viewfinder shows, from (0, 0) at its top
     * left to (1, 1) at its bottom right, stretched to fill. Whatever lies past them is cut off.
     */
    public val bounds: Rect = Rect(0f, 0f, 1f, 1f),
    /** How opaque it's drawn, from 0 to 1, on top of its own transparency. */
    public val alpha: Float = 1f,
) {
    init {
        require(bounds.isFinite && bounds.width > 0f && bounds.height > 0f) {
            "An overlay's bounds are finite and not empty, not $bounds"
        }
        require(alpha in 0f..1f) { "Alpha is from 0 to 1, not $alpha" }
    }

    override fun equals(other: Any?): Boolean =
        other is CameraOverlay && other.image == image && other.bounds == bounds && other.alpha == alpha

    override fun hashCode(): Int = (image.hashCode() * 31 + bounds.hashCode()) * 31 + alpha.hashCode()

    override fun toString(): String =
        "CameraOverlay(image=${image.width}x${image.height}, bounds=$bounds, alpha=$alpha)"
}

/**
 * An overlay's picture as its pixels, read once: [argb] row by row from the top left, each
 * 0xAARRGGBB with its alpha not multiplied in, as Compose reads an [ImageBitmap].
 */
internal class OverlayPixels(
    /** Pixels across. */
    val width: Int,
    /** Pixels down. */
    val height: Int,
    /** The pixels. */
    val argb: IntArray,
) {
    /** [argb] premultiplied and in the byte order Core Video and GStreamer call BGRA. */
    fun premultipliedBgra(): ByteArray {
        val out = ByteArray(width * height * 4)
        for (i in argb.indices) {
            val pixel = argb[i]
            val alpha = pixel ushr 24
            out[i * 4] = premultiply(pixel and 0xFF, alpha)
            out[i * 4 + 1] = premultiply(pixel shr 8 and 0xFF, alpha)
            out[i * 4 + 2] = premultiply(pixel shr 16 and 0xFF, alpha)
            out[i * 4 + 3] = alpha.toByte()
        }
        return out
    }

    private companion object {
        /** [channel] times [alpha], both from 0 to 255, rounded. */
        fun premultiply(channel: Int, alpha: Int): Byte = ((channel * alpha + 127) / 255).toByte()
    }
}

/** The overlay's picture's pixels, read from it now. */
internal fun CameraOverlay.readPixels(): OverlayPixels {
    val argb = IntArray(image.width * image.height)
    image.readPixels(argb)
    return OverlayPixels(image.width, image.height, argb)
}

/**
 * Where an overlay set at [bounds] lands on a camera's frame that the viewfinder shows turned
 * [rotationDegrees] clockwise, then mirrored left to right where [mirrored] says, cut to
 * [visibleFrame], in frame coordinates, or all of it for null: a map from a point of the overlay's
 * picture, (0, 0) at its top left to (1, 1) at its bottom right, to frame coordinates, from (0, 0)
 * at the top left of the frame as the sensor reads it to (1, 1) at its bottom right. Every capture
 * keeps to the same turn, mirror and cut, so the overlay lands in each where the viewfinder shows
 * it.
 */
internal fun overlayPlacement(
    bounds: Rect,
    visibleFrame: Rect?,
    rotationDegrees: Int,
    mirrored: Boolean,
): Affine {
    // The overlay's picture onto the picture as shown, in fractions of it.
    val onShown = Affine(
        bounds.width.toDouble(), 0.0, 0.0, bounds.height.toDouble(),
        bounds.left.toDouble(), bounds.top.toDouble())
    // Undoes the mirror, which came last.
    val unmirrored = if (mirrored) Affine(-1.0, 0.0, 0.0, 1.0, 1.0, 0.0) else IDENTITY
    // Undoes the turn: a point of the upright picture back on the shown part of the frame, each
    // in fractions of itself.
    val unturned = when (((rotationDegrees % 360) + 360) % 360) {
        90 -> Affine(0.0, -1.0, 1.0, 0.0, 0.0, 1.0)
        180 -> Affine(-1.0, 0.0, 0.0, -1.0, 1.0, 1.0)
        270 -> Affine(0.0, 1.0, -1.0, 0.0, 1.0, 0.0)
        else -> IDENTITY
    }
    // The shown part back on the whole frame.
    val visible = visibleFrame ?: Rect(0f, 0f, 1f, 1f)
    val onFrame = Affine(
        visible.width.toDouble(), 0.0, 0.0, visible.height.toDouble(),
        visible.left.toDouble(), visible.top.toDouble())
    return onShown.then(unmirrored).then(unturned).then(onFrame)
}

/** Leaves every point where it is. */
private val IDENTITY = Affine(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
