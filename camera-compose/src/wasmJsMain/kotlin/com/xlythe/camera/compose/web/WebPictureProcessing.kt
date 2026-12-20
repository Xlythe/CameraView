package com.xlythe.camera.compose.web

import com.xlythe.camera.compose.CaptureException
import com.xlythe.camera.compose.CaptureFailure
import com.xlythe.camera.compose.DecodedPicture
import com.xlythe.camera.compose.ExifBlock
import com.xlythe.camera.compose.MediaException
import com.xlythe.camera.compose.MediaFailure
import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.MimeType
import com.xlythe.camera.compose.PhotoMode
import com.xlythe.camera.compose.PictureProcessing
import com.xlythe.camera.compose.WebPictures
import com.xlythe.camera.compose.photo.ArgbPicture
import com.xlythe.camera.compose.photo.FaceFinder
import com.xlythe.camera.compose.photo.SubjectFinder
import com.xlythe.camera.compose.platformFileSystem
import com.xlythe.camera.compose.platformPictureFaces
import com.xlythe.camera.compose.platformPictureSubjects
import okio.IOException
import okio.Path.Companion.toPath
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * Reads and writes the pictures the session processes for a photo mode in the browser, through
 * Skia, as the page's other pictures are. A browser camera's pictures are stored upright, so
 * each decodes as it's shown; a processed one keeps the EXIF of the picture it was made from,
 * and says it was processed.
 */
internal object WebPictureProcessing : PictureProcessing {
    /** The platform's face detector, where the page has one. */
    override val faces: FaceFinder?
        get() = platformPictureFaces()

    /** The platform's person segmenter, where the page has one. */
    override val subjects: SubjectFinder?
        get() = platformPictureSubjects()

    override suspend fun decode(path: String): DecodedPicture {
        val bytes = read(path)
        val type = if (ExifBlock.isPng(bytes)) MimeType.PNG else MimeType.JPEG
        val image = try {
            WebPictures.decodePicture(bytes, type)
        } catch (e: MediaException) {
            throw CaptureException(CaptureFailure.SystemError(0), e)
        }
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        return DecodedPicture(ArgbPicture(image.width, image.height, pixels), MediaOrientation.NORMAL)
    }

    override suspend fun encode(picture: ArgbPicture, path: String, source: String, look: PhotoMode?) {
        val jpeg = jpegOf(picture)
        val taken = ExifBlock.fromPicture(read(source)) ?: ExifBlock.empty()
        val sceneType = when (look) {
            PhotoMode.NIGHT -> ExifBlock.SCENE_NIGHT
            PhotoMode.BACKGROUND_BLUR -> ExifBlock.SCENE_PORTRAIT
            else -> null
        }
        write(path, ExifBlock.withExif(jpeg, taken.processed(picture.width, picture.height, sceneType)))
    }

    /** [picture] as a JPEG at the quality the camera's own pictures have, with no metadata. */
    fun jpegOf(picture: ArgbPicture): ByteArray {
        val bgra = ByteArray(picture.width * picture.height * 4)
        for (i in 0 until picture.width * picture.height) {
            val pixel = picture.pixels[i]
            bgra[i * 4] = pixel.toByte()
            bgra[i * 4 + 1] = (pixel shr 8).toByte()
            bgra[i * 4 + 2] = (pixel shr 16).toByte()
            bgra[i * 4 + 3] = -1
        }
        val info = ImageInfo(picture.width, picture.height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        val image = Image.makeRaster(info, bgra, picture.width * 4)
        try {
            val data = image.encodeToData(EncodedImageFormat.JPEG, JPEG_QUALITY)
                ?: throw CaptureException(CaptureFailure.SystemError(0))
            return data.bytes
        } finally {
            image.close()
        }
    }

    /** The bytes of the page's file at [path]. */
    private fun read(path: String): ByteArray = try {
        platformFileSystem.read(path.toPath()) { readByteArray() }
    } catch (e: IOException) {
        throw CaptureException(CaptureFailure.SystemError(0), e)
    }

    /** Writes [bytes] into a new file at [path]. */
    private fun write(path: String, bytes: ByteArray) = try {
        platformFileSystem.write(path.toPath()) { write(bytes) }
    } catch (e: IOException) {
        throw CaptureException(CaptureFailure.WriteFailed(MediaFailure.IoError), e)
    }

    /** A JPEG's quality, from 0 to 100, as the browser's canvas writes a picture's. */
    private const val JPEG_QUALITY = 92
}
