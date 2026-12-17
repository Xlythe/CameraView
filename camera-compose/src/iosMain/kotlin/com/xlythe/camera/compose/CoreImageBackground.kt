package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import com.xlythe.camera.compose.photo.ArgbPicture
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.CoreGraphics.CGAffineTransform
import platform.CoreGraphics.CGAffineTransformMake
import platform.CoreGraphics.CGAffineTransformMakeScale
import platform.CoreGraphics.CGRectApplyAffineTransform
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.CoreImage.CIColor
import platform.CoreImage.CIContext
import platform.CoreImage.CIFilter
import platform.CoreImage.CIImage
import platform.CoreImage.filterWithName
import platform.CoreImage.kCIFormatBGRA8
import platform.CoreImage.kCIFormatL8
import platform.CoreImage.kCIInputImageKey
import platform.Foundation.NSData
import platform.Foundation.NSNumber
import platform.Foundation.dataWithBytes

/**
 * A [CameraBackground] as Core Image draws it behind the people: one colour, the picture, or the
 * camera's own frame through the background's look, mixed with the camera's frame by the matte,
 * which Core Image reads between its cells, as every platform's renderer mixes them.
 */
@OptIn(ExperimentalForeignApi::class)
internal class CoreImageBackground(
    /** The background. */
    val background: CameraBackground,
    /** Finds the people in the stream's frames. Closed with the camera's effects by its owner. */
    val mattes: FrameMattes,
    /** Makes a segmenter for a picture of its own, or null where there's none. */
    private val stillEngines: () -> MatteEngine?,
) {
    /** The picture, drawn opaque, its top row at the top, or null where it's no picture. */
    private val picture: CIImage? = background.opaquePixels()?.let { pixels ->
        val bgra = pixels.premultipliedBgra()
        val data = bgra.usePinned { NSData.dataWithBytes(it.addressOf(0), bgra.size.toULong()) }
        CIImage.imageWithBitmapData(
            data, (pixels.width * 4).toULong(), CGSizeMake(pixels.width.toDouble(), pixels.height.toDouble()),
            kCIFormatBGRA8, null)
    }

    /** The look the camera's own background is drawn through, as a CIColorCube's data, or null. */
    private val cube: NSData? = background.look?.let { LookTable.of(it) }?.let(CoreImageEffects::cubeOf)

    /**
     * [image], [width] x [height] pixels from the origin, with this behind the people [matte]
     * finds, its cells stretched over the image as [toImage] maps them, from the matte's own
     * cells to the image's pixels; or [image] as it is where there's no matte yet, so a person
     * is never lost behind a background the segmenter hasn't seen past. The picture goes on a
     * picture that shows [visible] of the image, in fractions of it, or all of it for null, and
     * that's seen turned [rotationDegrees] clockwise and then mirrored where [mirrored] says.
     * Null where Core Image can't.
     */
    fun behind(
        image: CIImage,
        width: Int,
        height: Int,
        matte: FrameMatte?,
        toImage: CValue<CGAffineTransform>,
        visible: Rect?,
        rotationDegrees: Int,
        mirrored: Boolean,
    ): CIImage? {
        if (matte == null) return image
        val extent = CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble())
        val under = underneath(image, width, height, visible, rotationDegrees, mirrored)?.imageByCroppingToRect(extent)
            ?: return null
        val mask = maskOf(matte).imageByClampingToExtent().imageByApplyingTransform(toImage).imageByCroppingToRect(extent)
        val blend = CIFilter.filterWithName(
            "CIBlendWithMask",
            mapOf<Any?, Any?>(
                kCIInputImageKey to image,
                "inputBackgroundImage" to under,
                "inputMaskImage" to mask,
            ),
        ) ?: return null
        return blend.outputImage
    }

    /**
     * The matte of [picture], a still as it's stored, which [rotationDegrees] and [mirrored]
     * turn to be seen, found on a copy of it no more than [STILL_SIDE] across, in its stored
     * coordinates; null where there's no segmenter or Core Image can't read it.
     */
    fun matteOfStill(
        context: CIContext,
        picture: CIImage,
        width: Int,
        height: Int,
        rotationDegrees: Int,
        mirrored: Boolean,
    ): FrameMatte? {
        val engine = stillEngines() ?: return null
        try {
            val scale = minOf(1.0, STILL_SIDE / maxOf(width, height).toDouble())
            val smallWidth = maxOf(1, (width * scale).toInt())
            val smallHeight = maxOf(1, (height * scale).toInt())
            val bytes = ByteArray(smallWidth * smallHeight * 4)
            val small = picture.imageByApplyingTransform(
                CGAffineTransformMakeScale(smallWidth / width.toDouble(), smallHeight / height.toDouble()))
            bytes.usePinned {
                context.render(
                    small, it.addressOf(0), (smallWidth * 4).toLong(),
                    CGRectMake(0.0, 0.0, smallWidth.toDouble(), smallHeight.toDouble()), kCIFormatBGRA8, null)
            }
            val stored = smallArgbOfBgra(smallWidth, smallHeight, smallWidth * 4, STILL_SIDE.toInt()) { bytes[it] }
            val orientation = MediaOrientation.entries.first {
                it.rotationDegrees == within360(rotationDegrees) && it.isMirrored == mirrored
            }
            return stillMatte(engine, stored, orientation)
        } finally {
            engine.close()
        }
    }

    /** What goes behind the people on [image]: the colour, the picture placed, or [image] through the look. */
    private fun underneath(
        image: CIImage,
        width: Int,
        height: Int,
        visible: Rect?,
        rotationDegrees: Int,
        mirrored: Boolean,
    ): CIImage? {
        val rgb = background.rgb
        if (rgb != null) {
            return CIImage.imageWithColor(
                CIColor.colorWithRed((rgb shr 16 and 0xFF) / 255.0, (rgb shr 8 and 0xFF) / 255.0, (rgb and 0xFF) / 255.0))
        }
        val picture = picture
        if (picture != null) {
            val image = background.image!!
            val shown = visible ?: Rect(0f, 0f, 1f, 1f)
            val turned = within360(rotationDegrees) % 180 != 0
            val (shownWidth, shownHeight) = if (turned) height to width else width to height
            val bounds = backgroundBounds(
                image.width, image.height, shown.width * shownWidth, shown.height * shownHeight)
            val placement = overlayPlacement(bounds, visible, rotationDegrees, mirrored)
            val toUnit = Affine(1.0 / image.width, 0.0, 0.0, -1.0 / image.height, 0.0, 1.0)
            val toPixels = Affine(width.toDouble(), 0.0, 0.0, -height.toDouble(), 0.0, height.toDouble())
            val whole = toUnit.then(placement).then(toPixels)
            val transform = CGAffineTransformMake(whole.a, whole.b, whole.c, whole.d, whole.tx, whole.ty)
            return picture.imageByClampingToExtent().imageByApplyingTransform(transform)
        }
        val cube = cube ?: return image
        return CIFilter.filterWithName(
            "CIColorCube",
            mapOf<Any?, Any?>(
                "inputCubeDimension" to NSNumber(int = LookTable.SIZE),
                "inputCubeData" to cube,
                kCIInputImageKey to image,
            ),
        )?.outputImage
    }

    companion object {
        /** The longer side a still is segmented at: more than the segmenters read. */
        private const val STILL_SIDE = 640.0

        /**
         * Maps a matte of [matte]'s cells onto a [width] x [height] frame in Core Image's space,
         * whose y runs up, as both are stored: its top row at the top.
         */
        fun matteToFrame(matte: FrameMatte, width: Int, height: Int): CValue<CGAffineTransform> =
            CGAffineTransformMakeScale(width / matte.width.toDouble(), height / matte.height.toDouble())

        /** [matte]'s cells as a grey image, its top row at the top, white where it's sure of a person. */
        private fun maskOf(matte: FrameMatte): CIImage {
            val grey = ByteArray(matte.width * matte.height) {
                (matte.values[it].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            }
            val data = grey.usePinned { NSData.dataWithBytes(it.addressOf(0), grey.size.toULong()) }
            return CIImage.imageWithBitmapData(
                data, matte.width.toULong(), CGSizeMake(matte.width.toDouble(), matte.height.toDouble()), kCIFormatL8, null)
        }
    }
}

