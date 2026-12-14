package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.requestAccessForMediaType
import kotlin.coroutines.resume

/**
 * iOS's camera and microphone prompt, through AVFoundation. iOS shows it only while the
 * permission is undecided, and ends an app that asks without the Info.plist key saying why.
 */
@Composable
internal actual fun rememberPermissionPrompt(provider: CameraProvider): PermissionPrompt =
    remember { accessPrompt(AvfAccess) }

/** Asks iOS for access to a media type; AVFoundation's, or a test's fake. */
internal fun interface AccessRequester {
    /** Asks for [permission], and calls [answered], from any thread, once the user has. */
    fun request(permission: Permission, answered: (granted: Boolean) -> Unit)
}

/** AVFoundation's requestAccessForMediaType. */
internal object AvfAccess : AccessRequester {
    override fun request(permission: Permission, answered: (granted: Boolean) -> Unit) {
        val type = when (permission) {
            Permission.CAMERA -> AVMediaTypeVideo
            Permission.MICROPHONE -> AVMediaTypeAudio
        }
        AVCaptureDevice.requestAccessForMediaType(type) { granted -> answered(granted) }
    }
}

/**
 * A prompt that asks [requester] and waits for its answer. The answer itself is read afterwards
 * from the provider, so a cancelled wait loses nothing.
 */
internal fun accessPrompt(requester: AccessRequester): PermissionPrompt =
    PermissionPrompt { permission ->
        suspendCancellableCoroutine { continuation ->
            requester.request(permission) { continuation.resume(Unit) }
        }
    }
