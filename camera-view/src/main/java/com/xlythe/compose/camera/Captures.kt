package com.xlythe.compose.camera

import android.Manifest
import androidx.annotation.MainThread
import androidx.annotation.RequiresPermission
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.CaptureResult
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Takes a picture and suspends until it is written or has failed. Given a [file], the picture is
 * written there; without one it is filed where the gallery looks, as [CameraView.takePicture]
 * does. With image confirmation on, it resumes once the picture is confirmed or rejected.
 *
 * Named apart from [CameraView.takePicture], which a call with the same arguments would reach
 * instead. Cancelling the call stops the wait, not the picture.
 *
 * ```
 * when (val result = cameraView.capturePicture()) {
 *     is CaptureResult.Success -> show(result.uri)
 *     is CaptureResult.Failure -> explain(result.error)
 * }
 * ```
 */
@MainThread
suspend fun CameraView.capturePicture(file: File? = null): CaptureResult =
    suspendCancellableCoroutine { continuation ->
        val listener = CameraView.OnCaptureResultListener { result -> continuation.resume(result) }
        if (file == null) takePicture(listener) else takePicture(file, listener)
    }

/**
 * Records a video and suspends until the recording ends, at [CameraView.stopRecording] or a
 * duration or size limit, and is written or has failed. Given a [file], the video is written
 * there; without one it is filed where the gallery looks, as [CameraView.startRecording] does.
 *
 * Cancelling the call stops the wait, not the recording, which [CameraView.stopRecording] ends.
 */
@MainThread
@RequiresPermission(Manifest.permission.RECORD_AUDIO)
suspend fun CameraView.recordVideo(file: File? = null): CaptureResult =
    suspendCancellableCoroutine { continuation ->
        val listener = CameraView.OnCaptureResultListener { result -> continuation.resume(result) }
        if (file == null) startRecording(listener) else startRecording(file, listener)
    }