/**
 * A small upright copy of a frame of [width] x [height] in Core Image, turned [turn] degrees
 * clockwise as the preview turns it, for a segmenter, which reads people standing up; null where
 * Core Image can't draw it.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun uprightSmallCopy(context: CIContext, image: CIImage, width: Int, height: Int, turn: Int, side: Int): ArgbPicture? {
    val turned = within360(turn)
    val (uprightWidth, uprightHeight) = if (turned % 180 == 0) width to height else height to width
    val scale = minOf(1.0, side / maxOf(width, height).toDouble())
    val smallWidth = maxOf(1, (uprightWidth * scale).toInt())
    val smallHeight = maxOf(1, (uprightHeight * scale).toInt())
    val upright = image.imageByApplyingTransform(CoreImageEffects.turnTransform(turned, width, height))
        .imageByApplyingTransform(
            CGAffineTransformMakeScale(smallWidth / uprightWidth.toDouble(), smallHeight / uprightHeight.toDouble()))
    val bytes = ByteArray(smallWidth * smallHeight * 4)
    bytes.usePinned {
        context.render(
            upright, it.addressOf(0), (smallWidth * 4).toLong(),
            CGRectMake(0.0, 0.0, smallWidth.toDouble(), smallHeight.toDouble()), kCIFormatBGRA8, null)
    }
    return smallArgbOfBgra(smallWidth, smallHeight, smallWidth * 4, side) { bytes[it] }
}
