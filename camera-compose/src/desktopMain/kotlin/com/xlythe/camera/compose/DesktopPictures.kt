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

        // Turns and flips of a picture written in its own format change its orientation alone,
        // so the picture keeps every pixel as it was.
        if (edits.changesOnlyOrientation && format == mimeType && (ExifBlock.isJpeg(source) || ExifBlock.isPng(source))) {
            val turned = EditGeometry.combine(orientation, edits)
            val bytes = withContext(Dispatchers.Default) {
                ExifBlock.withExif(source, (exif ?: ExifBlock.empty()).reoriented(turned))
            }
            return io.write(destination, format, turned, totalBytes = bytes.size.toLong()) { writer ->
                writer.write(bytes, 0, bytes.size)
            }
        }

        return withContext(Dispatchers.Default) {
            exportByRendering(path, mimeType, orientation, edits, destination, format, quality, memoryBudget()) { edited ->
                val encoded = encode(edited, format, quality)
                if (exif == null) encoded else ExifBlock.withExif(encoded, editedExif(exif, edited))
            }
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
