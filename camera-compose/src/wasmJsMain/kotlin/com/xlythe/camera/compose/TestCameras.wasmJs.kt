package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import com.xlythe.camera.compose.web.DownloadsLibrary
import com.xlythe.camera.compose.web.WebSyntheticVideo
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * Test cameras whose frames the library makes, for a page on a machine with no camera: pictures
 * encoded by Skia, as the app's own pictures are drawn.
 */
@Composable
internal actual fun rememberTestCameraProvider(): CameraProvider {
    val provider = remember { SyntheticCameraProvider(WebSyntheticMedia, DownloadsLibrary()) }
    DisposableEffect(provider) {
        onDispose { provider.close() }
    }
    return provider
}

/**
 * The test cameras' encoders in the browser: Skia for pictures, and WebCodecs for recordings,
 * whose encoder takes frames as fast as they're made.
 */
internal object WebSyntheticMedia : SyntheticMedia {
    override val pictureFormats: Set<PictureFormat> = setOf(PictureFormat.JPEG, PictureFormat.PNG)

    override val videoType: MimeType = MimeType.MP4

    override fun encodePicture(
        bgra: ByteArray,
        width: Int,
        height: Int,
        format: PictureFormat,
    ): ByteArray {
        val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        val image = Image.makeRaster(info, bgra, width * 4)
        try {
            val encoded = when (format) {
                PictureFormat.PNG -> image.encodeToData(EncodedImageFormat.PNG)
                else -> image.encodeToData(EncodedImageFormat.JPEG, JPEG_QUALITY)
            }
            return checkNotNull(encoded) { "Skia couldn't encode a $format" }.bytes
        } finally {
            image.close()
        }
    }

    override fun startVideo(
        path: String,
        width: Int,
        height: Int,
        frameRate: Int,
        location: GeoLocation?,
    ): SyntheticVideo = WebSyntheticVideo(path, width, height, frameRate, location)

    /** A JPEG's quality, from 0 to 100, as the other platforms' test cameras write. */
    private const val JPEG_QUALITY = 95
}
