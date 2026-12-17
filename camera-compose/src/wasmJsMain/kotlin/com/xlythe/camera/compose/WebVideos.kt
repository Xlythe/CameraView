package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

@Composable
internal actual fun rememberPlatformVideos(): VideoPlatform = remember { WebVideos(MediaIo()) }

/** The browser's video exports, which this library doesn't write in the browser yet. */
internal class WebVideos(override val io: MediaIo) : VideoPlatform {
    override suspend fun codecs(): Set<VideoCodec> = emptySet()

    override suspend fun export(job: VideoJob, path: String, progress: (Float) -> Unit): MediaOrientation =
        throw MediaException(MediaFailure.NotImplemented)
}
