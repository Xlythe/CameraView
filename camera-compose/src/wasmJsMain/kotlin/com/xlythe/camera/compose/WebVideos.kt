package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.xlythe.camera.compose.web.WebVideoExport
import com.xlythe.camera.compose.web.encodableVideo
import kotlinx.coroutines.await

@Composable
internal actual fun rememberPlatformVideos(): VideoPlatform = remember { WebVideos(MediaIo()) }

/**
 * The browser's video exports, decoded and encoded by its WebCodecs: H.264 in every current
 * browser but a few builds without an encoder, and HEVC where the browser has an HEVC encoder.
 */
internal class WebVideos(override val io: MediaIo) : VideoPlatform {
    override suspend fun codecs(): Set<VideoCodec> = VideoCodec.entries.filterTo(mutableSetOf()) {
        encodableVideo(PROBE_WIDTH, PROBE_HEIGHT, PROBE_RATE, it == VideoCodec.HEVC).await<JsString>().toString().isNotEmpty()
    }

    override suspend fun export(job: VideoJob, path: String, progress: (Float) -> Unit): MediaOrientation {
        WebVideoExport(job, path).run(progress)
        return MediaOrientation.NORMAL
    }

    private companion object {
        /** The size and rate a codec is asked about: a phone's usual recording. */
        const val PROBE_WIDTH = 1920
        const val PROBE_HEIGHT = 1080
        const val PROBE_RATE = 30.0
    }
}
