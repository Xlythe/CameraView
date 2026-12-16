@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import com.xlythe.camera.compose.photo.ArgbPicture
import com.xlythe.camera.compose.photo.FaceFinder
import com.xlythe.camera.compose.photo.SubjectFinder
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreFoundation.CFStringRef
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGBitmapContextCreateImage
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.kCGBitmapByteOrder32Little
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSMutableData
import platform.Foundation.NSNumber
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import platform.ImageIO.CGImageDestinationAddImage
import platform.ImageIO.CGImageDestinationCreateWithData
import platform.ImageIO.CGImageDestinationFinalize
import platform.ImageIO.CGImageSourceCopyPropertiesAtIndex
import platform.ImageIO.CGImageSourceCreateImageAtIndex
import platform.ImageIO.CGImageSourceCreateWithData
import platform.ImageIO.kCGImagePropertyExifCustomRendered
import platform.ImageIO.kCGImagePropertyExifSceneCaptureType

/**
 * Reads and writes the pictures the session processes for a photo mode on iOS, through ImageIO.
 * A processed picture keeps the metadata of the one it was made from, its orientation included,
 * since its pixels are stored as that one's were.
 */
internal class IosPictureProcessing : PictureProcessing {
    /** Vision's face detector, where it runs here. */
    override val faces: FaceFinder?
        get() = platformPictureFaces()

    /** Vision's person segmentation, where it runs here. */
    override val subjects: SubjectFinder?
        get() = platformPictureSubjects()

