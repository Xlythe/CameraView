package com.xlythe.view.camera.test

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.RequiresPermission
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.core.content.ContextCompat
import com.xlythe.compose.camera.Camera
import com.xlythe.compose.camera.CameraController
import com.xlythe.compose.camera.CameraSettings
import com.xlythe.compose.camera.rememberCameraController
import com.xlythe.compose.camera.rememberCameraSettings

/**
 * Shows the Compose camera with hoisted settings, for the device test that recreates it. What the
 * composition remembers is kept here for the test to read; a recreation makes a new activity,
 * which restores its own.
 */
class ComposeCameraTestActivity : ComponentActivity() {
    /** The settings this activity's composition remembers, null until it first composes. */
    var settings: CameraSettings? = null
        private set

    /** The controller this activity's composition remembers, null until it first composes. */
    var controller: CameraController? = null
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOnTopOfEverything()
        // The test grants the permission before it launches this.
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            setContent { CameraUnderTest() }
        }
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    @Composable
    private fun CameraUnderTest() {
        val settings = rememberCameraSettings()
        val controller = rememberCameraController()
        this.settings = settings
        this.controller = controller
        // Filled by hand: the library itself has no compose-foundation for fillMaxSize.
        Camera(settings = settings, controller = controller, modifier = Modifier.layout { measurable, constraints ->
            val placeable = measurable.measure(
                Constraints.fixed(constraints.maxWidth, constraints.maxHeight))
            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        })
    }

    /** Turns the screen on and past a swipe keyguard, as [CameraTestActivity] does. */
    private fun showOnTopOfEverything() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            getSystemService(KeyguardManager::class.java)?.requestDismissKeyguard(this, null)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                    or WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
        }
    }
}
