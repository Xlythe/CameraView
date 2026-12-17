@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreGraphics.CGAffineTransform
import platform.CoreGraphics.CGAffineTransformConcat
import platform.CoreGraphics.CGAffineTransformMake
import platform.CoreGraphics.CGAffineTransformMakeTranslation
import platform.CoreGraphics.CGColorSpaceCreateWithName
import platform.CoreGraphics.CGColorSpaceGetModel
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGImageGetColorSpace
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGRectApplyAffineTransform
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.CoreGraphics.kCGColorSpaceModelRGB
import platform.CoreGraphics.kCGColorSpaceSRGB
import platform.CoreImage.CIContext
import platform.CoreImage.CIFilter
import platform.CoreImage.CIImage
import platform.CoreImage.createCGImage
import platform.CoreImage.filterWithName
import platform.CoreImage.kCIContextOutputColorSpace
import platform.CoreImage.kCIContextWorkingColorSpace
import platform.CoreImage.kCIFormatBGRA8
import platform.CoreImage.kCIFormatRGBA8
import platform.CoreImage.kCIImageColorSpace
import platform.CoreImage.kCIInputImageKey
import platform.CoreVideo.CVBufferPropagateAttachments
import platform.CoreFoundation.CFStringRef
import platform.CoreVideo.CVPixelBufferPoolCreate
import platform.CoreVideo.CVPixelBufferPoolCreatePixelBuffer
import platform.CoreVideo.CVPixelBufferPoolRef
import platform.CoreVideo.CVPixelBufferPoolRefVar
import platform.CoreVideo.CVPixelBufferPoolRelease
import platform.CoreVideo.kCVPixelBufferHeightKey
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.CoreVideo.kCVPixelBufferWidthKey
import platform.Foundation.NSLock
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetPixelFormatType
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRefVar
import platform.CoreVideo.kCVPixelBufferIOSurfacePropertiesKey
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSNull
import platform.Foundation.NSNumber
import platform.Foundation.dataWithBytes

/**
 * A [Look] and [CameraOverlay]s as Core Image draws them. The look is the shared [LookTable],
 * every colour the look makes, as a CIColorCube of the same size, which Core Image reads between
 * its samples as the table does. The table is read on the colours as they're stored, as
 * camera-view's shader reads them, so Core Image's colour management is off wherever effects are
 * drawn. Each overlay's picture goes over the graded picture, bottom first, where
 * [overlayPlacement] puts it, read between its pixels as a GPU reads a texture. A background goes
 * behind the people first, so the look grades it with the rest, and a second camera's inset goes
 * over the graded picture and under the overlays, as on every platform.
 */
