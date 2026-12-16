package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CaptureException
import com.xlythe.camera.compose.CaptureFailure
import com.xlythe.camera.compose.DecodedPicture
import com.xlythe.camera.compose.MediaOrientation
import com.xlythe.camera.compose.PhotoMode
import com.xlythe.camera.compose.PictureProcessing
import com.xlythe.camera.compose.media.ExifMetadata
import com.xlythe.camera.compose.media.ExifWriter
import com.xlythe.camera.compose.media.StillEncoder
import com.xlythe.camera.compose.media.writeNew
import com.xlythe.camera.compose.photo.ArgbPicture
import com.xlythe.camera.compose.photo.FaceFinder
import com.xlythe.camera.compose.photo.SubjectFinder
import com.xlythe.camera.compose.platformPictureFaces
import com.xlythe.camera.compose.platformPictureSubjects
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageOutputStream

/**
 * Reads and writes the pictures the session processes for a photo mode on the desktop, with the
 * JDK's own JPEG codec. A desktop camera's pictures are stored upright, so each decodes as it's
 * shown; a processed one carries the EXIF the camera wrote into the picture it was made from,
 * which [exifOf] remembers.
 */
internal class DesktopPictureProcessing(
    /** The EXIF the camera wrote into the picture at a path, where it wrote one there lately. */
    private val exifOf: (path: String) -> ExifMetadata?,
) : PictureProcessing {
    /** YuNet's face detector through ONNX Runtime, where the app added both. */
    override val faces: FaceFinder?
        get() = platformPictureFaces()

    /** PP-HumanSeg's person matte through ONNX Runtime, where the app added both. */
    override val subjects: SubjectFinder?
        get() = platformPictureSubjects()

    override suspend fun decode(path: String): DecodedPicture = withContext(Dispatchers.IO) {
        val image = ImageIO.read(File(path))
            ?: throw CaptureException(CaptureFailure.SystemError(0))
        val width = image.width
        val height = image.height
        val pixels = image.getRGB(0, 0, width, height, null, 0, width)
        DecodedPicture(ArgbPicture(width, height, pixels), MediaOrientation.NORMAL)
    }

    override suspend fun encode(
        picture: ArgbPicture,
        path: String,
        source: String,
        look: PhotoMode?,
    ) {
        val bytes = withContext(Dispatchers.Default) {
            val jpeg = jpegOf(picture, StillEncoder.DEFAULT_QUALITY)
            val taken = exifOf(source) ?: return@withContext jpeg
            val exif = taken.copy(
                orientation = MediaOrientation.NORMAL,
                width = picture.width,
                height = picture.height,
                processed = true,
                sceneCaptureType = sceneTypeOf(look),
            )
            ExifWriter.intoJpeg(jpeg, ExifWriter.tiff(exif))
        }
        writeNew(path, bytes)
    }

    internal companion object {
        /** EXIF's scene capture type for a picture processed in [look], or null for standard. */
        fun sceneTypeOf(look: PhotoMode?): Int? = when (look) {
            PhotoMode.NIGHT -> SCENE_NIGHT
            PhotoMode.BACKGROUND_BLUR -> SCENE_PORTRAIT
            else -> null
        }

        /** [picture] as a baseline JPEG at [quality], 0 to 100, with no metadata. */
        fun jpegOf(picture: ArgbPicture, quality: Int): ByteArray {
            val image = BufferedImage(picture.width, picture.height, BufferedImage.TYPE_INT_RGB)
            image.setRGB(0, 0, picture.width, picture.height, picture.pixels, 0, picture.width)
            val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
            val out = ByteArrayOutputStream()
            try {
                MemoryCacheImageOutputStream(out).use { stream ->
                    writer.output = stream
                    val param = writer.defaultWriteParam.apply {
                        compressionMode = ImageWriteParam.MODE_EXPLICIT
                        compressionQuality = quality.coerceIn(0, 100) / 100f
                    }
                    writer.write(null, IIOImage(image, null, null), param)
                }
            } finally {
                writer.dispose()
            }
            return out.toByteArray()
        }

        /** EXIF's scene capture type for a portrait. */
        private const val SCENE_PORTRAIT = 2

        /** EXIF's scene capture type for a night scene. */
        private const val SCENE_NIGHT = 3
    }
}
