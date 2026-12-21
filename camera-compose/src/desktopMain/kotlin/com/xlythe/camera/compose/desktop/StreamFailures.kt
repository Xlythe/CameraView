package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraFailure
import com.xlythe.camera.compose.PermissionStatus

/**
 * What a camera pipeline's errors mean to the session. GStreamer's sources report the OS's
 * error as a GError code where it has one (v4l2src's EBUSY as GST_RESOURCE_ERROR_BUSY,
 * avfvideosrc's refused authorization as GST_RESOURCE_ERROR_NOT_AUTHORIZED), and otherwise
 * only in their text: errno's message on Linux, and the HRESULT on Windows.
 */
internal object StreamFailures {
    /** E_ACCESSDENIED: Windows's privacy settings refuse the camera. */
    const val E_ACCESSDENIED = 0x80070005.toInt()

    /** HRESULT_FROM_WIN32(ERROR_SHARING_VIOLATION): another app holds the camera. */
    const val E_SHARING_VIOLATION = 0x80070020.toInt()

    /** HRESULT_FROM_WIN32(ERROR_DEVICE_NOT_CONNECTED). */
    const val E_DEVICE_NOT_CONNECTED = 0x8007048F.toInt()

    /** MF_E_HW_MFT_FAILED_START_STREAMING: the camera is streaming for another app. */
    const val MF_E_HW_MFT_FAILED_START_STREAMING = 0xC00D3704.toInt()

    /** MF_E_VIDEO_RECORDING_DEVICE_INVALIDATED: the camera went away. */
    const val MF_E_VIDEO_RECORDING_DEVICE_INVALIDATED = 0xC00D3E85.toInt()

    /** MF_E_VIDEO_RECORDING_DEVICE_PREEMPTED: an app with priority took the camera. */
    const val MF_E_VIDEO_RECORDING_DEVICE_PREEMPTED = 0xC00D3E86.toInt()

    /** An HRESULT as Windows's GStreamer elements write one. */
    private val HRESULT = Regex("0x([0-9a-fA-F]{8})")

    /**
     * What [error] means, given that the camera permission stands at [permission]. A refusal
     * while the setting reads granted is a policy's, as on Android.
     */
    fun of(error: StreamError, permission: PermissionStatus): CameraFailure {
        val text = (error.message + "\n" + error.debug.orEmpty()).lowercase()
        val hresult = HRESULT.findAll(text).map { it.groupValues[1].toLong(16).toInt() }.toList()
        val resource = error.domain == StreamError.RESOURCE
        return when {
            // The stream's own, whose exception text may read like an OS error that isn't.
            error.domain == StreamError.FRAMES -> CameraFailure.SystemError(error.code)
            resource && error.code == StreamError.RESOURCE_NOT_AUTHORIZED ||
                E_ACCESSDENIED in hresult || "permission denied" in text ||
                "not authorized" in text || "access is denied" in text ->
                CameraFailure.PermissionDenied(
                    if (permission == PermissionStatus.GRANTED) PermissionStatus.RESTRICTED else permission)
            resource && error.code == StreamError.RESOURCE_BUSY ||
                "device or resource busy" in text || E_SHARING_VIOLATION in hresult ||
                MF_E_HW_MFT_FAILED_START_STREAMING in hresult ||
                MF_E_VIDEO_RECORDING_DEVICE_PREEMPTED in hresult -> CameraFailure.InUse
            resource && error.code == StreamError.RESOURCE_NOT_FOUND ||
                "no such device" in text || "no such file or directory" in text ||
                MF_E_VIDEO_RECORDING_DEVICE_INVALIDATED in hresult ||
                E_DEVICE_NOT_CONNECTED in hresult -> CameraFailure.Disconnected
            else -> CameraFailure.SystemError(hresult.firstOrNull() ?: error.code)
        }
    }

    /**
     * Whether [error], which the session hears as [failure], is the source's own limit rather
     * than the camera's, so another API that lists the same camera is worth trying: the camera
     * isn't busy, refused or gone; the element just couldn't stream it.
     */
    fun isTheSources(error: StreamError, failure: CameraFailure): Boolean =
        failure is CameraFailure.SystemError ||
            (error.domain == StreamError.STREAM && failure !is CameraFailure.PermissionDenied)
}
