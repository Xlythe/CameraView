@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.unit.IntSize
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.reinterpret
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFTypeRef
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateWithName
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGDataProviderCreateWithData
import platform.CoreGraphics.CGDataProviderRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageCreate
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.kCGBitmapByteOrder32Big
import platform.CoreGraphics.kCGBitmapByteOrder32Little
import platform.CoreGraphics.kCGColorSpaceSRGB
import platform.CoreGraphics.CGColorRenderingIntent
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSMutableData
import platform.Foundation.NSNumber
import platform.Foundation.NSProcessInfo
import platform.Foundation.dataWithContentsOfFile
import platform.ImageIO.CGImageDestinationAddImage
import platform.ImageIO.CGImageDestinationCopyImageSource
import platform.ImageIO.CGImageDestinationCopyTypeIdentifiers
import platform.ImageIO.CGImageDestinationCreateWithData
import platform.ImageIO.CGImageDestinationFinalize
import platform.ImageIO.CGImageSourceCopyPropertiesAtIndex
import platform.ImageIO.CGImageSourceCreateImageAtIndex
import platform.ImageIO.CGImageSourceCreateThumbnailAtIndex
import platform.ImageIO.CGImageSourceCreateWithData
import platform.ImageIO.CGImageSourceGetType
import platform.ImageIO.CGImageSourceRef
import platform.ImageIO.kCGImageDestinationEmbedThumbnail
import platform.ImageIO.kCGImageDestinationMergeMetadata
import platform.ImageIO.kCGImageDestinationOrientation
import platform.ImageIO.kCGImagePropertyPixelHeight
import platform.ImageIO.kCGImagePropertyPixelWidth
import platform.ImageIO.kCGImagePropertyTIFFDictionary
import platform.ImageIO.kCGImagePropertyTIFFOrientation
import platform.ImageIO.kCGImageSourceCreateThumbnailFromImageAlways
import platform.ImageIO.kCGImageSourceCreateThumbnailFromImageIfAbsent
import platform.ImageIO.kCGImageSourceCreateThumbnailWithTransform
import platform.ImageIO.kCGImageSourceThumbnailMaxPixelSize
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.CFRetain
import kotlin.math.ceil
import kotlin.math.max

@Composable
internal actual fun rememberPlatformPictures(): PicturePlatform = remember { IosPictures(MediaIo(library = PhotosLibrary())) }

/**
 * Pictures on iOS: ImageIO decodes them and encodes the edited picture with the original's
 * metadata, GPS included, as the system's Photos app keeps it; [PictureRenderer] draws the edit,
 * through Compose's own canvas, as the preview does, so the two match. HEIF is written where the
 * system lists an encoder for it.
 */
