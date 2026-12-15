package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.unit.IntSize
import com.xlythe.camera.compose.media.DesktopLibrary
import com.xlythe.camera.compose.media.DesktopPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.io.File
import java.io.FileNotFoundException
import java.lang.management.ManagementFactory

@Composable
internal actual fun rememberPlatformPictures(): PicturePlatform = remember {
    DesktopPictures(MediaIo(library = DesktopPlatform.current()?.let { DesktopLibrary.create(it.os) }))
}

/**
 * Pictures on the desktop, through Skia, which Compose already brings: its codecs decode JPEG,
 * PNG, WebP, GIF and BMP and encode JPEG and PNG, and [PictureRenderer] draws the edit, as the
 * preview does. [ExifBlock] carries the EXIF across, as Skia's encoders write none. HEIF and RAW
 * pictures aren't read: no codec the desktop is sure to have reads them.
 *
 * A JPEG keeps its XMP, its HDR gain map and its motion photo's clip as [PictureExtras] reads them
 * and [EditedExtras] says an edit changes them: the gain map is decoded, moved with the picture and
 * encoded again with its own metadata. A PNG keeps neither, as it has no place for them.
 */
internal class DesktopPictures(
    /** Reads media as files, and writes the edited pictures. */
    override val io: MediaIo,
    /** How many bytes an edit's pictures may take. */
    private val memoryBudget: () -> Long = ::freeMemoryBudget,
) : PicturePlatform {
    override suspend fun storedSize(path: String, mimeType: MimeType): IntSize = withContext(Dispatchers.IO) {
        codecOf(read(path), mimeType).use { IntSize(it.width, it.height) }
    }

    override suspend fun decode(path: String, mimeType: MimeType, size: IntSize?): ImageBitmap =
        withContext(Dispatchers.Default) {
            val bytes = withContext(Dispatchers.IO) { read(path) }
            val decoded = codecOf(bytes, mimeType).use { codec ->
                val bitmap = Bitmap()
                val info = ImageInfo(codec.width, codec.height, ColorType.N32, ColorAlphaType.PREMUL, codec.colorSpace)
                if (!bitmap.allocPixels(info)) {
                    bitmap.close()
                    throw MediaException(MediaFailure.IoError, IllegalStateException("No memory for ${codec.width}x${codec.height}"))
                }
                try {
                    codec.readPixels(bitmap)
                } catch (e: IllegalArgumentException) {
                    bitmap.close()
                    throw MediaException(MediaFailure.IoError, e)
                }
                bitmap.setImmutable()
                bitmap.asComposeImageBitmap()
            }
            if (size == null || (size.width >= decoded.width && size.height >= decoded.height)) {
                decoded
            } else {
                PictureRenderer.scaled(decoded, size).also { release(decoded) }
            }
        }

    override suspend fun formats(): Set<MimeType> = setOf(MimeType.JPEG, MimeType.PNG)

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
        if (mimeType !in DECODED) throw MediaException(MediaFailure.NotImplemented)
        val source = withContext(Dispatchers.IO) { read(path) }
        val exif = ExifBlock.tiffIn(source)?.let { ExifBlock.read(it) }
        val extras = PictureExtras.read(source)

        // Turns and flips of a picture written in its own format change its orientation alone,
        // so the picture keeps every pixel as it was, and its gain map with it.
        if (edits.changesOnlyOrientation && format == mimeType && (ExifBlock.isJpeg(source) || ExifBlock.isPng(source))) {
            val turned = EditGeometry.combine(orientation, edits)
            val bytes = withContext(Dispatchers.Default) {
                val reoriented = ExifBlock.withExif(source, (exif ?: ExifBlock.empty()).reoriented(turned))
                // The clip turns with the picture or goes, so the XMP has to say which.
                if (extras.clip == null) reoriented else PictureExtras.withClip(reoriented, extras.xmp, EditedExtras.keptClip(extras.clip, edits))
            }
            return io.write(destination, format, turned, totalBytes = bytes.size.toLong()) { writer ->
                writer.write(bytes, 0, bytes.size)
            }
        }

        return withContext(Dispatchers.Default) {
            exportByRendering(path, mimeType, orientation, edits, destination, format, quality, memoryBudget()) { edited ->
                val encoded = encode(edited, format, quality)
                val primary = if (exif == null) encoded else ExifBlock.withExif(encoded, editedExif(exif, edited))
                if (format == MimeType.JPEG) withExtras(primary, extras, source, mimeType, orientation, edits, edited, quality) else primary
            }
        }
    }

    /**
     * [primary], the edited picture as a JPEG, with the XMP, gain map and clip of [extras], the
     * original's, as the edit leaves them.
     */
    private fun withExtras(
        primary: ByteArray,
        extras: PictureExtras,
        source: ByteArray,
        mimeType: MimeType,
        orientation: MediaOrientation,
        edits: PictureEdits,
        edited: ImageBitmap,
        quality: Int,
    ): ByteArray {
        if (extras.xmp == null && extras.gainMap == null && extras.clip == null) return primary
        val stored = codecOf(source, mimeType).use { IntSize(it.width, it.height) }
        val output = IntSize(edited.width, edited.height)
        val geometry = EditGeometry(stored.width, stored.height, orientation, edits)
        val xmp = extras.xmp?.let { EditedExtras.editedXmp(it, edits, geometry.uprightWidth, geometry.uprightHeight, output.width, output.height) }
        val gainMap = extras.gainMap?.let { part ->
            try {
                movedGainMap(part, stored, orientation, edits, output, quality) to part
            } catch (e: IllegalArgumentException) {
                // A gain map Skia can't read is left behind; the picture is still whole.
                null
            }
        }
        return PictureExtras.writeJpeg(primary, xmp, gainMap, EditedExtras.keptClip(extras.clip, edits))
    }

    /**
     * The gain map of [part] moved as the picture of [stored] pixels is by [edits] into [output]
     * pixels, encoded as a JPEG with as many channels as it had.
     */
    private fun movedGainMap(
        part: PictureExtras.GainMapPart,
        stored: IntSize,
        orientation: MediaOrientation,
        edits: PictureEdits,
        output: IntSize,
        quality: Int,
    ): ByteArray {
        val (decoded, grey) = Codec.makeFromData(Data.makeFromBytes(part.jpeg)).use { codec ->
            val bitmap = Bitmap()
            // No colour space, so its values are read as they are: they're gains, not colours.
            require(bitmap.allocPixels(ImageInfo(codec.width, codec.height, ColorType.N32, ColorAlphaType.PREMUL, null))) { "No memory for the gain map" }
            codec.readPixels(bitmap)
            bitmap.setImmutable()
            bitmap to (codec.colorType == ColorType.GRAY_8)
        }
        val moved = try {
            PictureRenderer.renderGainMap(decoded.asComposeImageBitmap(), stored, orientation, edits, output, part.neutral)
        } finally {
            decoded.close()
        }
        try {
            if (!grey) return encode(moved, MimeType.JPEG, quality)
            val skia = moved.asSkiaBitmap()
            val info = ImageInfo(skia.width, skia.height, ColorType.GRAY_8, ColorAlphaType.OPAQUE, null)
            val pixels = skia.readPixels(info, skia.width, 0, 0) ?: throw IllegalArgumentException("Skia can't read the gain map")
            return Bitmap().use { single ->
                require(single.installPixels(info, pixels, skia.width)) { "Skia can't hold the gain map" }
                Image.makeFromBitmap(single).use { image ->
                    val data = image.encodeToData(EncodedImageFormat.JPEG, quality) ?: throw IllegalArgumentException("Skia can't encode the gain map")
                    data.use { it.bytes }
                }
            }
        } finally {
            release(moved)
        }
    }

    /** [exif] for the edited picture: upright, its new size, and a thumbnail of it where there was one. */
    private fun editedExif(exif: ExifBlock, edited: ImageBitmap): ByteArray {
        val old = exif.thumbnail?.let { ExifBlock.jpegSize(it) }
        var longer = old?.let { maxOf(it.first, it.second) }?.coerceIn(MIN_THUMBNAIL, MAX_THUMBNAIL)
        while (true) {
            val thumbnail = longer?.let {
                val small = PictureRenderer.scaled(edited, PictureRenderer.thumbnailSize(IntSize(edited.width, edited.height), it))
                encode(small, MimeType.JPEG, THUMBNAIL_QUALITY)
            }
            val tiff = exif.edited(edited.width, edited.height, thumbnail)
            // A JPEG's EXIF segment holds at most 64 KiB, so a thumbnail too large to fit shrinks.
            if (tiff.size <= MAX_EXIF_BYTES || longer == null) return tiff
            longer = (longer / 2).takeIf { it >= MIN_THUMBNAIL }
        }
    }

    /** [picture] encoded as [format]. */
    private fun encode(picture: ImageBitmap, format: MimeType, quality: Int): ByteArray =
        Image.makeFromBitmap(picture.asSkiaBitmap()).use { image ->
            val encoded = image.encodeToData(
                if (format == MimeType.PNG) EncodedImageFormat.PNG else EncodedImageFormat.JPEG,
                quality,
            ) ?: throw MediaException(MediaFailure.IoError, IllegalStateException("Skia can't encode $format"))
            encoded.use { it.bytes }
        }

    /** A codec for [bytes], a picture of [mimeType]. */
    private fun codecOf(bytes: ByteArray, mimeType: MimeType): Codec {
        if (mimeType !in DECODED) throw MediaException(MediaFailure.NotImplemented)
        return try {
            // The codec holds the data it reads from as long as it lives.
            Codec.makeFromData(Data.makeFromBytes(bytes))
        } catch (e: IllegalArgumentException) {
            throw MediaException(MediaFailure.IoError, e)
        }
    }

    /** The file at [path], whole. */
    private fun read(path: String): ByteArray = try {
        File(path).readBytes()
    } catch (e: FileNotFoundException) {
        throw MediaException(MediaFailure.NotFound, e)
    } catch (e: java.io.IOException) {
        throw MediaException(MediaFailure.IoError, e)
    }

    private companion object {
        /** The formats Skia's codecs read. */
        val DECODED = setOf(MimeType.JPEG, MimeType.PNG, MimeType("image/webp"), MimeType("image/gif"), MimeType("image/bmp"))

        /** The quality a thumbnail is written at. */
        const val THUMBNAIL_QUALITY = 80

        /** The shortest a thumbnail's longer side is made. */
        const val MIN_THUMBNAIL = 32

        /** The longest a thumbnail's longer side is made, whatever the original's was. */
        const val MAX_THUMBNAIL = 512

        /** The most a JPEG's EXIF segment holds, less its marker, length and the EXIF prefix. */
        const val MAX_EXIF_BYTES = 0xFFFF - 2 - 6
    }
}

/**
 * How many bytes an edit's pictures may take: Skia's pictures are outside the Java heap, so half
 * the memory the system has free, or an eighth of all it has where that's more, as systems that
 * cache files in memory report little of it free.
 */
internal fun freeMemoryBudget(): Long {
    val system = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
        ?: return Runtime.getRuntime().maxMemory()
    return maxOf(system.freeMemorySize / 2, system.totalMemorySize / 8)
}
