package com.xlythe.camera.compose

import androidx.compose.runtime.Composable

/**
 * The system's own prompt for a permission, which [CameraSession.requestPermission] shows. Each
 * platform has its own; where a platform has none, or can't show it from where it's composed,
 * it's [NONE].
 */
internal fun interface PermissionPrompt {
    /**
     * Shows the prompt for [permission] and returns once the user has answered it or the system
     * has dismissed it. Where the prompt can't be shown, it returns at once. The answer is read
     * afterwards from the [CameraProvider], whose status is the platform's word on it.
     */
    suspend fun show(permission: Permission)

    companion object {
        /** No prompt: asking changes nothing. */
        val NONE: PermissionPrompt = PermissionPrompt {}
    }
}

/**
 * The prompt for the platform this runs on, for as long as the call stays in the composition,
 * for [provider]'s permissions: on Android, an activity-result launcher registered with the
 * composition's activity.
 */
@Composable
internal expect fun rememberPermissionPrompt(provider: CameraProvider): PermissionPrompt