internal class CoreImageEffects private constructor(
    /** The look, or null for none. */
    val look: Look?,
    /**
     * The look's table's samples, red, green, blue and an opaque alpha each, red changing
     * fastest, or null without a look.
     */
    private val cube: NSData?,
    /** The overlays, bottom first. */
    val overlays: List<CameraOverlay>,
    /** Each overlay's picture, premultiplied at its strength, its top row at the top. */
    private val pictures: List<CIImage>,
    /** The background drawn behind the people, or null for none. */
    val background: CoreImageBackground?,
    /** A second camera's latest frame, drawn over the look and under the overlays, or null. */
    private val inset: IosInsetPictures? = null,
) {
    /** These effects with [inset] drawn between the look and the overlays. */
    fun withInset(inset: IosInsetPictures?): CoreImageEffects =
        CoreImageEffects(look, cube, overlays, pictures, background, inset)

    /** [image] graded by the look, [image] itself without one, or null where Core Image can't. */
    fun graded(image: CIImage): CIImage? {
        val cube = cube ?: return image
        val filter = CIFilter.filterWithName(
            "CIColorCube",
            mapOf<Any?, Any?>(
                "inputCubeDimension" to NSNumber(int = LookTable.SIZE),
                "inputCubeData" to cube,
                kCIInputImageKey to image,
            ),
        ) ?: return null
        return filter.outputImage
    }

    /**
     * [image], [width] x [height] pixels from the origin, with each overlay drawn over it where
     * [overlayPlacement] puts it: on a picture that shows [visible] of the frame, in fractions of
     * it, or all of it for null, and that's seen turned [rotationDegrees] clockwise and then
     * mirrored where [mirrored] says.
     */
    fun overlaid(
        image: CIImage,
        width: Int,
        height: Int,
        visible: Rect?,
        rotationDegrees: Int,
        mirrored: Boolean,
    ): CIImage {
        var drawn = image
        val inset = inset
        inset?.latest()?.let { picture ->
            drawn = insetOver(drawn, picture, inset.bounds, width, height, visible, rotationDegrees, mirrored)
        }
        overlays.forEachIndexed { i, overlay ->
            val picture = pictures[i]
            val transform = pictureToImage(
                overlay, overlayPlacement(overlay.bounds, visible, rotationDegrees, mirrored), width, height)
            // Its edge pixels held past its edges, then cut at them, so its edges are as sharp as
            // a texture drawn on a quad.
            val placed = picture.imageByClampingToExtent()
                .imageByApplyingTransform(transform)
                .imageByCroppingToRect(CGRectApplyAffineTransform(picture.extent, transform))
            drawn = placed.imageByCompositingOverImage(drawn)
        }
        return drawn
    }

    /**
     * [source], a frame whose [visible] part the viewfinder shows, in fractions of it, drawn on
     * into a pixel buffer from [pool] of its size, pixel format and colour attachments, so an
     * encoder reads it as it reads the camera's: graded, with the overlays over it as they're
     * seen upright. Null where its format is one Core Image can't draw into. The caller releases
     * it.
     */
    fun drawnPixels(source: CVPixelBufferRef, visible: Rect?, pool: PixelPool): CVPixelBufferRef? {
        val image = imageOf(source) ?: return null
        val width = CVPixelBufferGetWidth(source).toInt()
        val height = CVPixelBufferGetHeight(source).toInt()
        val behind = background?.let { background ->
            val matte = background.mattes.latestFor(width, height)
            val toImage = matte?.let { CoreImageBackground.matteToFrame(it, width, height) }
            if (matte == null || toImage == null) image
            else background.behind(image, width, height, matte, toImage, visible, 0, false) ?: return null
        } ?: image
        val drawn = overlaid(graded(behind) ?: return null, width, height, visible, 0, false)
        val context = context ?: return null
        val target = pool.take(width, height, CVPixelBufferGetPixelFormatType(source)) ?: return null
        // Its colour space and matrix first, which Core Image writes its colours by.
        CVBufferPropagateAttachments(source, target)
        context.render(drawn, target, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), null)
        return target
    }

    /**
     * [source], a camera's frame, graded, turned [turn] degrees clockwise and then mirrored left
     * to right where [mirror] says, with the overlays over it where they land on [visible] of it
     * as it's then seen, into a BGRA pixel buffer from [pool]: the frame as the preview shows it.
     * Null where Core Image can't. The caller releases it.
     */
    fun drawnShown(
        source: CVPixelBufferRef,
        turn: Int,
        mirror: Boolean,
        visible: Rect?,
        pool: PixelPool,
    ): CVPixelBufferRef? {
        val image = imageOf(source) ?: return null
        val width = CVPixelBufferGetWidth(source).toInt()
        val height = CVPixelBufferGetHeight(source).toInt()
        val turned = within360(turn)
        val (shownWidth, shownHeight) = if (turned % 180 == 0) width to height else height to width
        var shown = image.imageByApplyingTransform(turnTransform(turned, width, height))
        if (mirror) shown = shown.imageByApplyingTransform(mirrorTransform(shownWidth))
        val background = background
        val matte = background?.mattes?.latestFor(width, height)
        if (background != null && matte != null) {
            // The matte turned and mirrored with the frame, so it lands on the people as shown.
            var toShown = CGAffineTransformConcat(
                CoreImageBackground.matteToFrame(matte, width, height), turnTransform(turned, width, height))
            if (mirror) toShown = CGAffineTransformConcat(toShown, mirrorTransform(shownWidth))
            shown = background.behind(shown, shownWidth, shownHeight, matte, toShown, visible, 0, false) ?: return null
        }
        shown = overlaid(graded(shown) ?: return null, shownWidth, shownHeight, visible, 0, false)
        val context = context ?: return null
        val target = pool.take(shownWidth, shownHeight, BGRA) ?: return null
        context.render(
            shown, target, CGRectMake(0.0, 0.0, shownWidth.toDouble(), shownHeight.toDouble()), null)
        return target
    }

    /**
     * [image], a picture as it's stored, which its orientation turns [rotationDegrees] clockwise
     * and then mirrors where [mirrored] says to be seen: graded, with the overlays over it as
     * they're seen upright, into a new image of its size, in its colour space where that's RGB
     * and sRGB where it isn't. Null where Core Image can't. The caller releases it.
     */
    fun drawnImage(image: CGImageRef, rotationDegrees: Int, mirrored: Boolean): CGImageRef? {
        val context = context ?: return null
        val source = CIImage.imageWithCGImage(image, mapOf<Any?, Any?>(kCIImageColorSpace to NSNull.`null`()))
        val (width, height) = source.extent.useContents { size.width.toInt() to size.height.toInt() }
        // A picture's people are found in the picture itself, as it was taken.
        val behind = background?.let { background ->
            val matte = background.matteOfStill(context, source, width, height, rotationDegrees, mirrored)
            if (matte == null) {
                source
            } else {
                background.behind(
                    source, width, height, matte, CoreImageBackground.matteToFrame(matte, width, height), null,
                    rotationDegrees, mirrored) ?: return null
            }
        } ?: source
        val drawn = overlaid(graded(behind) ?: return null, width, height, null, rotationDegrees, mirrored)
        val extent = CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble())
        val own = CGImageGetColorSpace(image)
        val space = if (own != null && CGColorSpaceGetModel(own) == kCGColorSpaceModelRGB) {
            null
        } else {
            CGColorSpaceCreateWithName(kCGColorSpaceSRGB)
        }
        try {
            return context.createCGImage(drawn, extent, kCIFormatRGBA8, space ?: own)
        } finally {
            space?.let { CGColorSpaceRelease(it) }
        }
    }

    companion object {
        /** Core Video's BGRA pixel format, which the preview's frames are drawn in. */
        private const val BGRA: UInt = 0x42475241u

        /**
         * The one context every look and overlay draws with, on the device's GPU: without colour
         * management, so they read and write the colours as they're stored. Null where there's no
         * GPU to draw with, as in a simulator run on its own, without the Simulator app's.
         */
        private val context: CIContext? by lazy {
            CIContext.contextWithOptions(
                mapOf<Any?, Any?>(
                    kCIContextWorkingColorSpace to NSNull.`null`(),
                    kCIContextOutputColorSpace to NSNull.`null`(),
                ))
        }

        /** Whether Core Image draws here: on every iPhone and iPad, and in a booted simulator. */
        val available: Boolean
            get() = context != null

        /** Nothing drawn: the frames as they are, turned as the preview shows them. */
        fun plain(): CoreImageEffects = CoreImageEffects(null, null, emptyList(), emptyList(), null)

        /**
         * [look], [overlays] and [background] as Core Image draws them, or null where there's no
         * look or it grades nothing, no overlay and no background. Reads each overlay's picture.
         */
        /** Nothing drawn, for an inset to go on. */
        fun none(): CoreImageEffects = CoreImageEffects(null, null, emptyList(), emptyList(), null)

        fun of(
            look: Look?,
            overlays: List<CameraOverlay> = emptyList(),
            background: CoreImageBackground? = null,
        ): CoreImageEffects? {
            val table = LookTable.of(look)
            if (table == null && overlays.isEmpty() && background == null) return null
            val cube = table?.let { cubeOf(it) }
            return CoreImageEffects(look.takeIf { table != null }, cube, overlays, overlays.map(::pictureOf), background)
        }

        /**
         * Offers [source], a frame the preview shows turned [turn] degrees clockwise, taken at
         * [timestampNanos], to [effects]' background's segmenter, upright and small, where it's
         * free for one.
         */
        fun offerToMattes(effects: CoreImageEffects, source: CVPixelBufferRef, turn: Int, timestampNanos: Long) {
            val mattes = effects.background?.mattes ?: return
            if (!mattes.wantsFrame) return
            val context = context ?: return
            val image = imageOf(source) ?: return
            val width = CVPixelBufferGetWidth(source).toInt()
            val height = CVPixelBufferGetHeight(source).toInt()
            val upright = uprightSmallCopy(context, image, width, height, turn, SEGMENTED_SIDE) ?: return
            mattes.offer(upright, within360(turn), timestampNanos, width, height)
        }

        /** The longer side a frame is copied at for the background's segmenter: more than it reads. */
        private const val SEGMENTED_SIDE = 320

        /** [table]'s samples as a CIColorCube takes them. */
        internal fun cubeOf(table: LookTable): NSData {
            val samples = LookTable.SIZE * LookTable.SIZE * LookTable.SIZE
            val rgba = FloatArray(samples * 4)
            for (sample in 0 until samples) {
                rgba[sample * 4] = table.values[sample * 3]
                rgba[sample * 4 + 1] = table.values[sample * 3 + 1]
                rgba[sample * 4 + 2] = table.values[sample * 3 + 2]
                rgba[sample * 4 + 3] = 1f
            }
            return rgba.usePinned {
                NSData.dataWithBytes(it.addressOf(0), (rgba.size * Float.SIZE_BYTES).toULong())
            }
        }

        /**
         * [overlay]'s picture as Core Image reads it: premultiplied BGRA at the overlay's
         * strength, as Core Image takes 8-bit pixels, without colour management.
         */
        private fun pictureOf(overlay: CameraOverlay): CIImage {
            val pixels = overlay.readPixels()
            val bgra = pixels.premultipliedBgra()
            if (overlay.alpha < 1f) {
                for (i in bgra.indices) {
                    bgra[i] = ((bgra[i].toInt() and 0xFF) * overlay.alpha + 0.5f).toInt().toByte()
                }
            }
            val data = bgra.usePinned { NSData.dataWithBytes(it.addressOf(0), bgra.size.toULong()) }
            return CIImage.imageWithBitmapData(
                data,
                (pixels.width * 4).toULong(),
                CGSizeMake(pixels.width.toDouble(), pixels.height.toDouble()),
                kCIFormatBGRA8,
                null,
            )
        }

        /**
         * Where Core Image draws [overlay]'s picture on a [width] x [height] image, whose y runs
         * up: from the picture's own pixels, its top row at the top, to the image's, by
         * [placement], which maps the picture from (0, 0) at its top left to (1, 1) at its bottom
         * right onto fractions of the image from its top left.
         */
        private fun pictureToImage(
            overlay: CameraOverlay,
            placement: Affine,
            width: Int,
            height: Int,
        ): CValue<CGAffineTransform> =
            pictureToImage(overlay.image.width.toDouble(), overlay.image.height.toDouble(), placement, width, height)

        /**
         * [image] with [picture], a second camera's frame, drawn into [bounds] of what the
         * viewfinder shows, as an overlay there would be: filling them, cut to their shape about
         * its middle.
         */
        private fun insetOver(
            image: CIImage,
            picture: CIImage,
            bounds: Rect,
            width: Int,
            height: Int,
            visible: Rect?,
            rotationDegrees: Int,
            mirrored: Boolean,
        ): CIImage {
            val shown = visible ?: Rect(0f, 0f, 1f, 1f)
            val turned = within360(rotationDegrees) % 180 != 0
            // The inset's shape as it's seen, turned as the viewfinder turns the frame.
            val seenWidth = if (turned) shown.height * height else shown.width * width
            val seenHeight = if (turned) shown.width * width else shown.height * height
            val shape = (bounds.width * seenWidth / (bounds.height * seenHeight)).toDouble()
            val (x, y, pictureWidth, pictureHeight) = picture.extent.useContents {
                listOf(origin.x, origin.y, size.width, size.height)
            }
            val cropWidth = if (pictureWidth / pictureHeight > shape) pictureHeight * shape else pictureWidth
            val cropHeight = if (pictureWidth / pictureHeight > shape) pictureHeight else pictureWidth / shape
            val left = x + (pictureWidth - cropWidth) / 2
            val bottom = y + (pictureHeight - cropHeight) / 2
            val cropped = picture.imageByCroppingToRect(CGRectMake(left, bottom, cropWidth, cropHeight))
                .imageByApplyingTransform(CGAffineTransformMakeTranslation(-left, -bottom))
            val transform = pictureToImage(
                cropWidth, cropHeight, overlayPlacement(bounds, visible, rotationDegrees, mirrored), width, height)
            val placed = cropped.imageByClampingToExtent()
                .imageByApplyingTransform(transform)
                .imageByCroppingToRect(CGRectApplyAffineTransform(cropped.extent, transform))
            return placed.imageByCompositingOverImage(image)
        }

        /**
         * The transform that puts a [pictureWidth] x [pictureHeight] picture, its top row at the
         * top, where [placement] maps it on a [width] x [height] image, in Core Image's space.
         */
        private fun pictureToImage(
            pictureWidth: Double,
            pictureHeight: Double,
            placement: Affine,
            width: Int,
            height: Int,
        ): CValue<CGAffineTransform> {
            val toUnit = Affine(1.0 / pictureWidth, 0.0, 0.0, -1.0 / pictureHeight, 0.0, 1.0)
            val toImage = Affine(width.toDouble(), 0.0, 0.0, -height.toDouble(), 0.0, height.toDouble())
            val whole = toUnit.then(placement).then(toImage)
            return CGAffineTransformMake(whole.a, whole.b, whole.c, whole.d, whole.tx, whole.ty)
        }

        /** [source] as Core Image reads it, without colour management. */
        private fun imageOf(source: CVPixelBufferRef): CIImage? =
            CIImage.imageWithCVPixelBuffer(source, mapOf<Any?, Any?>(kCIImageColorSpace to NSNull.`null`()))

        /**
         * Turns a [width] x [height] image [degrees] clockwise as it's seen, a multiple of 90, in
         * Core Image's space, whose y runs up, and back to the origin: exact, so no pixel is
         * read between two.
         */
        internal fun turnTransform(degrees: Int, width: Int, height: Int): CValue<CGAffineTransform> =
            when (degrees) {
                // x' = a x + c y + tx, y' = b x + d y + ty.
                90 -> CGAffineTransformMake(0.0, -1.0, 1.0, 0.0, 0.0, width.toDouble())
                180 -> CGAffineTransformMake(-1.0, 0.0, 0.0, -1.0, width.toDouble(), height.toDouble())
                270 -> CGAffineTransformMake(0.0, 1.0, -1.0, 0.0, height.toDouble(), 0.0)
                else -> CGAffineTransformMake(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
            }

        /** Mirrors an image [width] wide left to right, in place. */
        internal fun mirrorTransform(width: Int): CValue<CGAffineTransform> =
            CGAffineTransformMake(-1.0, 0.0, 0.0, 1.0, width.toDouble(), 0.0)
    }
}

