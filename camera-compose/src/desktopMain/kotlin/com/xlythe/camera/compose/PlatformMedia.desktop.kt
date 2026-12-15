package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.xlythe.camera.compose.media.DesktopLibrary
import com.xlythe.camera.compose.media.DesktopMedia
import com.xlythe.camera.compose.media.DesktopPlatform

/**
 * GStreamer's media, which reads the desktop's Pictures and Videos folders for a
 * [MediaSource.Library] item.
 */
@Composable
internal actual fun rememberPlatformMedia(): MediaPlatform = remember {
    val library = DesktopPlatform.current()?.let { DesktopLibrary.create(it.os) }
    DesktopMedia(io = MediaIo(library = library))
}
