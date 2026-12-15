@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.unit.IntSize
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import platform.CoreFoundation.CFDictionaryCreateMutableCopy
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFDictionaryGetValue
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFTypeRef
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceGray
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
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
import platform.ImageIO.CGImageDestinationAddAuxiliaryDataInfo
import platform.ImageIO.CGImageDestinationAddImage
import platform.ImageIO.CGImageDestinationAddImageAndMetadata
import platform.ImageIO.CGImageMetadataCreateFromXMPData
import platform.ImageIO.CGImageMetadataCreateXMPData
import platform.ImageIO.CGImageSourceCopyAuxiliaryDataInfoAtIndex
import platform.ImageIO.CGImageSourceCopyMetadataAtIndex
import platform.ImageIO.kCGImageAuxiliaryDataInfoData
import platform.ImageIO.kCGImageAuxiliaryDataInfoDataDescription
import platform.ImageIO.kCGImageAuxiliaryDataInfoMetadata
import platform.ImageIO.kCGImageAuxiliaryDataTypeHDRGainMap
import platform.ImageIO.kCGImageAuxiliaryDataTypeISOGainMap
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
import okio.FileSystem
import okio.IOException
import okio.Path.Companion.toPath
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
        val file = withContext(Dispatchers.IO) { readFile(path) }
        val extras = withSource(path) { source -> extrasOf(file, source) }
        val clip = extras.clip

        // Turns and flips of a picture written in its own format change its orientation alone,
        // where ImageIO can say it without decoding the picture. ImageIO's copy of a HEIF leaves
        // a motion photo's clip behind, so one is drawn again.
        if (edits.changesOnlyOrientation && format == mimeType && !(clip != null && format == MimeType.HEIC)) {
            val turned = EditGeometry.combine(orientation, edits)
            val bytes = withContext(Dispatchers.IO) {
                withSource(path) { reoriented(it, turned) }?.let { copied ->
                    // The clip turns with the picture or goes, so the XMP has to say which.
                    if (clip == null || !ExifBlock.isJpeg(copied)) copied
                    else PictureExtras.withClip(copied, PictureExtras.read(copied).xmp, EditedExtras.keptClip(clip, edits))
                }
            }
            if (bytes != null) {
                return io.write(destination, format, turned, totalBytes = bytes.size.toLong()) { writer ->
                    writer.write(bytes, 0, bytes.size)
                }
            }
        }
        return withContext(Dispatchers.Default) {
            exportByRendering(path, mimeType, orientation, edits, destination, format, quality, memoryBudget()) { edited ->
                withSource(path) { source ->
                    val stored = sizeOf(source)
                    val geometry = EditGeometry(stored.width, stored.height, orientation, edits)
                    val output = IntSize(edited.width, edited.height)
                    val keptClip = if (format == MimeType.PNG) null else EditedExtras.keptClip(clip, edits)
                    val editedXmp = extras.xmp?.let { EditedExtras.editedXmp(it, edits, geometry.uprightWidth, geometry.uprightHeight, output.width, output.height) }
                    val part = extras.gainMap
                    val moved = if (format == MimeType.PNG) null else movedGainMap(source, part, stored, orientation, edits, output)
                    try {
                        if (format == MimeType.JPEG && part != null) {
                            // A JPEG's gain map goes in as the original's did, its metadata as it
                            // was, which needs nothing more of ImageIO than two plain JPEGs.
                            val primary = encode(edited, source, format, quality, null, null)
                            val gainMap = moved?.let { gainMapJpeg(it, quality) }?.let { it to part }
                            PictureExtras.writeJpeg(primary, editedXmp, gainMap, keptClip)
                        } else {
                            // A HEIF's XMP goes in through ImageIO, beside the properties it writes the EXIF from.
                            val heifXmp = if (format == MimeType.HEIC && keptClip != null) PictureExtras.heifXmp(editedXmp, keptClip) else null
                            val auxiliary = moved?.info?.let { moved.type to it }
                            val encoded = try {
                                encode(edited, source, format, quality, auxiliary, heifXmp)
                            } catch (e: MediaException) {
                                // Where ImageIO won't write the gain map, the picture goes without it.
                                if (auxiliary == null) throw e
                                encode(edited, source, format, quality, null, heifXmp)
                            }
                            when {
                                format == MimeType.JPEG && (editedXmp != null || keptClip != null) -> PictureExtras.writeJpeg(encoded, editedXmp, null, keptClip)
                                heifXmp != null && keptClip != null -> PictureExtras.withHeifClip(encoded, keptClip.first)
                                else -> encoded
                            }
                        }
                    } finally {
                        moved?.info?.let { CFRelease(it) }
                    }
                }
            }
        }
    }

    /**
     * What the picture whose file is [file] carries besides its pixels: a JPEG's own XMP, gain map
     * and motion photo's clip, or the XMP as ImageIO reads it from anything else, and the clip it
     * says is there.
     */
    private fun extrasOf(file: ByteArray, source: CGImageSourceRef): PictureExtras {
        if (ExifBlock.isJpeg(file)) return PictureExtras.read(file)
        val xmp = CGImageSourceCopyMetadataAtIndex(source, 0u, null)?.let { metadata ->
            try {
                CGImageMetadataCreateXMPData(metadata, null)?.let { data ->
                    (CFBridgingRelease(data) as? NSData)?.toByteArray()?.let { XmpPacket.parse(it) }
                }
            } finally {
                CFRelease(metadata)
            }
        }
        return PictureExtras(xmp, null, runCatching { PictureExtras.clipIn(file, xmp) }.getOrNull())
    }

    /**
     * [source]'s gain map, of [stored] pixels' picture, moved as the picture is by [edits] into
     * [output] pixels; null where it has none, or one whose pixels this doesn't read. A JPEG's,
     * [part], is decoded from its own bytes, as the desktop decodes it, its uncovered parts the
     * neutral value its metadata gives; anything else's as ImageIO reads it, which hands over a
     * gain map's pixels only where they're grey or blue, green, red and alpha.
     */
    private fun movedGainMap(
        source: CGImageSourceRef,
        part: PictureExtras.GainMapPart?,
        stored: IntSize,
        orientation: MediaOrientation,
        edits: PictureEdits,
        output: IntSize,
    ): MovedGainMap? {
        var type: CFStringRef? = null
        var original: CFDictionaryRef? = null
        for (kind in listOf(kCGImageAuxiliaryDataTypeISOGainMap, kCGImageAuxiliaryDataTypeHDRGainMap)) {
            original = CGImageSourceCopyAuxiliaryDataInfoAtIndex(source, 0u, kind) ?: continue
            type = kind
            break
        }
        try {
            val metadata = original?.let { CFDictionaryGetValue(it, kCGImageAuxiliaryDataInfoMetadata) }
            val gains = (if (part != null) decodedGains(part.jpeg) else original?.let { auxiliaryGains(it) }) ?: return null
            val grey = gains.colorType == ColorType.GRAY_8
            val moved = try {
                PictureRenderer.renderGainMap(gains.asComposeImageBitmap(), stored, orientation, edits, output, part?.neutral ?: neutralOf(metadata))
            } finally {
                gains.close()
            }
            try {
                val skia = moved.asSkiaBitmap()
                val colorType = if (grey) ColorType.GRAY_8 else ColorType.BGRA_8888
                val rowBytes = skia.width * colorType.bytesPerPixel
                val pixels = skia.readPixels(ImageInfo(skia.width, skia.height, colorType, ColorAlphaType.OPAQUE, null), rowBytes, 0, 0)
                    ?: return null
                // ImageIO writes a gain map only with the metadata that says how to apply it.
                val auxiliary = if (original == null || metadata == null) null else movedInfo(original, skia.width, skia.height, rowBytes, grey, pixels)
                return MovedGainMap(type, pixels, skia.width, skia.height, grey, auxiliary)
            } finally {
                release(moved)
            }
        } finally {
            original?.let { CFRelease(it) }
        }
    }

    /**
     * The gain map JPEG [jpeg] decoded by Skia, grey where it has one channel, else in colour;
     * its values as they are, not colour managed, since they're gains, not colours. Null where
     * Skia can't read it.
     */
    private fun decodedGains(jpeg: ByteArray): Bitmap? {
        val codec = try {
            Codec.makeFromData(Data.makeFromBytes(jpeg))
        } catch (e: IllegalArgumentException) {
            return null
        }
        try {
            val colorType = if (codec.colorType == ColorType.GRAY_8) ColorType.GRAY_8 else ColorType.N32
            val bitmap = Bitmap()
            if (!bitmap.allocPixels(ImageInfo(codec.width, codec.height, colorType, ColorAlphaType.OPAQUE, null))) {
                bitmap.close()
                return null
            }
            codec.readPixels(bitmap)
            bitmap.setImmutable()
            return bitmap
        } finally {
            codec.close()
        }
    }

    /** The gain map's pixels in [info], ImageIO's auxiliary data, where it hands them over. */
    private fun auxiliaryGains(info: CFDictionaryRef): Bitmap? {
        val read = CFBridgingRelease(CFRetain(info)) as? Map<*, *> ?: return null
        val data = (read[AuxKeys.data] as? NSData)?.toByteArray() ?: return null
        val description = read[AuxKeys.description] as? Map<*, *> ?: return null
        fun number(key: String) = (description[key] as? NSNumber)?.intValue ?: 0
        val width = number(AuxKeys.WIDTH)
        val height = number(AuxKeys.HEIGHT)
        val rowBytes = number(AuxKeys.BYTES_PER_ROW)
        val colorType = when ((description[AuxKeys.PIXEL_FORMAT] as? NSNumber)?.unsignedIntValue) {
            AuxKeys.ONE_COMPONENT_8 -> ColorType.GRAY_8
            AuxKeys.BGRA_32 -> ColorType.BGRA_8888
            else -> return null
        }
        if (width <= 0 || height <= 0 || rowBytes * height > data.size) return null
        val bitmap = Bitmap()
        if (!bitmap.installPixels(ImageInfo(width, height, colorType, ColorAlphaType.OPAQUE, null), data, rowBytes)) {
            bitmap.close()
            return null
        }
        return bitmap
    }

    /**
     * A new copy of [original], a gain map's auxiliary data, holding [pixels] instead, of [width]
     * by [height] with [rowBytes] to a row, grey where [grey] says, else blue, green, red and
     * alpha; the caller releases it. It stays Core Foundation's throughout, as ImageIO wants its
     * metadata.
     */
    private fun movedInfo(original: CFDictionaryRef, width: Int, height: Int, rowBytes: Int, grey: Boolean, pixels: ByteArray): CFMutableDictionaryRef? {
        val description = CFDictionaryCreateMutableCopy(null, 0, CFDictionaryGetValue(original, kCGImageAuxiliaryDataInfoDataDescription)?.reinterpret())
            ?: return null
        try {
            description.put(AuxKeys.WIDTH, NSNumber(int = width))
            description.put(AuxKeys.HEIGHT, NSNumber(int = height))
            description.put(AuxKeys.BYTES_PER_ROW, NSNumber(int = rowBytes))
            description.put(AuxKeys.PIXEL_FORMAT, NSNumber(unsignedInt = if (grey) AuxKeys.ONE_COMPONENT_8 else AuxKeys.BGRA_32))
            val info = CFDictionaryCreateMutableCopy(null, 0, original) ?: return null
            CFDictionarySetValue(info, kCGImageAuxiliaryDataInfoDataDescription, description)
            info.put(AuxKeys.data, pixels.toNSData())
            return info
        } finally {
            CFRelease(description)
        }
    }

    /** [gains] as a JPEG of [quality], grey or in colour as it is; null where ImageIO can't write it. */
    private fun gainMapJpeg(gains: MovedGainMap, quality: Int): ByteArray? {
        val space = if (gains.grey) CGColorSpaceCreateDeviceGray() else CGColorSpaceCreateDeviceRGB()
        val rowBytes = if (gains.grey) gains.width else gains.width * 4
        val bitmapInfo = if (gains.grey) CGImageAlphaInfo.kCGImageAlphaNone.value else CGImageAlphaInfo.kCGImageAlphaNoneSkipFirst.value or kCGBitmapByteOrder32Little
        try {
            return gains.pixels.usePinned { pinned ->
                val provider = CGDataProviderCreateWithData(null, pinned.addressOf(0), gains.pixels.size.convert(), null) ?: return null
                try {
                    val image = CGImageCreate(
                        gains.width.convert(), gains.height.convert(), 8u, (if (gains.grey) 8u else 32u), rowBytes.convert(), space,
                        bitmapInfo, provider, null, false, CGColorRenderingIntent.kCGRenderingIntentDefault,
                    ) ?: return null
                    try {
                        val out = NSMutableData()
                        val outRef = CFBridgingRetain(out) ?: return null
                        val type = CFBridgingRetain(uniformType(MimeType.JPEG)) ?: return null
                        try {
                            val destination = CGImageDestinationCreateWithData(outRef.reinterpret(), type.reinterpret(), 1u, null) ?: return null
                            try {
                                withDictionary(mapOf(PhotoKeys.quality to NSNumber(double = quality / 100.0))) {
                                    CGImageDestinationAddImage(destination, image, it)
                                }
                                if (CGImageDestinationFinalize(destination)) out.toByteArray() else null
                            } finally {
                                CFRelease(destination)
                            }
                        } finally {
                            CFRelease(outRef)
                            CFRelease(type)
                        }
                    } finally {
                        CGImageRelease(image)
                    }
                } finally {
                    CGDataProviderRelease(provider)
                }
            }
        } finally {
            CGColorSpaceRelease(space)
        }
    }

    /**
     * The gain map value, for each channel, that leaves brightness alone, from an ISO gain map's
     * metadata as ImageIO gives it; zero for Apple's, whose zero is no gain.
     */
    private fun neutralOf(metadata: COpaquePointer?): IntArray {
        if (metadata == null) return IntArray(3)
        val packet = CGImageMetadataCreateXMPData(metadata.reinterpret(), null)?.let { data ->
            (CFBridgingRelease(data) as? NSData)?.toByteArray()?.let { XmpPacket.parse(it) }
        } ?: return IntArray(3)
        fun values(name: String) = packet.findAll(AuxKeys.NS_TONE_MAP, name).mapNotNull { it.trim().toDoubleOrNull() }
        val min = values("GainMapMin")
        val max = values("GainMapMax")
        val gamma = values("Gamma")
        if (min.isEmpty() || max.isEmpty()) return IntArray(3)
        return IntArray(3) { c ->
            PictureExtras.neutralOf(min[minOf(c, min.size - 1)], max[minOf(c, max.size - 1)], gamma.getOrNull(minOf(c, gamma.size - 1)) ?: 1.0)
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
     * upright and with the new size, and a new thumbnail where the original had one; with
     * [gainMap], ImageIO's kind of gain map and its auxiliary data, where there is one; and, for a
     * HEIF given [heifXmp], with that as its metadata, the EXIF's fields among it.
     */
    private fun encode(
        edited: ImageBitmap,
        source: CGImageSourceRef,
        format: MimeType,
        quality: Int,
        gainMap: Pair<CFStringRef?, CFMutableDictionaryRef>?,
        heifXmp: ByteArray?,
    ): ByteArray {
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
                val metadata = heifXmp?.let { xmp ->
                    val data = CFBridgingRetain(xmp.toNSData())
                    try {
                        CGImageMetadataCreateFromXMPData(data?.reinterpret())
                    } finally {
                        data?.let { CFRelease(it) }
                    }
                } ?: if (heifXmp != null) throw MediaException(MediaFailure.IoError, IllegalStateException("ImageIO can't read the XMP")) else null
                withCgImage(edited, opaque = format != MimeType.PNG) { image ->
                    if (metadata == null) {
                        withDictionary(properties) { CGImageDestinationAddImage(destination, image, it) }
                    } else {
                        try {
                            // The properties go along as options, from which ImageIO writes the EXIF.
                            withDictionary(properties) { CGImageDestinationAddImageAndMetadata(destination, image, metadata, it) }
                        } finally {
                            CFRelease(metadata)
                        }
                    }
                }
                gainMap?.let { (type, info) -> CGImageDestinationAddAuxiliaryDataInfo(destination, type, info) }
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

    /** The file at [path], whole. */
    private fun readFile(path: String): ByteArray = try {
        FileSystem.SYSTEM.read(path.toPath()) { readByteArray() }
    } catch (e: okio.FileNotFoundException) {
        throw MediaException(MediaFailure.NotFound, e)
    } catch (e: IOException) {
        throw MediaException(MediaFailure.IoError, e)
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

/** Sets [key] to [value] in this, as Core Foundation objects. */
private fun CFMutableDictionaryRef.put(key: Any, value: Any) {
    val keyRef = CFBridgingRetain(key)
    val valueRef = CFBridgingRetain(value)
    try {
        CFDictionarySetValue(this, keyRef, valueRef)
    } finally {
        keyRef?.let { CFRelease(it) }
        valueRef?.let { CFRelease(it) }
    }
}

/** A gain map moved with the picture it goes with. */
private class MovedGainMap(
    /** ImageIO's kind of gain map. */
    val type: CFStringRef?,
    /** Its pixels, a byte each where it's grey, else blue, green, red and an unused byte. */
    val pixels: ByteArray,
    /** How many pixels wide it is. */
    val width: Int,
    /** How many pixels high it is. */
    val height: Int,
    /** Whether it's one channel, the same gain for every colour. */
    val grey: Boolean,
    /**
     * The auxiliary data ImageIO writes it from, which whoever has this releases; null where
     * ImageIO gave no metadata to write it with.
     */
    val info: CFMutableDictionaryRef?,
)

/** Runs [use] on [map] as a Core Foundation dictionary, then releases it. */
private inline fun <T> withDictionary(map: Map<*, *>, use: (platform.CoreFoundation.CFDictionaryRef?) -> T): T {
    val dictionary: CFTypeRef? = CFBridgingRetain(map)
    try {
        return use(dictionary?.reinterpret())
    } finally {
        dictionary?.let { CFRelease(it) }
    }
}

/** ImageIO's keys for a gain map's auxiliary data, as the strings its dictionaries hold. */
private object AuxKeys {
    /** The gain map's pixels. */
    val data = key(kCGImageAuxiliaryDataInfoData)

    /** What the pixels are: their size, row length and format. */
    val description = key(kCGImageAuxiliaryDataInfoDataDescription)

    /** The gain map's metadata, which says how to apply it. */
    val metadata = key(kCGImageAuxiliaryDataInfoMetadata)

    /** The description's width. */
    const val WIDTH = "Width"

    /** The description's height. */
    const val HEIGHT = "Height"

    /** The description's bytes in a row. */
    const val BYTES_PER_ROW = "BytesPerRow"

    /** The description's pixel format, a Core Video format code. */
    const val PIXEL_FORMAT = "PixelFormat"

    /** Core Video's one byte a pixel, 'L008'. */
    const val ONE_COMPONENT_8 = 0x4C303038u

    /** Core Video's blue, green, red and alpha bytes, 'BGRA'. */
    const val BGRA_32 = 0x42475241u

    /** The namespace of an ISO gain map's metadata as ImageIO gives it. */
    const val NS_TONE_MAP = "http://ns.apple.com/HDRToneMap/1.0/"

    /** [ref], a constant of ImageIO's, as the string it is. */
    private fun key(ref: CFStringRef?): String = CFBridgingRelease(CFRetain(ref)) as String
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
