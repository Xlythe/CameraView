package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import com.xlythe.camera.compose.desktop.rememberDesktopCameraProvider

/**
 * The cameras GStreamer's device monitor lists on this machine, or none where it lists none or
 * the machine has no GStreamer runtime. The monitor runs while the call stays in the composition.
 */
@Composable
internal actual fun rememberPlatformCameraProvider(): CameraProvider =
    rememberDesktopCameraProvider()
