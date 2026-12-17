package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import com.xlythe.camera.compose.desktop.rememberDesktopCameraProvider
import com.xlythe.camera.compose.desktop.rememberTestPatternProvider

/**
 * The cameras GStreamer's device monitor lists on this machine, or none where it lists none or
 * the machine has no GStreamer runtime. The monitor runs while the call stays in the composition.
 */
@Composable
internal actual fun rememberPlatformCameraProvider(): CameraProvider =
    rememberDesktopCameraProvider()

/**
 * GStreamer's test patterns as cameras, through the pipelines a webcam streams, captures and
 * records through, or none where the machine has no GStreamer runtime.
 */
@Composable
internal actual fun rememberTestCameraProvider(): CameraProvider = rememberTestPatternProvider()
