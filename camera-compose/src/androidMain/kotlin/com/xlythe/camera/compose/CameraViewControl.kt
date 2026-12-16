package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * The controls of a camera camera-view has open, set through its [CameraView][view]'s own
 * setters on whichever backend it runs. camera-view keeps a setting made while its camera is
 * closed, as the system interrupting it closes it, for when it opens again, so they're set then
 * too.
 */
internal class CameraViewControl(
    /** The view whose camera is set. */
    private val view: BridgedCameraView,
    /** Whether the open this belongs to still has the view, so it may set the camera. */
    private val isCurrent: () -> Boolean,
    /** Tells the session what the camera can do now, after a change that can change it. */
    private val capabilitiesMayHaveChanged: () -> Unit,
) : CameraControl {
    override suspend fun setZoomRatio(ratio: Float): Float = onCamera {
        view.setZoomRatio(ratio)
        // Every backend reports the zoom it took at once: the old API's nearest step of its own.
        view.zoomRatio
    }

    override suspend fun setExposureCompensation(ev: Float) = onCamera {
        // The session keeps to the camera's steps, so this is the index it means.
        val step = view.exposureCompensationStep
        view.exposureCompensation = if (step > 0f) (ev / step).roundToInt() else 0
    }

    override suspend fun focusAt(framePoint: Offset): Boolean =
        withContext(Dispatchers.Main.immediate) {
            requireCurrent()
            suspendCancellableCoroutine { continuation ->
                val waiting = view.focusOn(framePoint) { locked ->
                    // Told once, and ignored where the caller has gone.
                    if (continuation.isActive) continuation.resume(locked)
                }
                if (!waiting && continuation.isActive) continuation.resume(false)
            }
        }

    override suspend fun setTorchEnabled(enabled: Boolean) = onCamera {
        view.isTorchEnabled = enabled
    }

    override suspend fun setFocusLocked(locked: Boolean) = onCamera { view.isFocusLocked = locked }

    override suspend fun setExposureLocked(locked: Boolean) = onCamera {
        view.isExposureLocked = locked
    }

    override suspend fun setLens(lens: CameraLens?) = onCamera {
        view.lens = lens?.let { wanted ->
            // The session takes only the camera's lenses, which are camera-view's by their ratios.
            view.lenses.firstOrNull { it.zoomRatio == wanted.zoomRatio }
                ?: throw ControlException(ControlFailure.Unavailable(UnavailableReason.Combination))
        }
        // A held lens rules out zooming, and letting go of it brings zooming back.
        capabilitiesMayHaveChanged()
    }

    override suspend fun setPhotoMode(mode: PhotoMode?) = onCamera {
        val wanted = mode?.toCameraView() ?: CameraView.PhotoMode.NONE
        // camera-view refuses a mode while frames are analyzed, which the session stops handing
        // out while one is on anyway.
        if (mode != null) view.stopFrameAnalysis()
        view.setPhotoMode(wanted)
        if (view.photoMode != wanted) {
            throw ControlException(ControlFailure.Unavailable(UnavailableReason.Combination))
        }
    }

    /** Runs [action] on the view, on the main thread, while this open still has it. */
    private suspend fun <T> onCamera(action: () -> T): T =
        withContext(Dispatchers.Main.immediate) {
            requireCurrent()
            action()
        }

    /** Throws [ControlFailure.CameraClosed] where another open has the view, or none does. */
    private fun requireCurrent() {
        if (!isCurrent()) throw ControlException(ControlFailure.CameraClosed)
    }
}

/** camera-view's number for this mode. */
internal fun PhotoMode.toCameraView(): Int = when (this) {
    PhotoMode.NIGHT -> CameraView.PhotoMode.NIGHT
    PhotoMode.HDR -> CameraView.PhotoMode.HDR
    PhotoMode.AUTO -> CameraView.PhotoMode.AUTO
    PhotoMode.FACE_RETOUCH -> CameraView.PhotoMode.FACE_RETOUCH
    PhotoMode.BACKGROUND_BLUR -> CameraView.PhotoMode.BACKGROUND_BLUR
}
