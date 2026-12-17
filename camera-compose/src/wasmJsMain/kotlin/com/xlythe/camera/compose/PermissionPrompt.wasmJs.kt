package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.xlythe.camera.compose.web.WebCameraProvider

/** The browser's prompt, which it shows as a page asks for a stream it may not use yet. */
@Composable
internal actual fun rememberPermissionPrompt(provider: CameraProvider): PermissionPrompt =
    remember(provider) {
        if (provider is WebCameraProvider) {
            PermissionPrompt { permission -> provider.request(permission) }
        } else {
            PermissionPrompt.NONE
        }
    }