internal class IosPictures(
    /** Reads media as files, and writes the edited pictures. */
    override val io: MediaIo,
    /** How many bytes an edit's pictures may take. */
    private val memoryBudget: () -> Long = { NSProcessInfo.processInfo.physicalMemory.toLong() / MEMORY_SHARE },
) : PicturePlatform {
    override suspend fun storedSize(path: String, mimeType: MimeType): IntSize = withContext(Dispatchers.IO) {
        withSource(path) { source -> sizeOf(source) }
    }

    override suspend fun decode(path: String, mimeType: MimeType, size: IntSize?): ImageBitmap =
        withContext(Dispatchers.Default) {
            withSource(path) { source ->
                val stored = sizeOf(source)
                val image = if (size == null || (size.width >= stored.width && size.height >= stored.height)) {
                    CGImageSourceCreateImageAtIndex(source, 0u, null)
                } else {
                    // A thumbnail decoded from the picture itself, skipping detail as the codec
                    // can, stored as the picture is, not turned.
                    val scale = max(size.width / stored.width.toDouble(), size.height / stored.height.toDouble())
                    val longer = ceil(max(stored.width, stored.height) * scale).toInt()
                    withDictionary(
                        mapOf(
                            EditKeys.fromImageAlways to NSNumber(bool = true),
                            EditKeys.withTransform to NSNumber(bool = false),
                            EditKeys.maxPixelSize to NSNumber(int = longer),
                        ),
                    ) { CGImageSourceCreateThumbnailAtIndex(source, 0u, it) }
                } ?: throw MediaException(MediaFailure.IoError, IllegalStateException("ImageIO can't decode $path"))
                try {
                    toImageBitmap(image)
                } finally {
                    CGImageRelease(image)
                }
            }
        }

    override suspend fun formats(): Set<MimeType> {
        val types = (CFBridgingRelease(CGImageDestinationCopyTypeIdentifiers()) as? List<*>).orEmpty()
        return buildSet {
            add(MimeType.JPEG)
            add(MimeType.PNG)
            if (HEIC_TYPE in types) add(MimeType.HEIC)
        }
    }

    override fun release(picture: ImageBitmap) = picture.asSkiaBitmap().close()

    override suspend fun export(
        path: String,
        mimeType: MimeType,
        orientation: MediaOrientation,
        edits: PictureEdits,
        destination: MediaDestination,
        format: MimeType,
        quality: Int,
    ): Media {
        // Turns and flips of a picture written in its own format change its orientation alone,
        // where ImageIO can say it without decoding the picture.
        if (edits.changesOnlyOrientation && format == mimeType) {
            val turned = EditGeometry.combine(orientation, edits)
            val bytes = withContext(Dispatchers.IO) { withSource(path) { reoriented(it, turned) } }
            if (bytes != null) {
                return io.write(destination, format, turned, totalBytes = bytes.size.toLong()) { writer ->
                    writer.write(bytes, 0, bytes.size)
                }
            }
        }
        return withContext(Dispatchers.Default) {
            exportByRendering(path, mimeType, orientation, edits, destination, format, quality, memoryBudget()) { edited ->
                withSource(path) { source -> encode(edited, source, format, quality) }
            }
        }
    }

    /** The picture of [source], losslessly, with its orientation [orientation]; null where ImageIO can't. */
    private fun reoriented(source: CGImageSourceRef, orientation: MediaOrientation): ByteArray? {
        val type = CGImageSourceGetType(source) ?: return null
        val out = NSMutableData()
        val outRef = CFBridgingRetain(out) ?: return null
        try {
            val destination = CGImageDestinationCreateWithData(outRef.reinterpret(), type, 1u, null) ?: return null
            try {
                val copied = withDictionary(
                    mapOf(
                        EditKeys.destinationOrientation to NSNumber(int = orientation.exifValue),
                        EditKeys.mergeMetadata to NSNumber(bool = true),
                    ),
                ) { CGImageDestinationCopyImageSource(destination, source, it, null) }
                return if (copied) out.toByteArray() else null
            } finally {
                CFRelease(destination)
            }
        } finally {
            CFRelease(outRef)
        }
    }

    /**
     * [edited] encoded as [format] with the metadata of [source]'s picture: all of it, marked
     * upright and with the new size, and a new thumbnail where the original had one.
     */
    private fun encode(edited: ImageBitmap, source: CGImageSourceRef, format: MimeType, quality: Int): ByteArray {
        val read = CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(source, 0u, null)) as? Map<*, *>
        val properties = read?.entries?.associate { (key, value) -> key to value }?.toMutableMap() ?: mutableMapOf()
        properties.remove(EditKeys.pixelWidth)
        properties.remove(EditKeys.pixelHeight)
        properties[PhotoKeys.orientation] = NSNumber(int = 1)
        (properties[EditKeys.tiff] as? Map<*, *>)?.let { tiff ->
            properties[EditKeys.tiff] = tiff.entries.associate { (key, value) -> key to value } +
                (EditKeys.tiffOrientation to NSNumber(int = 1))
        }
        (properties[PhotoKeys.exif] as? Map<*, *>)?.let { exif ->
            properties[PhotoKeys.exif] = exif.entries.associate { (key, value) -> key to value } + mapOf(
                PhotoKeys.exifWidth to NSNumber(int = edited.width),
                PhotoKeys.exifHeight to NSNumber(int = edited.height),
            )
        }
        properties[PhotoKeys.quality] = NSNumber(double = quality / 100.0)
        properties[EditKeys.embedThumbnail] = NSNumber(bool = hasThumbnail(source))

        val out = NSMutableData()
        val outRef = CFBridgingRetain(out) ?: throw MediaException(MediaFailure.IoError)
        val type = CFBridgingRetain(uniformType(format)) ?: throw MediaException(MediaFailure.IoError)
        try {
            val destination = CGImageDestinationCreateWithData(outRef.reinterpret(), type.reinterpret(), 1u, null)
                ?: throw MediaException(MediaFailure.NotImplemented)
            try {
                withCgImage(edited, opaque = format != MimeType.PNG) { image ->
                    withDictionary(properties) { CGImageDestinationAddImage(destination, image, it) }
                }
                if (!CGImageDestinationFinalize(destination)) {
                    throw MediaException(MediaFailure.IoError, IllegalStateException("ImageIO can't write $format"))
                }
            } finally {
                CFRelease(destination)
            }
        } finally {
            CFRelease(type)
            CFRelease(outRef)
        }
        return out.toByteArray()
    }

    /** Whether [source]'s picture carries a thumbnail of its own. */
    private fun hasThumbnail(source: CGImageSourceRef): Boolean {
        val thumbnail = withDictionary(
            mapOf(
                EditKeys.fromImageIfAbsent to NSNumber(bool = false),
                EditKeys.fromImageAlways to NSNumber(bool = false),
            ),
        ) { CGImageSourceCreateThumbnailAtIndex(source, 0u, it) } ?: return false
        CGImageRelease(thumbnail)
        return true
    }

    /** The stored size of [source]'s picture, from its header. */
    private fun sizeOf(source: CGImageSourceRef): IntSize {
        val properties = CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(source, 0u, null)) as? Map<*, *>
        val width = (properties?.get(EditKeys.pixelWidth) as? NSNumber)?.intValue ?: 0
        val height = (properties?.get(EditKeys.pixelHeight) as? NSNumber)?.intValue ?: 0
        if (width <= 0 || height <= 0) {
            throw MediaException(MediaFailure.IoError, IllegalStateException("ImageIO can't read a picture's size"))
        }
        return IntSize(width, height)
    }

    /** Runs [use] on an image source for the file at [path], then releases it. */
    private inline fun <T> withSource(path: String, use: (CGImageSourceRef) -> T): T {
        val file = NSData.dataWithContentsOfFile(path) ?: throw MediaException(MediaFailure.NotFound)
        val data = CFBridgingRetain(file) ?: throw MediaException(MediaFailure.IoError)
        try {
            val source = CGImageSourceCreateWithData(data.reinterpret(), null)
                ?: throw MediaException(MediaFailure.IoError, IllegalStateException("ImageIO can't read $path"))
            try {
                if (CGImageSourceGetType(source) == null) {
                    throw MediaException(MediaFailure.IoError, IllegalStateException("$path isn't a picture ImageIO reads"))
                }
                return use(source)
            } finally {
                CFRelease(source)
            }
        } finally {
            CFRelease(data)
        }
    }

    private companion object {
        /** ImageIO's name for HEIF as cameras write it. */
        const val HEIC_TYPE = "public.heic"

        /** The share of the device's memory an edit may take: a quarter, as iOS ends apps that take much more. */
        const val MEMORY_SHARE = 4L

        /** ImageIO's name for [format]. */
        fun uniformType(format: MimeType): String = when (format) {
            MimeType.PNG -> "public.png"
            MimeType.HEIC -> HEIC_TYPE
            else -> "public.jpeg"
        }
    }
}

