package com.xlythe.compose.camera

import android.Manifest
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader
import com.xlythe.view.camera.v2.FakeCamera2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** The camera's keys, reached through the controller from a composition. */
@RunWith(RobolectricTestRunner::class)
// At API 34 for the reason CameraComposableTest gives.
@Config(sdk = [34],
        shadows = [ShadowAvailableTextureView::class, ShadowInjectableImageReader::class])
class CameraKeysComposeTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun setUp() {
        Shadows.shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        FakeCamera2.addBackAndFrontCameras(RuntimeEnvironment.getApplication())
    }

    /** The volume keys stay the system's until the controller turns them on. */
    @Test
    fun theControllerTurnsTheVolumeKeysOn() {
        val controller = composeCamera()
        assertFalse("off at first", controller.dispatchKeyEvent(volumeDown()))

        controller.setVolumeKeysEnabled(true)

        assertTrue(cameraView().isVolumeKeysEnabled)
        assertTrue("the camera takes the key", controller.dispatchKeyEvent(volumeDown()))
    }

    /** What a hold does reaches the camera in the view's own terms. */
    @Test
    fun theControllerSetsTheHoldAction() {
        val controller = composeCamera()

        controller.setKeyHoldAction(KeyHoldAction.BURST)

        assertEquals(CameraView.KeyHoldAction.BURST, cameraView().keyHoldAction)
    }

    private fun composeCamera(): CameraController {
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(controller = controller) }
        compose.waitForIdle()
        return requireNotNull(controller.value)
    }

    private fun cameraView(): CameraView =
        requireNotNull(find(compose.activity.window.decorView)) { "no CameraView composed" }

    private fun find(view: View): CameraView? {
        if (view is CameraView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                find(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun volumeDown() = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)
}
