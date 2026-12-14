package com.xlythe.camera.compose

import android.Manifest
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Android's permission dialog, through an activity-result launcher registered with the
 * composition's activity, so the answer comes back even if the activity is recreated meanwhile.
 * Composed where there's no activity to register with, it's [PermissionPrompt.NONE]: asking
 * then returns the status as it stands.
 */
@Composable
internal actual fun rememberPermissionPrompt(provider: CameraProvider): PermissionPrompt {
    LocalActivityResultRegistryOwner.current ?: return PermissionPrompt.NONE
    val answer = remember { AtomicReference<CompletableDeferred<Unit>?>(null) }
    val left = remember { AtomicBoolean(false) }
    DisposableEffect(Unit) {
        onDispose {
            // The launcher goes with the composition, so a prompt it showed answers no one; the
            // status is read again instead.
            left.set(true)
            answer.getAndSet(null)?.complete(Unit)
        }
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // The status is read again from the provider, which also tells a refusal for good
        // from one that can be asked again.
        answer.getAndSet(null)?.complete(Unit)
    }
    return remember(launcher) {
        PermissionPrompt { permission ->
            if (left.get()) return@PermissionPrompt
            val waiting = CompletableDeferred<Unit>()
            answer.set(waiting)
            try {
                launcher.launch(
                    when (permission) {
                        Permission.CAMERA -> Manifest.permission.CAMERA
                        Permission.MICROPHONE -> Manifest.permission.RECORD_AUDIO
                    },
                )
            } catch (e: IllegalStateException) {
                // The composition has left, and with it the launcher's registration.
                answer.compareAndSet(waiting, null)
                return@PermissionPrompt
            }
            waiting.await()
        }
    }
}
