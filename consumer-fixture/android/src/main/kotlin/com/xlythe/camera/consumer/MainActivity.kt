package com.xlythe.camera.consumer

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

/** Shows [CameraScreen] once the camera permission is answered, whichever way. */
class MainActivity : ComponentActivity() {
    /** Asks for the camera, then shows the screen. */
    private val askForCamera =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { show() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val camera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
        if (camera == PackageManager.PERMISSION_GRANTED) {
            show()
        } else {
            askForCamera.launch(Manifest.permission.CAMERA)
        }
    }

    private fun show() = setContent { CameraScreen() }
}
