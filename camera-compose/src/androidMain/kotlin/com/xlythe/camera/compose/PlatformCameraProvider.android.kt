package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * camera-view's cameras, through one CameraView that runs while the composition's lifecycle is
 * started and lets go of its camera as the call leaves.
 */
@Composable
internal actual fun rememberPlatformCameraProvider(): CameraProvider {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val provider = remember(context, lifecycle) { CameraViewProvider(context, lifecycle) }
    DisposableEffect(provider) {
        provider.start()
        onDispose { provider.release() }
    }
    return provider
}
