package com.xlythe.sample.multiplatform

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

/**
 * The Android app: the shared screen, drawn edge to edge under the system bars, whose icons are
 * light over the camera whatever the system's theme.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        // Started with the extra testCameras set, it runs on the library's test cameras.
        val testCameras = intent.getBooleanExtra("testCameras", false)
        setContent { CameraApp(testCameras) }
    }
}
