@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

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
import platform.CoreGraphics.CGAffineTransformMake
import platform.CoreGraphics.CGColorSpaceCreateWithName
import platform.CoreGraphics.CGColorSpaceGetModel
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGImageGetColorSpace
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.kCGColorSpaceModelRGB
import platform.CoreGraphics.kCGColorSpaceSRGB
import platform.CoreImage.CIContext
import platform.CoreImage.CIFilter
import platform.CoreImage.CIImage
import platform.CoreImage.createCGImage
import platform.CoreImage.filterWithName
import platform.CoreImage.kCIContextOutputColorSpace
import platform.CoreImage.kCIContextWorkingColorSpace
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
 * A [Look] as Core Image draws it: the shared [LookTable], every colour the look makes, as a
 * CIColorCube of the same size, which Core Image reads between its samples as the table does. The
 * table is read on the colours as they're stored, as camera-view's shader reads them, so Core
 * Image's colour management is off wherever a look is drawn.
 */
internal class CoreImageLook private constructor(
    /** The look. */
    val look: Look,
    /** The table's samples, red, green, blue and an opaque alpha each, red changing fastest. */
    private val cube: NSData,
) {
    /** [image] graded, or null where Core Image can't. */
    fun graded(image: CIImage): CIImage? {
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
     * [source], a camera's frame, graded into a pixel buffer from [pool] of its size, pixel format
     * and colour attachments, so an encoder reads it as it reads the camera's: null where its
     * format is one Core Image can't draw into. The caller releases it.
     */
    fun gradedPixels(source: CVPixelBufferRef, pool: PixelPool): CVPixelBufferRef? {
        val image = imageOf(source) ?: return null
        val graded = graded(image) ?: return null
        val width = CVPixelBufferGetWidth(source)
        val height = CVPixelBufferGetHeight(source)
        val context = context ?: return null
        val target = pool.take(width.toInt(), height.toInt(), CVPixelBufferGetPixelFormatType(source))
            ?: return null
        // Its colour space and matrix first, which Core Image writes its colours by.
        CVBufferPropagateAttachments(source, target)
        context.render(graded, target, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), null)
        return target
    }

    /**
     * [source], a camera's frame, graded, turned [turn] degrees clockwise and then mirrored left
     * to right where [mirror] says, into a BGRA pixel buffer from [pool]: the frame as the preview
     * shows it. Null where Core Image can't. The caller releases it.
     */
    fun gradedShown(source: CVPixelBufferRef, turn: Int, mirror: Boolean, pool: PixelPool): CVPixelBufferRef? {
        val image = imageOf(source) ?: return null
        val graded = graded(image) ?: return null
        val width = CVPixelBufferGetWidth(source).toInt()
        val height = CVPixelBufferGetHeight(source).toInt()
        val turned = within360(turn)
        val (shownWidth, shownHeight) = if (turned % 180 == 0) width to height else height to width
        var shown = graded.imageByApplyingTransform(turnTransform(turned, width, height))
        if (mirror) shown = shown.imageByApplyingTransform(mirrorTransform(shownWidth))
        val context = context ?: return null
        val target = pool.take(shownWidth, shownHeight, BGRA) ?: return null
        context.render(
            shown, target, CGRectMake(0.0, 0.0, shownWidth.toDouble(), shownHeight.toDouble()), null)
        return target
    }

    /**
     * [image], a picture as it's stored, graded into a new image of its size, in its colour space
     * where that's RGB and sRGB where it isn't. Null where Core Image can't. The caller releases
     * it.
     */
    fun gradedImage(image: CGImageRef): CGImageRef? {
        val context = context ?: return null
        val source = CIImage.imageWithCGImage(image, mapOf<Any?, Any?>(kCIImageColorSpace to NSNull.`null`()))
        val graded = graded(source) ?: return null
        val extent = source.extent.useContents { CGRectMake(0.0, 0.0, size.width, size.height) }
        val own = CGImageGetColorSpace(image)
        val space = if (own != null && CGColorSpaceGetModel(own) == kCGColorSpaceModelRGB) {
            null
        } else {
            CGColorSpaceCreateWithName(kCGColorSpaceSRGB)
        }
        try {
            return context.createCGImage(graded, extent, kCIFormatRGBA8, space ?: own)
        } finally {
            space?.let { CGColorSpaceRelease(it) }
        }
    }

    companion object {
        /** Core Video's BGRA pixel format, which the preview's frames are drawn in. */
        private const val BGRA: UInt = 0x42475241u

        /**
         * The one context every look draws with, on the device's GPU: without colour management,
         * so a look reads and writes the colours as they're stored. Null where there's no GPU to
         * draw with, as in a simulator run on its own, without the Simulator app's.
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

        /** [look] as Core Image draws it, or null where it has none or grades nothing. */
        fun of(look: Look?): CoreImageLook? {
            val table = LookTable.of(look) ?: return null
            val samples = LookTable.SIZE * LookTable.SIZE * LookTable.SIZE
            val rgba = FloatArray(samples * 4)
            for (sample in 0 until samples) {
                rgba[sample * 4] = table.values[sample * 3]
                rgba[sample * 4 + 1] = table.values[sample * 3 + 1]
                rgba[sample * 4 + 2] = table.values[sample * 3 + 2]
                rgba[sample * 4 + 3] = 1f
            }
            val cube = rgba.usePinned {
                NSData.dataWithBytes(it.addressOf(0), (rgba.size * Float.SIZE_BYTES).toULong())
            }
            return CoreImageLook(look!!, cube)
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