    override suspend fun decode(path: String): DecodedPicture = withContext(Dispatchers.IO) {
        val file = NSData.dataWithContentsOfFile(path) ?: throw failed()
        withSource(file) { source ->
            val image = CGImageSourceCreateImageAtIndex(source, 0u, null) ?: throw failed()
            try {
                val read = CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(source, 0u, null))
                val metadata = (read as? Map<*, *>)
                    ?.entries?.associate { (key, value) -> key to value } ?: emptyMap()
                DecodedPicture(pixelsOf(image), orientationOf(metadata))
            } finally {
                CGImageRelease(image)
            }
        }
    }

    override suspend fun encode(picture: ArgbPicture, path: String, source: String, look: PhotoMode?) =
        withContext(Dispatchers.IO) {
            val taken = NSData.dataWithContentsOfFile(source) ?: throw failed()
            val properties = withSource(taken) { processedProperties(it, picture, look) }
            writeJpeg(picture, path, properties)
        }

    internal companion object {
        /** JPEG's uniform type identifier. */
        const val JPEG_TYPE = "public.jpeg"

        /** The quality a processed picture is encoded at, near what the camera writes. */
        const val QUALITY = 0.95

        /**
         * Writes [picture] as a JPEG into a new file at [path], with [properties], ImageIO's.
         *
         * @throws CaptureException where it can't be encoded or written.
         */
        fun writeJpeg(picture: ArgbPicture, path: String, properties: Map<Any?, Any?>) {
            val image = imageOf(picture)
            val out = NSMutableData()
            val outRef = CFBridgingRetain(out)
            val type = CFBridgingRetain(JPEG_TYPE)
            val options = CFBridgingRetain(properties)
            try {
                val destination = CGImageDestinationCreateWithData(
                    outRef?.reinterpret(), type?.reinterpret(), 1u, null)
                    ?: throw failed()
                try {
                    CGImageDestinationAddImage(destination, image, options?.reinterpret())
                    if (!CGImageDestinationFinalize(destination)) throw failed()
                } finally {
                    CFRelease(destination)
                }
            } finally {
                CGImageRelease(image)
                options?.let { CFRelease(it) }
                type?.let { CFRelease(it) }
                outRef?.let { CFRelease(it) }
            }
            if (!out.writeToFile(path, atomically = true)) throw failed()
        }

        /** EXIF's custom rendered value for a picture processed after it was taken. */
        const val CUSTOM_PROCESS = 1

        /** EXIF's scene capture type for a portrait. */
        const val SCENE_PORTRAIT = 2

        /** EXIF's scene capture type for a night scene. */
        const val SCENE_NIGHT = 3

        /** EXIF's custom rendered key. */
        val customRendered = key(kCGImagePropertyExifCustomRendered)

        /** EXIF's scene capture type key. */
        val sceneCaptureType = key(kCGImagePropertyExifSceneCaptureType)

        /** A picture that couldn't be read or written. */
        fun failed() = CaptureException(CaptureFailure.SystemError(0))

        /** Runs [block] with an image source over [data], which it then releases. */
        inline fun <T> withSource(
            data: NSData,
            block: (platform.ImageIO.CGImageSourceRef) -> T,
        ): T {
            val ref = CFBridgingRetain(data) ?: throw failed()
            try {
                val source = CGImageSourceCreateWithData(ref.reinterpret(), null) ?: throw failed()
                try {
                    return block(source)
                } finally {
                    CFRelease(source)
                }
            } finally {
                CFRelease(ref)
            }
        }

        /**
         * The metadata of the picture [source] reads, for [picture] processed from it: its size,
         * the quality to encode at, and EXIF saying it was processed, and for what scene.
         */
        fun processedProperties(
            source: platform.ImageIO.CGImageSourceRef,
            picture: ArgbPicture,
            look: PhotoMode?,
        ): Map<Any?, Any?> {
            val read = CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(source, 0u, null))
            val properties = (read as? Map<*, *>)
                ?.entries?.associate { (key, value) -> key to value }?.toMutableMap()
                ?: mutableMapOf()
            val exif = (properties[PhotoKeys.exif] as? Map<*, *>)
                ?.entries?.associate { (key, value) -> key to value }?.toMutableMap()
                ?: mutableMapOf()
            exif[PhotoKeys.exifWidth] = NSNumber(int = picture.width)
            exif[PhotoKeys.exifHeight] = NSNumber(int = picture.height)
            exif[customRendered] = NSNumber(int = CUSTOM_PROCESS)
            when (look) {
                PhotoMode.NIGHT -> exif[sceneCaptureType] = NSNumber(int = SCENE_NIGHT)
                PhotoMode.BACKGROUND_BLUR -> exif[sceneCaptureType] = NSNumber(int = SCENE_PORTRAIT)
                else -> Unit
            }
            properties[PhotoKeys.exif] = exif
            properties[PhotoKeys.quality] = NSNumber(double = QUALITY)
            return properties
        }

        /** [image]'s pixels as it's stored, packed ARGB. */
        fun pixelsOf(image: CGImageRef): ArgbPicture {
            val width = CGImageGetWidth(image).toInt()
            val height = CGImageGetHeight(image).toInt()
            val pixels = IntArray(width * height)
            pixels.usePinned { pinned ->
                withBitmap(pinned.addressOf(0), width, height) { context ->
                    CGContextDrawImage(
                        context, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), image)
                }
            }
            // The context skips alpha, which a JPEG hasn't got, so it's made opaque here.
            for (i in pixels.indices) pixels[i] = pixels[i] or OPAQUE
            return ArgbPicture(width, height, pixels)
        }

        /** [picture] as an image, which the caller releases. */
        fun imageOf(picture: ArgbPicture): CGImageRef =
            picture.pixels.usePinned { pinned ->
                withBitmap(pinned.addressOf(0), picture.width, picture.height) { context ->
                    CGBitmapContextCreateImage(context)
                }
            } ?: throw failed()

        /**
         * Runs [block] with a bitmap context over [width] x [height] pixels at [data], packed
         * ARGB as a little-endian Int holds them, which it then releases.
         */
        inline fun <T> withBitmap(
            data: kotlinx.cinterop.CPointer<kotlinx.cinterop.IntVar>,
            width: Int,
            height: Int,
            block: (platform.CoreGraphics.CGContextRef) -> T,
        ): T {
            val space = CGColorSpaceCreateDeviceRGB()
            try {
                val context = CGBitmapContextCreate(
                    data, width.convert(), height.convert(), 8u, (width * 4).convert(), space,
                    CGImageAlphaInfo.kCGImageAlphaNoneSkipFirst.value or kCGBitmapByteOrder32Little,
                ) ?: throw failed()
                try {
                    return block(context)
                } finally {
                    CGContextRelease(context)
                }
            } finally {
                CGColorSpaceRelease(space)
            }
        }

        /** A packed pixel's alpha, all on. */
        const val OPAQUE = 0xFF000000.toInt()

        /** The Swift name of an ImageIO key, as Kotlin's maps hold it. */
        private fun key(ref: CFStringRef?): String = CFBridgingRelease(CFRetain(ref)) as String
    }
}
