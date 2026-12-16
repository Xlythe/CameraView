@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGBitmapContextGetData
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
import platform.Foundation.create
import platform.ImageIO.CGImageDestinationAddImage
import platform.ImageIO.CGImageDestinationCreateWithData
import platform.ImageIO.CGImageDestinationFinalize
import platform.ImageIO.CGImageSourceCopyPropertiesAtIndex
import platform.ImageIO.CGImageSourceCreateThumbnailAtIndex
import platform.ImageIO.CGImageSourceCreateWithData
import platform.ImageIO.CGImageSourceGetType
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned

/** The uniform type identifiers ImageIO encodes each codec as. */
internal val PhotoCodec.typeIdentifier: String
    get() = when (this) {
        PhotoCodec.JPEG -> "public.jpeg"
        PhotoCodec.HEIF -> "public.heic"
        // ImageIO writes no DNG: a TIFF stands in, which is what a DNG is built on.
        PhotoCodec.RAW -> "public.tiff"
    }

/** [image] encoded as [codec] with [properties], as AVFoundation's pipeline writes a picture. */
internal fun encodeImage(image: CGImageRef?, codec: PhotoCodec, properties: Map<Any?, Any?>): ByteArray {
    val data = NSMutableData()
    val dataRef = CFBridgingRetain(data)
    val type = CFBridgingRetain(codec.typeIdentifier)
    val props = CFBridgingRetain(properties)
    try {
        val destination = CGImageDestinationCreateWithData(dataRef?.reinterpret(), type?.reinterpret(), 1u, null)
            ?: error("ImageIO can't write $codec")
        CGImageDestinationAddImage(destination, image, props?.reinterpret())
        check(CGImageDestinationFinalize(destination)) { "ImageIO couldn't encode $codec" }
        CFRelease(destination)
    } finally {
        listOfNotNull(dataRef, type, props).forEach { CFRelease(it) }
    }
    return data.toByteArray()
}

/** A picture's file as ImageIO reads it. */
internal class ReadImage(
    /** Its uniform type identifier. */
    val type: String,
    /** Its stored width, before its orientation turns it. */
    val width: Int,
    /** Its stored height. */
    val height: Int,
    /** Its properties: EXIF orientation, GPS and the rest. */
    val properties: Map<Any?, Any?>,
    /** Its pixels turned upright as its orientation says, row by row, as 0xRRGGBB. */
    val upright: Array<IntArray>,
)

/** Reads [bytes], a picture's file. */
internal fun readImage(bytes: ByteArray): ReadImage {
    val data = CFBridgingRetain(bytes.toNSData())
    val source = CGImageSourceCreateWithData(data?.reinterpret(), null) ?: error("ImageIO can't read it")
    try {
        val type = CFBridgingRelease(CGImageSourceGetType(source)?.let { CFRetain(it) }) as String
        val properties = (CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(source, 0u, null)) as Map<*, *>)
            .entries.associate { (key, value) -> key to value }
        val width = (properties["PixelWidth"] as NSNumber).intValue
        val height = (properties["PixelHeight"] as NSNumber).intValue
        val options = CFBridgingRetain(
            mapOf<Any?, Any?>(
                "kCGImageSourceCreateThumbnailFromImageAlways" to NSNumber(bool = true),
                "kCGImageSourceCreateThumbnailWithTransform" to NSNumber(bool = true),
                "kCGImageSourceThumbnailMaxPixelSize" to NSNumber(int = maxOf(width, height)),
            ))
        val image = CGImageSourceCreateThumbnailAtIndex(source, 0u, options?.reinterpret())
        options?.let { CFRelease(it) }
        val upright = pixels(image)
        CGImageRelease(image)
        return ReadImage(type, width, height, properties, upright)
    } finally {
        CFRelease(source)
        data?.let { CFRelease(it) }
    }
}

/** [image]'s pixels, row by row, as 0xRRGGBB. */
internal fun pixels(image: CGImageRef?): Array<IntArray> {
    val width = CGImageGetWidth(image).toInt()
    val height = CGImageGetHeight(image).toInt()
    val space = CGColorSpaceCreateDeviceRGB()
    val context = CGBitmapContextCreate(
        null, width.toULong(), height.toULong(), 8u, (width * 4).toULong(), space,
        CGImageAlphaInfo.kCGImageAlphaPremultipliedFirst.value or kCGBitmapByteOrder32Little)
    CGContextDrawImage(context, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), image)
    val bytes = CGBitmapContextGetData(context)!!.reinterpret<UByteVar>()
    val rows = Array(height) { y ->
        IntArray(width) { x ->
            val at = (y * width + x) * 4
            // BGRA in memory, little-endian ARGB.
            (bytes[at + 2].toInt() shl 16) or (bytes[at + 1].toInt() shl 8) or bytes[at].toInt()
        }
    }
    CGContextRelease(context)
    CGColorSpaceRelease(space)
    return rows
}

/** Which of the quadrant image's colours [rgb] is nearest: red, green, blue or white. */
internal fun nearestQuadrant(rgb: Int): String {
    val r = rgb shr 16 and 0xFF
    val g = rgb shr 8 and 0xFF
    val b = rgb and 0xFF
    return when {
        r > 160 && g > 160 && b > 160 -> "white"
        r > g && r > b -> "red"
        g > r && g > b -> "green"
        else -> "blue"
    }
}

/** The colours of [image]'s four corners, inset a little: top left, top right, bottom left, bottom right. */
internal fun corners(image: Array<IntArray>): List<String> {
    val height = image.size
    val width = image[0].size
    val x0 = width / 8
    val x1 = width - 1 - width / 8
    val y0 = height / 8
    val y1 = height - 1 - height / 8
    return listOf(image[y0][x0], image[y0][x1], image[y1][x0], image[y1][x1]).map(::nearestQuadrant)
}