/**
 * Pixel buffers for graded frames, of the size and format asked for last, reused once they're
 * let go of so a stream of frames doesn't make a new one each time. Each is backed by an
 * IOSurface, so the GPU draws into it and a layer or an encoder reads it without a copy. Once
 * closed it makes no more. Any thread.
 */
internal class PixelPool : AutoCloseable {
    /** Guards everything below. */
    private val lock = NSLock()

    /** The pool, or null before the first buffer or where Core Video can't make one. */
    private var pool: CVPixelBufferPoolRef? = null

    /** The width, height and format [pool] makes, or null before the first buffer. */
    private var made: Triple<Int, Int, UInt>? = null

    /** Whether it's closed. */
    private var closed = false

    /** A [width] x [height] buffer in [format], which the caller releases; null where there's none. */
    fun take(width: Int, height: Int, format: UInt): CVPixelBufferRef? = locked {
        if (closed) return@locked null
        val wanted = Triple(width, height, format)
        if (made != wanted) {
            pool?.let { CVPixelBufferPoolRelease(it) }
            pool = newPool(width, height, format)
            made = wanted
        }
        val pool = pool ?: return@locked null
        memScoped {
            val out = alloc<CVPixelBufferRefVar>()
            if (CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, out.ptr) != 0) null else out.value
        }
    }

    /** Lets go of the pool, whose buffers go as their holders let go of them. */
    override fun close() = locked {
        closed = true
        pool?.let { CVPixelBufferPoolRelease(it) }
        pool = null
        made = null
    }

    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    private companion object {
        /** A pool of [width] x [height] buffers in [format], or null where Core Video can't make one. */
        fun newPool(width: Int, height: Int, format: UInt): CVPixelBufferPoolRef? = memScoped {
            val attributes = CFBridgingRetain(
                mapOf<Any?, Any?>(
                    key(kCVPixelBufferPixelFormatTypeKey) to NSNumber(unsignedInt = format),
                    key(kCVPixelBufferWidthKey) to NSNumber(int = width),
                    key(kCVPixelBufferHeightKey) to NSNumber(int = height),
                    key(kCVPixelBufferIOSurfacePropertiesKey) to emptyMap<Any?, Any?>(),
                ))
            val out = alloc<CVPixelBufferPoolRefVar>()
            val status = CVPixelBufferPoolCreate(kCFAllocatorDefault, null, attributes?.reinterpret(), out.ptr)
            attributes?.let { CFRelease(it) }
            if (status != 0) null else out.value
        }

        /** [key], a Core Foundation string, as a Kotlin map holds a key. */
        fun key(key: CFStringRef?): String = CFBridgingRelease(CFRetain(key)) as String
    }
}

