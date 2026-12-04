package com.xlythe.view.camera.test

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.xlythe.compose.camera.CameraSettings
import com.xlythe.compose.camera.LensFacing
import com.xlythe.view.camera.CameraView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Hoisted Compose camera settings survive the activity being recreated, and the camera that opens
 * in the new activity follows them: the front lens, a zoom and, where the camera can take one,
 * motion photos.
 *
 * The front lens is the point, since a camera that came back on the default lens is what an
 * unsaved setting looks like. A device without one, such as CI's managed emulators, skips.
 */
@RunWith(AndroidJUnit4::class)
class CameraSettingsRecreationDeviceTest {
    @get:Rule
    val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    @Test
    fun theSettingsAndTheCameraSurviveRecreation() {
        DeviceState.assumeATestableCamera()
        Assume.assumeTrue("this device has no front camera",
            ApplicationProvider.getApplicationContext<Context>().packageManager
                .hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT))

        ActivityScenario.launch(ComposeCameraTestActivity::class.java).use { scenario ->
            awaitOpen(scenario)
            // Asked of the open camera too: an emulator started without a front camera can
            // still declare the feature.
            var hasFront = false
            scenario.onActivity { hasFront = it.controller!!.state!!.hasFrontFacingCamera }
            Assume.assumeTrue("this device has no front camera to open", hasFront)
            var before: CameraSettings? = null
            var zoom = 1f
            var motionPhoto = false
            scenario.onActivity { activity ->
                val settings = activity.settings!!
                settings.lensFacing = LensFacing.FRONT
                before = settings
            }
            awaitOpen(scenario) { it.lensFacing == CameraView.LensFacing.FRONT }
            scenario.onActivity { activity ->
                // Asked of the front camera, now that it is the one open.
                val camera = requireCameraView(activity)
                zoom = camera.maxZoomRatio.coerceAtMost(ZOOM)
                motionPhoto = camera.isMotionPhotoSupported
                activity.settings!!.zoomRatio = zoom
                activity.settings!!.motionPhotoEnabled = motionPhoto
            }
            awaitOpen(scenario) { it.zoomRatio == zoom && it.isMotionPhotoEnabled == motionPhoto }

            scenario.recreate()

            awaitOpen(scenario)
            scenario.onActivity { activity ->
                val after = activity.settings!!
                assertNotSame("a new activity, with settings restored from the saved state",
                    before, after)
                assertEquals(LensFacing.FRONT, after.lensFacing)
                assertEquals(zoom, after.zoomRatio!!, 0.01f)
                assertEquals(motionPhoto, after.motionPhotoEnabled)

                val camera = requireCameraView(activity)
                assertEquals("the camera reopened on the front lens",
                    CameraView.LensFacing.FRONT, camera.lensFacing)
                assertEquals("at the zoom it had", zoom, camera.zoomRatio, 0.01f)
                assertEquals(motionPhoto, camera.isMotionPhotoEnabled)
                assertTrue("the controller reports the front lens",
                    activity.controller!!.state!!.isUsingFrontFacingCamera)
            }
        }
    }

    /** Waits for the activity's camera to be open, report itself, and satisfy [condition]. */
    private fun awaitOpen(scenario: ActivityScenario<ComposeCameraTestActivity>,
            condition: (CameraView) -> Boolean = { true }) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
        var done = false
        while (!done && System.currentTimeMillis() < deadline) {
            scenario.onActivity { activity ->
                val camera = findCameraView(activity.window.decorView)
                done = camera != null && camera.isOpen && activity.controller?.state != null
                        && condition(camera)
            }
            if (!done) {
                Thread.sleep(POLL_MILLIS)
            }
        }
        assertTrue("the camera did not open as asked " + DeviceState.whyTheCameraMightNotOpen(),
            done)
    }

    private fun requireCameraView(activity: ComposeCameraTestActivity): CameraView {
        val camera = findCameraView(activity.window.decorView)
        assertNotNull("the composition should hold a CameraView", camera)
        return camera!!
    }

    private fun findCameraView(view: View): CameraView? {
        if (view is CameraView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findCameraView(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private companion object {
        /** The zoom asked for, or the front camera's furthest if it stops short of it. */
        const val ZOOM = 2f

        /** How long the camera may take to open, which an emulator can need most of. */
        const val TIMEOUT_MILLIS = 30_000L

        /** How often the camera is asked whether it is open yet. */
        const val POLL_MILLIS = 100L
    }
}
