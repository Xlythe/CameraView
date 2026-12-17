package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import com.xlythe.camera.compose.web.WebCameraProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * The browser's cameras, through the Media Capture API, listed for as long as the call stays in
 * the composition.
 */
@Composable
internal actual fun rememberPlatformCameraProvider(): CameraProvider {
    val scope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Default) }
    DisposableEffect(scope) { onDispose { scope.cancel() } }
    return remember(scope) { WebCameraProvider(scope) }
}