/**
 * A second camera's latest frame, which [CoreImageEffects] draws into the open camera's frames
 * at [bounds], fractions of what the viewfinder shows, over the look and under the overlays:
 * turned and mirrored as the second camera's own preview would show it in the interface as it
 * stands, so it's upright wherever the open camera's preview is, and in the pictures and
 * recordings that show what that preview did. Frames come on the second camera's queue and are
 * drawn on others'.
 */
internal class IosInsetPictures(
    /** Where the inset goes, as fractions of what the viewfinder shows. */
    val bounds: Rect,
    /** Whether the second camera faces the user, whose preview is mirrored. */
    private val front: Boolean,
    /** How the interface stands, which the frames are turned upright for. */
    private val orientation: InterfaceOrientation,
) {
    /** Guards [picture]. */
    private val lock = NSLock()

    /** The latest frame, or null before the first. */
    private var picture: CIImage? = null

    /**
     * Takes [pixels], the second camera's newest frame as its sensor reads it, in place of the
     * last, turned and mirrored as its preview would show it now.
     */
    fun offer(pixels: CVPixelBufferRef) {
        val width = CVPixelBufferGetWidth(pixels).toInt()
        val height = CVPixelBufferGetHeight(pixels).toInt()
        val turn = iosFrameTurn(orientation.value, front)
        var image = CIImage.imageWithCVPixelBuffer(pixels, mapOf<Any?, Any?>(kCIImageColorSpace to NSNull.`null`()))
            .imageByApplyingTransform(CoreImageEffects.turnTransform(turn, width, height))
        if (front) {
            image = image.imageByApplyingTransform(
                CoreImageEffects.mirrorTransform(if (turn % 180 == 0) width else height))
        }
        lock.lock()
        try {
            picture = image
        } finally {
            lock.unlock()
        }
    }

    /** The latest frame, or null before the first. */
    fun latest(): CIImage? {
        lock.lock()
        try {
            return picture
        } finally {
            lock.unlock()
        }
    }
}
