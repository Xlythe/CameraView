package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.unit.IntSize
import com.xlythe.camera.compose.web.BytesJs
import com.xlythe.camera.compose.web.WebVideoPlayer
import com.xlythe.camera.compose.web.toByteArray
import com.xlythe.camera.compose.web.videoFrameOf
import com.xlythe.camera.compose.web.withFileUrl
import kotlinx.coroutines.await
import kotlin.time.Duration

/** The browser's media: pictures through Skia, and videos through its own video element. */
@Composable
internal actual fun rememberPlatformMedia(): MediaPlatform = remember { WebMedia(MediaIo()) }

/** The browser's media, read from the page's files. */
internal class WebMedia(override val io: MediaIo) : MediaPlatform {
    override suspend fun picture(path: String, mimeType: MimeType, size: IntSize): ImageBitmap {
        val decoded = WebPictures.decodePicture(WebPictures.readPicture(path), mimeType)
        return if (size.width >= decoded.width && size.height >= decoded.height) {
            decoded
        } else {
            PictureRenderer.scaled(decoded, coverSize(IntSize(decoded.width, decoded.height), size))
                .also { decoded.asSkiaBitmap().close() }
        }
    }

    override suspend fun videoFrame(path: String, position: Duration, size: IntSize): ImageBitmap {
        val png = withFileUrl(path) { url ->
            videoFrameOf(url, position.inWholeMicroseconds / 1000.0, size.width, size.height)
                .await<BytesJs?>()?.toByteArray()
        } ?: throw MediaException(MediaFailure.IoError, IllegalStateException("The browser can't show $path"))
        return WebPictures.decodePicture(png, MimeType.PNG)
    }

    override fun openVideo(path: String, events: (VideoEvent) -> Unit): VideoPlayer =
        WebVideoPlayer(path, events)

    private companion object {
        /** The smallest size of [stored]'s shape that covers [size]. */
        fun coverSize(stored: IntSize, size: IntSize): IntSize {
            val scale = maxOf(size.width.toDouble() / stored.width, size.height.toDouble() / stored.height)
            return IntSize(
                maxOf(1, kotlin.math.ceil(stored.width * scale).toInt()),
                maxOf(1, kotlin.math.ceil(stored.height * scale).toInt()))
        }
    }
}
