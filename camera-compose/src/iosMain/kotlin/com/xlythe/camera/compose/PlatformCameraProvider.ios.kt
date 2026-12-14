package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember

/**
 * AVFoundation's cameras, each session configured and run on a serial queue of the provider's
 * own and shown on the main queue. While the call stays in the composition, the provider follows
 * cameras as they come and go and the app as it becomes active, which is when a permission the
 * user changed is read again. The session closes its camera as the call leaves.
 */
@Composable
internal actual fun rememberPlatformCameraProvider(): CameraProvider {
    val provider = remember {
        IosCameraProvider(AvfCaptureSystem, dispatchQueue(SESSION_QUEUE), mainQueue)
    }
    DisposableEffect(provider) {
        provider.watch()
        onDispose { provider.unwatch() }
    }
    return provider
}

/** The label of the queue the cameras' sessions run on, as a crash report shows it. */
private const val SESSION_QUEUE = "com.xlythe.camera.compose.session"
