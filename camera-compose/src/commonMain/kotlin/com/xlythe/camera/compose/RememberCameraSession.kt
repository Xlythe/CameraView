package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A [CameraSession] that lasts as long as this call stays in the composition: the same session
 * through every recomposition, and its camera closed, once, as the call leaves. A [Viewfinder]
 * shows it wherever it's passed, and showing it nowhere for a while leaves the camera open; where
 * the platform streams only into a viewfinder on screen, as Android does, the session stays
 * [CameraSessionState.Interrupted] for [InterruptionReason.NOT_SHOWN] meanwhile.
 */
@Composable
public fun rememberCameraSession(): CameraSession {
    val provider = LocalCameraProvider.current ?: rememberPlatformCameraProvider()
    // Keyed, so that a new platform gets a new session, and the old one's scope, which is the
    // composition's, ends and closes its camera.
    return key(provider) {
        val scope = rememberCoroutineScope()
        val prompt = rememberPermissionPrompt(provider)
        remember(scope, prompt) { CameraSession(provider, scope, prompt) }
    }
}

/**
 * Cameras that [rememberCameraSession] opens in place of the platform's, which a test provides
 * as a fake. Static: it's read once per session. Null, the default, for the platform's own.
 */
internal val LocalCameraProvider: ProvidableCompositionLocal<CameraProvider?> =
    staticCompositionLocalOf { null }

/**
 * The cameras of the platform this runs on, for as long as the call stays in the composition:
 * on Android, camera-view's; [NoCameras] on a platform this library doesn't reach yet.
 */
@Composable
internal expect fun rememberPlatformCameraProvider(): CameraProvider

/**
 * The cameras of a platform this library doesn't reach yet: none, so an open fails as
 * [CameraFailure.NotFound] rather than crashing. Permissions read as granted, because there's
 * nothing for an app to ask for.
 */
internal object NoCameras : CameraProvider {
    /** Granted, and never changing. */
    private val granted = MutableStateFlow(PermissionStatus.GRANTED)

    override val cameras: StateFlow<List<CameraInfo>> = MutableStateFlow(emptyList())

    override fun permissionStatus(permission: Permission): StateFlow<PermissionStatus> = granted

    override fun open(
        camera: CameraInfo,
        format: CameraFormat?,
        callback: CameraCallback,
    ): PendingOpen {
        callback.onFailed(CameraFailure.NotFound)
        return PendingOpen {}
    }
}