/** [image] as Compose's picture, in sRGB, as Core Graphics draws it into Skia's own pixels. */
private fun toImageBitmap(image: CGImageRef): ImageBitmap {
    val width = CGImageGetWidth(image).toInt()
    val height = CGImageGetHeight(image).toInt()
    val bitmap = Bitmap()
    if (!bitmap.allocPixels(ImageInfo(width, height, ColorType.N32, ColorAlphaType.PREMUL, ColorSpace.sRGB))) {
        bitmap.close()
        throw MediaException(MediaFailure.IoError, IllegalStateException("No memory for ${width}x$height"))
    }
    val pixels = bitmap.peekPixels() ?: throw MediaException(MediaFailure.IoError)
    val space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB)
    try {
        val context = CGBitmapContextCreate(
            interpretCPointer<ByteVar>(pixels.addr), width.convert(), height.convert(), 8u,
            pixels.rowBytes.convert(), space, cgBitmapInfo(bitmap.colorType, opaque = false),
        ) ?: throw MediaException(MediaFailure.IoError)
        try {
            CGContextDrawImage(context, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), image)
        } finally {
            CGContextRelease(context)
        }
    } finally {
        CGColorSpaceRelease(space)
    }
    bitmap.notifyPixelsChanged()
    bitmap.setImmutable()
    return bitmap.asComposeImageBitmap()
}

