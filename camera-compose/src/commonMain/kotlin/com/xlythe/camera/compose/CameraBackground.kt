package com.xlythe.camera.compose

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import kotlin.math.floor

/**
 * What [CameraSession.setBackground] draws behind the people the camera sees, in place of what's
 * really behind them, as a video call's background does: one colour, a picture, or the camera's
 * own background drawn through a [Look], such as grey behind a person in colour.
 *
 * Every platform draws it the same way, into the preview, the pictures and the recordings alike:
 * the platform's person segmenter, as [PersonSegmenter] runs it, says how sure it is of a person
 * at each point, and each point is that much the camera's own and the rest the background. The
 * session's [Look] then grades the whole picture, the background included, and the overlays go
 * on top, as they do without a background.
 */
@Immutable
public class CameraBackground private constructor(
    /** The colour behind the people, or null where it's a picture or a look. */
    internal val color: Color?,
    /** The picture behind the people, or null where it's a colour or a look. */
    internal val image: ImageBitmap?,
    /** The look the camera's own background is drawn through, or null where it's a colour or a picture. */
    internal val look: Look?,
) {
    /** The colour as 0xRRGGBB, opaque whatever the colour's own alpha, or null where it's no colour. */
    internal val rgb: Int? get() = color?.let { it.toArgb() and 0xFFFFFF }

    override fun equals(other: Any?): Boolean =
        other is CameraBackground && other.color == color && other.image == image && other.look == look

    override fun hashCode(): Int = (color.hashCode() * 31 + image.hashCode()) * 31 + look.hashCode()

    override fun toString(): String = when {
        color != null -> "CameraBackground.color($color)"
        image != null -> "CameraBackground.image(${image.width}x${image.height})"
        else -> "CameraBackground.look($look)"
    }

    public companion object {
        /** One colour behind the people, drawn opaque whatever the colour's own alpha. */
        public fun color(color: Color): CameraBackground = CameraBackground(color, null, null)

        /**
         * [image] behind the people, filling the picture the viewfinder shows: as large as it
         * needs to be to cover it, its middle in the middle, and whatever lies past it cut off.
         * It's upright and never mirrored, so text in it reads the right way round with either
         * camera. It's drawn opaque, so its transparent parts are black. Its pixels are read as
         * it's set, so drawing into it afterwards shows only once it's set again.
         */
        public fun image(image: ImageBitmap): CameraBackground {
            require(image.width > 0 && image.height > 0) { "A background picture has pixels" }
            return CameraBackground(null, image, null)
        }

        /**
         * The camera's own background drawn through [look], behind the people as the camera sees
         * them: with a look that takes the colour out, the people stay in colour against grey.
         */
        public fun look(look: Look): CameraBackground = CameraBackground(null, null, look)
    }
}

/**
 * Where a background picture [imageWidth] by [imageHeight] goes on a shown picture [shownWidth]
 * by [shownHeight] across, in fractions of the shown picture, as an overlay's bounds are: as
 * large as it needs to be to cover all of it, its middle in the middle. Every platform places it
 * so, and on the part of the frame the viewfinder shows, so a capture shows it as the preview did.
 */
internal fun backgroundBounds(imageWidth: Int, imageHeight: Int, shownWidth: Float, shownHeight: Float): Rect {
    if (imageWidth <= 0 || imageHeight <= 0 || shownWidth <= 0f || shownHeight <= 0f) return Rect(0f, 0f, 1f, 1f)
    val image = imageWidth / imageHeight.toFloat()
    val shown = shownWidth / shownHeight
    return if (image > shown) {
        // Wider than shown: it's as tall, and runs past both sides.
        val across = image / shown
        Rect((1f - across) / 2f, 0f, (1f + across) / 2f, 1f)
    } else {
        val down = shown / image
        Rect(0f, (1f - down) / 2f, 1f, (1f + down) / 2f)
    }
}

/** The background picture's pixels, read now, made opaque as if laid over black. */
internal fun CameraBackground.opaquePixels(): OverlayPixels? {
    val picture = image ?: return null
    val argb = IntArray(picture.width * picture.height)
    picture.readPixels(argb)
    for (i in argb.indices) {
        val pixel = argb[i]
        val alpha = pixel ushr 24
        if (alpha == 0xFF) continue
        var opaque = 0xFF shl 24
        for (shift in intArrayOf(16, 8, 0)) {
            opaque = opaque or ((((pixel shr shift) and 0xFF) * alpha + 127) / 255 shl shift)
        }
        argb[i] = opaque
    }
    return OverlayPixels(picture.width, picture.height, argb)
}

/**
 * How sure a segmenter is of a person at each point of a frame, as its renderer draws a
 * background with it: [width] columns by [height] rows over the frame's buffer, from 0, the
 * background, to 1, a person, read between its cells as a GPU reads a texture, so its edges are
 * as soft on every platform.
 */
internal class FrameMatte(
    /** When the frame it was made from was taken, in its camera's nanoseconds. */
    val timestampNanos: Long,
    /** Columns. */
    val width: Int,
    /** Rows. */
    val height: Int,
    /** Each cell, row by row. */
    val values: FloatArray,
) {
    init {
        require(width > 0 && height > 0 && values.size == width * height) {
            "A ${width}x$height matte of ${values.size}"
        }
    }

    /** The matte at ([x], [y]), in fractions of the frame, between the four cells around it. */
    fun at(x: Float, y: Float): Float {
        val px = x * width - 0.5f
        val py = y * height - 0.5f
        val x0 = floor(px).toInt()
        val y0 = floor(py).toInt()
        val fx = px - x0
        val fy = py - y0
        val left = x0.coerceIn(0, width - 1)
        val right = (x0 + 1).coerceIn(0, width - 1)
        val top = y0.coerceIn(0, height - 1)
        val bottom = (y0 + 1).coerceIn(0, height - 1)
        val c00 = values[top * width + left]
        val c10 = values[top * width + right]
        val c01 = values[bottom * width + left]
        val c11 = values[bottom * width + right]
        val upper = c00 + (c10 - c00) * fx
        val lower = c01 + (c11 - c01) * fx
        return upper + (lower - upper) * fy
    }

    internal companion object {
        /**
         * The matte of a frame that turns clockwise by [rotationDegrees] to be upright, from
         * [found] over the upright picture, as [PersonMatte.unturned] reads one.
         */
        fun unturned(timestampNanos: Long, found: FoundMatte, rotationDegrees: Int): FrameMatte? {
            if (found.width <= 0 || found.height <= 0) return null
            val matte = PersonMatte.unturned(timestampNanos, found, rotationDegrees)
            val values = FloatArray(matte.width * matte.height)
            for (row in 0 until matte.height) {
                for (column in 0 until matte.width) values[row * matte.width + column] = matte[column, row]
            }
            return FrameMatte(timestampNanos, matte.width, matte.height, values)
        }
    }
}

/**
 * One pixel as every platform's renderer draws a background, the reference each is held to: the
 * camera's colour where the matte is sure of a person, the background's where it's sure there's
 * none, and between the two by how sure it is. Red, green and blue from 0 to 1 in and out.
 */
internal fun behindPerson(camera: FloatArray, background: FloatArray, person: Float): FloatArray {
    val share = person.coerceIn(0f, 1f)
    return FloatArray(3) { background[it] + (camera[it] - background[it]) * share }
}
