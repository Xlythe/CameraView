package com.xlythe.camera.compose

import androidx.compose.runtime.Composable

/** None yet: this library doesn't reach this platform's cameras yet. */
@Composable
internal actual fun rememberPlatformCameraProvider(): CameraProvider = NoCameras
