package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.xlythe.camera.compose.desktop.DesktopCameraProvider

/**
 * The desktop's prompt: macOS's camera and microphone prompt, and the camera portal's dialog in
 * a Linux sandbox. Windows has none an app can show, so asking there returns the status.
 */
@Composable
internal actual fun rememberPermissionPrompt(provider: CameraProvider): PermissionPrompt =
    remember(provider) {
        if (provider is DesktopCameraProvider) {
            PermissionPrompt { permission -> provider.request(permission) }
        } else {
            PermissionPrompt.NONE
        }
    }
