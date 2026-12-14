// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import android.Manifest
import androidx.annotation.MainThread
import androidx.annotation.RequiresPermission
import com.xlythe.compose.camera.capturePicture
import com.xlythe.compose.camera.recordVideo
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.CaptureResult
import java.io.File

@MainThread
suspend fun capturePictureEveryArgument() {
    read<CaptureResult>(stub<CameraView>().capturePicture(
        file = stub<File?>(),
    ))
}

@MainThread
suspend fun capturePictureRequiredArguments() {
    read<CaptureResult>(stub<CameraView>().capturePicture())
}

@RequiresPermission(Manifest.permission.RECORD_AUDIO)
@MainThread
suspend fun recordVideoEveryArgument() {
    read<CaptureResult>(stub<CameraView>().recordVideo(
        file = stub<File?>(),
    ))
}

@RequiresPermission(Manifest.permission.RECORD_AUDIO)
@MainThread
suspend fun recordVideoRequiredArguments() {
    read<CaptureResult>(stub<CameraView>().recordVideo())
}
