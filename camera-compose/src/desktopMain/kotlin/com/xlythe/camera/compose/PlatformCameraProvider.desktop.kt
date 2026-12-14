package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import com.xlythe.camera.compose.desktop.rememberDesktopCameraProvider

/**
 * The desktop's cameras, through the GStreamer runtime the machine has, or none where it has
 * none. The device monitor runs while the call stays in the composition.
 */
@Composable
internal actual fun rememberPlatformCameraProvider(): CameraProvider =
    rememberDesktopCameraProvider()
