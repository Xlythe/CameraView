package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.unit.IntSize
import okio.FileNotFoundException
import okio.IOException
import okio.Path.Companion.toPath
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.impl.Managed

@Composable
internal actual fun rememberPlatformPictures(): PicturePlatform = remember { WebPictures(MediaIo()) }

/**
 * The browser's pictures, through Skia, which Compose brings to the page: JPEG and PNG decoded
 * and encoded as the desktop's are, edited by [PictureRenderer], with [ExifBlock] carrying the
 * EXIF across, as Skia's encoders write none.
 */
internal class WebPictures(override val io: MediaIo) : PicturePlatform {
    override suspend fun storedSize(path: String, mimeType: MimeType): IntSize =
        codecOf(readPicture(path), mimeType).using { IntSize(it.width, it.height) }

    override suspend fun decode(path: String, mimeType: MimeType, size: IntSize?): ImageBitmap {
        val decoded = decodePicture(readPicture(path), mimeType)
        return if (size == null || (size.width >= decoded.width && size.height >= decoded.height)) {
            decoded
        } else {
            PictureRenderer.scaled(decoded, size).also { release(decoded) }
        }
    }

    override suspend fun formats(): Set<MimeType> = DECODED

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
        if (mimeType !in DECODED || format !in DECODED) throw MediaException(MediaFailure.NotImplemented)
        val source = readPicture(path)
        val exif = ExifBlock.tiffIn(source)?.let { ExifBlock.read(it) }
        // Turns and flips of a picture written in its own format change its orientation alone.
        if (edits.changesOnlyOrientation && format == mimeType) {
            val turned = EditGeometry.combine(orientation, edits)
            val bytes = ExifBlock.withExif(source, (exif ?: ExifBlock.empty()).reoriented(turned))
            return io.write(destination, format, turned, totalBytes = bytes.size.toLong()) { writer ->
                writer.write(bytes, 0, bytes.size)
            }
        }
        return exportByRendering(path, mimeType, orientation, edits, destination, format, quality, MEMORY_BUDGET) { edited ->
            val encoded = encodePicture(edited, format, quality)
            if (exif == null) encoded else ExifBlock.withExif(encoded, exif.edited(edited.width, edited.height, null))
        }
    }

    internal companion object {
        /** The formats Skia decodes and encodes here. */
        val DECODED: Set<MimeType> = setOf(MimeType.JPEG, MimeType.PNG)

        /**
         * The bytes an edit may take: a page's memory grows to 4 GiB in WebAssembly, and a
         * browser gives a tab about half that.
         */
        const val MEMORY_BUDGET = 1L shl 30

        /** The bytes of the picture at [path] in the page's files. */
        fun readPicture(path: String): ByteArray = try {
            platformFileSystem.read(path.toPath()) { readByteArray() }
        } catch (e: FileNotFoundException) {
            throw MediaException(MediaFailure.NotFound, e)
        } catch (e: IOException) {
            throw MediaException(MediaFailure.IoError, e)
        }

        /** [bytes] decoded whole, as they're stored. */
        fun decodePicture(bytes: ByteArray, mimeType: MimeType): ImageBitmap =
            codecOf(bytes, mimeType).using { codec ->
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

        /** [picture] encoded as [format] at [quality], from 0 to 100. */
        fun encodePicture(picture: ImageBitmap, format: MimeType, quality: Int): ByteArray {
            val type = if (format == MimeType.PNG) EncodedImageFormat.PNG else EncodedImageFormat.JPEG
            return Image.makeFromBitmap(picture.asSkiaBitmap()).using { image ->
                val data = image.encodeToData(type, quality)
                    ?: throw MediaException(MediaFailure.IoError, IllegalStateException("Skia can't encode $format"))
                data.using { it.bytes }
            }
        }

        /** A decoder for [bytes], which it holds as long as it lives. */
        private fun codecOf(bytes: ByteArray, mimeType: MimeType): Codec {
            if (mimeType !in DECODED) throw MediaException(MediaFailure.NotImplemented)
            return try {
                Codec.makeFromData(Data.makeFromBytes(bytes))
            } catch (e: IllegalArgumentException) {
                throw MediaException(MediaFailure.IoError, e)
            }
        }
    }
}

/** Runs [block] with this Skia object, and frees it after: Skia's objects here aren't closeable. */
private inline fun <T : Managed, R> T.using(block: (T) -> R): R = try {
    block(this)
} finally {
    close()
}
