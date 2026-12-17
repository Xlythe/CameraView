package com.xlythe.camera.compose.media

import androidx.compose.ui.geometry.Rect
import com.xlythe.camera.compose.Affine
import com.xlythe.camera.compose.CameraBackground
import com.xlythe.camera.compose.CameraOverlay
import com.xlythe.camera.compose.FrameMatte
import com.xlythe.camera.compose.LookTable
import com.xlythe.camera.compose.backgroundBounds
import com.xlythe.camera.compose.overlayPlacement
import java.nio.ByteBuffer
import java.util.stream.IntStream
import kotlin.math.roundToInt

/**
 * A [CameraBackground] ready to draw behind the people in BGRA frames on the CPU, across every
 * core: each pixel the camera's where the matte is sure of a person, the background's where it's
 * sure there's none, and between the two by how sure it is, as [com.xlythe.camera.compose.behindPerson]
 * mixes one. A picture is placed once for each frame size and place, and kept; a look is baked
 * once.
 */
internal class PreparedBackground(
    /** The background. */
    val background: CameraBackground,
) {
    /** The colour, 0xRRGGBB, or null where it's a picture or a look. */
    private val rgb = background.rgb

    /** The look the camera's own background is drawn through, baked, where it's a look that grades. */
    private val own: FrameGrade? = background.look?.let { LookTable.of(it) }?.let(::FrameGrade)

    /** The picture laid over black where it lands on a frame, as last worked out, or null. */
    @Volatile
    private var backdrop: Backdrop? = null

    /** Each core's row of the frame's bytes. */
    private val rows = ThreadLocal<ByteArray>()

    /** Each core's row of the background's bytes. */
    private val unders = ThreadLocal<ByteArray>()

    /**
     * Draws [height] rows of [width] BGRA pixels, [stride] bytes apart, from [source] into
     * [target], which may be the same, with this behind the people [matte] finds; or copies them
     * as they are where there's no matte yet, so a person is never lost behind a background
     * before the segmenter has seen them. [visibleFrame] is the part of the frame the viewfinder
     * shows, in fractions of it, and [mirrored] whether the preview is mirrored, which place a
     * picture as the viewfinder shows it. Any thread.
     */
    fun draw(
        source: ByteBuffer,
        target: ByteBuffer,
        stride: Int,
        width: Int,
        height: Int,
        matte: FrameMatte?,
        visibleFrame: Rect?,
        mirrored: Boolean,
    ) {
        val length = width * FrameGrade.BYTES_PER_PIXEL
        if (matte == null) {
            if (source !== target) for (y in 0 until height) target.put(y * stride, source, y * stride, length)
            return
        }
        val picture = background.image?.let { backdropFor(width, height, visibleFrame, mirrored) }
        val bands = minOf(height, BANDS_PER_CORE * Runtime.getRuntime().availableProcessors())
        IntStream.range(0, bands).parallel().forEach { band ->
            val row = rows.get()?.takeIf { it.size >= length } ?: ByteArray(length).also(rows::set)
            val under = unders.get()?.takeIf { it.size >= length } ?: ByteArray(length).also(unders::set)
            for (y in height * band / bands until height * (band + 1) / bands) {
                source.get(y * stride, row, 0, length)
                when {
                    rgb != null -> fill(under, width, rgb)
                    picture != null -> picture.get(y * length, under, 0, length)
                    else -> {
                        System.arraycopy(row, 0, under, 0, length)
                        own?.gradeRow(under, width)
                    }
                }
                mix(row, under, width, matte, (y + 0.5f) / height)
                target.put(y * stride, row, 0, length)
            }
        }
    }

    /** The picture over black where it lands on a [width] x [height] frame, worked out where it's new. */
    private fun backdropFor(width: Int, height: Int, visibleFrame: Rect?, mirrored: Boolean): ByteBuffer {
        backdrop?.takeIf { it.isFor(width, height, visibleFrame, mirrored) }?.let { return it.pixels }
        val image = background.image!!
        val visible = visibleFrame ?: Rect(0f, 0f, 1f, 1f)
        val bounds = backgroundBounds(image.width, image.height, visible.width * width, visible.height * height)
        // Placed as an overlay is, on black, which is what a picture drawn opaque shows through.
        val placement = overlayPlacement(bounds, visibleFrame, 0, mirrored)
            .then(Affine(width.toDouble(), 0.0, 0.0, height.toDouble(), 0.0, 0.0))
        val pixels = ByteBuffer.allocateDirect(width * height * FrameGrade.BYTES_PER_PIXEL)
        val opaque = ByteArray(width * FrameGrade.BYTES_PER_PIXEL)
        fill(opaque, width, 0)
        for (y in 0 until height) pixels.put(y * opaque.size, opaque, 0, opaque.size)
        PreparedOverlay(CameraOverlay(image, bounds)).draw(
            pixels, width * FrameGrade.BYTES_PER_PIXEL, width, height, placement)
        backdrop = Backdrop(width, height, visibleFrame, mirrored, pixels)
        return pixels
    }

    /** The picture where it lands on a frame, and the frame and place it's for. */
    private class Backdrop(
        /** The frame's width. */
        val width: Int,
        /** The frame's height. */
        val height: Int,
        /** The part of the frame shown. */
        val visibleFrame: Rect?,
        /** Whether the preview is mirrored. */
        val mirrored: Boolean,
        /** The frame's BGRA pixels, rows packed. */
        val pixels: ByteBuffer,
    ) {
        /** Whether it's for a [width] x [height] frame shown as [visibleFrame] and [mirrored] say. */
        fun isFor(width: Int, height: Int, visibleFrame: Rect?, mirrored: Boolean): Boolean =
            width == this.width && height == this.height && visibleFrame == this.visibleFrame &&
                mirrored == this.mirrored
    }

    private companion object {
        /** Bands of rows for each core, so a core that's busy elsewhere holds up only a few. */
        const val BANDS_PER_CORE = 4

        /** [width] BGRA pixels of [row] as the opaque colour [rgb], 0xRRGGBB. */
        fun fill(row: ByteArray, width: Int, rgb: Int) {
            val blue = (rgb and 0xFF).toByte()
            val green = (rgb shr 8 and 0xFF).toByte()
            val red = (rgb shr 16 and 0xFF).toByte()
            for (x in 0 until width) {
                val at = x * FrameGrade.BYTES_PER_PIXEL
                row[at] = blue
                row[at + 1] = green
                row[at + 2] = red
                row[at + 3] = -1
            }
        }

        /**
         * Each of the [width] BGRA pixels of [row], the camera's, mixed with [under]'s by how
         * sure [matte] is of a person there, on the row [y] of the way down the frame. Alpha is
         * the camera's.
         */
        fun mix(row: ByteArray, under: ByteArray, width: Int, matte: FrameMatte, y: Float) {
            for (x in 0 until width) {
                val person = matte.at((x + 0.5f) / width, y).coerceIn(0f, 1f)
                val at = x * FrameGrade.BYTES_PER_PIXEL
                for (channel in 0 until 3) {
                    val camera = row[at + channel].toInt() and 0xFF
                    val behind = under[at + channel].toInt() and 0xFF
                    row[at + channel] = (behind + (camera - behind) * person).roundToInt().toByte()
                }
            }
        }
    }
}