/** Runs [use] on [picture] as a Core Graphics image over its own pixels, which it must not keep. */
private inline fun <T> withCgImage(picture: ImageBitmap, opaque: Boolean, use: (CGImageRef) -> T): T {
    val bitmap = picture.asSkiaBitmap()
    val pixels = bitmap.peekPixels() ?: throw MediaException(MediaFailure.IoError)
    val size = pixels.rowBytes.toLong() * bitmap.height
    val provider = CGDataProviderCreateWithData(null, interpretCPointer<ByteVar>(pixels.addr), size.convert(), null)
        ?: throw MediaException(MediaFailure.IoError)
    val space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB)
    try {
        val image = CGImageCreate(
            bitmap.width.convert(), bitmap.height.convert(), 8u, 32u, pixels.rowBytes.convert(), space,
            cgBitmapInfo(bitmap.colorType, opaque), provider, null, true, CGColorRenderingIntent.kCGRenderingIntentDefault,
        ) ?: throw MediaException(MediaFailure.IoError)
        try {
            return use(image)
        } finally {
            CGImageRelease(image)
        }
    } finally {
        CGColorSpaceRelease(space)
        CGDataProviderRelease(provider)
    }
}

/** Core Graphics' description of Skia's 32-bit pixels of [colorType]. */
private fun cgBitmapInfo(colorType: ColorType, opaque: Boolean): UInt = when (colorType) {
    ColorType.BGRA_8888 -> (if (opaque) CGImageAlphaInfo.kCGImageAlphaNoneSkipFirst else CGImageAlphaInfo.kCGImageAlphaPremultipliedFirst).value or kCGBitmapByteOrder32Little
    else -> (if (opaque) CGImageAlphaInfo.kCGImageAlphaNoneSkipLast else CGImageAlphaInfo.kCGImageAlphaPremultipliedLast).value or kCGBitmapByteOrder32Big
}

/** Runs [use] on [map] as a Core Foundation dictionary, then releases it. */
private inline fun <T> withDictionary(map: Map<*, *>, use: (platform.CoreFoundation.CFDictionaryRef?) -> T): T {
    val dictionary: CFTypeRef? = CFBridgingRetain(map)
    try {
        return use(dictionary?.reinterpret())
    } finally {
        dictionary?.let { CFRelease(it) }
    }
}

/** ImageIO's keys an edit uses, as the strings its dictionaries hold. */
private object EditKeys {
    /** The stored width, in a picture's properties. */
    val pixelWidth = key(kCGImagePropertyPixelWidth)

    /** The stored height, in a picture's properties. */
    val pixelHeight = key(kCGImagePropertyPixelHeight)

    /** The TIFF dictionary, which holds the orientation again. */
    val tiff = key(kCGImagePropertyTIFFDictionary)

    /** The TIFF dictionary's orientation. */
    val tiffOrientation = key(kCGImagePropertyTIFFOrientation)

    /** Whether the destination writes a thumbnail. */
    val embedThumbnail = key(kCGImageDestinationEmbedThumbnail)

    /** The orientation a lossless copy is given. */
    val destinationOrientation = key(kCGImageDestinationOrientation)

    /** Whether a lossless copy keeps the source's metadata beside what's set. */
    val mergeMetadata = key(kCGImageDestinationMergeMetadata)

    /** Whether a thumbnail is made from the picture even where the file carries one. */
    val fromImageAlways = key(kCGImageSourceCreateThumbnailFromImageAlways)

    /** Whether a thumbnail is made from the picture where the file carries none. */
    val fromImageIfAbsent = key(kCGImageSourceCreateThumbnailFromImageIfAbsent)

    /** Whether a thumbnail is turned as the picture's orientation says. */
    val withTransform = key(kCGImageSourceCreateThumbnailWithTransform)

    /** The longest a thumbnail's longer side may be. */
    val maxPixelSize = key(kCGImageSourceThumbnailMaxPixelSize)

    /** [ref], a constant of ImageIO's, as the string it is. */
    private fun key(ref: CFStringRef?): String = CFBridgingRelease(CFRetain(ref)) as String
}
