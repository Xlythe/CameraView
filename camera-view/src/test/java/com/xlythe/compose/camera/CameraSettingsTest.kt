package com.xlythe.compose.camera

import android.Manifest
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView
import com.xlythe.view.camera.shadow.ShadowConcurrentCameraManager
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader
import com.xlythe.view.camera.v2.Camera2Module
import com.xlythe.view.camera.v2.FakeCamera2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File

/**
 * Hoisted camera settings: saved across a recreation, pushed to the camera when they change, and
 * written back when the camera changes them itself.
 */
@RunWith(RobolectricTestRunner::class)
// At API 34 for the reason CameraComposableTest gives: Compose's own view needs a call the
// platform removed afterwards.
@Config(sdk = [34],
        shadows = [ShadowAvailableTextureView::class, ShadowInjectableImageReader::class])
class CameraSettingsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun setUp() {
        Shadows.shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        FakeCamera2.addBackAndFrontCameras(RuntimeEnvironment.getApplication())
    }

    /** Every setting survives the activity being recreated, and the first values are set once. */
    @Test
    fun theSettingsSurviveRecreation() {
        val restoration = StateRestorationTester(compose)
        val inits = mutableIntStateOf(0)
        var settings: CameraSettings? = null
        restoration.setContent {
            settings = rememberCameraSettings {
                inits.intValue++
                lensFacing = LensFacing.FRONT
            }
        }
        val before = requireNotNull(settings)
        before.apply {
            quality = Quality.MAX
            flash = Flash.ON
            pinchToZoom = false
            maxVideoDuration = 15_000L
            maxVideoSize = 1_000_000L
            imageConfirmationEnabled = true
            videoConfirmationEnabled = true
            matchPreviewAspectRatioEnabled = false
            zoomRatio = 2.5f
            animateZoom = true
            exposureCompensation = -3
            torchEnabled = true
            colorSpace = ColorSpace.DISPLAY_P3
            pictureFormat = PictureFormat.RAW_JPEG
            dynamicRange = DynamicRange.HDR
            extension = Extension.NIGHT
            pictureQuality = 80
            stabilizationEnabled = true
            lowLightBoostEnabled = true
            motionPhotoEnabled = true
            shutterSoundEnabled = false
            shutterSound = 42
            slowMotionFrameRate = 120
            gridEnabled = true
            levelEnabled = true
        }

        restoration.emulateSavedInstanceStateRestore()

        val after = requireNotNull(settings)
        assertNotSame("a new holder, restored from what was saved", before, after)
        assertEquals("the first values are set once, not on a restore", 1, inits.intValue)
        assertEquals(LensFacing.FRONT, after.lensFacing)
        assertEquals(Quality.MAX, after.quality)
        assertEquals(Flash.ON, after.flash)
        assertEquals(false, after.pinchToZoom)
        assertEquals(15_000L, after.maxVideoDuration)
        assertEquals(1_000_000L, after.maxVideoSize)
        assertEquals(true, after.imageConfirmationEnabled)
        assertEquals(true, after.videoConfirmationEnabled)
        assertEquals(false, after.matchPreviewAspectRatioEnabled)
        assertEquals(2.5f, after.zoomRatio)
        assertEquals(true, after.animateZoom)
        assertEquals(-3, after.exposureCompensation)
        assertEquals(true, after.torchEnabled)
        assertEquals(ColorSpace.DISPLAY_P3, after.colorSpace)
        assertEquals(PictureFormat.RAW_JPEG, after.pictureFormat)
        assertEquals(DynamicRange.HDR, after.dynamicRange)
        assertEquals(Extension.NIGHT, after.extension)
        assertEquals(80, after.pictureQuality)
        assertEquals(true, after.stabilizationEnabled)
        assertEquals(true, after.lowLightBoostEnabled)
        assertEquals(true, after.motionPhotoEnabled)
        assertEquals(false, after.shutterSoundEnabled)
        assertEquals(42, after.shutterSound)
        assertEquals(120, after.slowMotionFrameRate)
        assertEquals(true, after.gridEnabled)
        assertEquals(true, after.levelEnabled)
    }

    /** Unset nullables are saved as unset, so a restored camera still leaves them to the camera. */
    @Test
    fun unsetSettingsStayUnset() {
        val restoration = StateRestorationTester(compose)
        var settings: CameraSettings? = null
        restoration.setContent { settings = rememberCameraSettings() }

        restoration.emulateSavedInstanceStateRestore()

        assertNull(settings!!.zoomRatio)
        assertNull(settings!!.maxVideoDuration)
        assertNull(settings!!.maxVideoSize)
    }

    /** The grid and the level are off unless asked for, and reach the camera when they change. */
    @Test
    fun theGridAndLevelReachTheCamera() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        assertFalse(requireCameraView().isGridEnabled)
        assertFalse(requireCameraView().isLevelEnabled)

        settings.gridEnabled = true
        settings.levelEnabled = true
        compose.waitForIdle()

        assertTrue(requireCameraView().isGridEnabled)
        assertTrue(requireCameraView().isLevelEnabled)

        settings.gridEnabled = false
        compose.waitForIdle()

        assertFalse(requireCameraView().isGridEnabled)
        assertTrue(requireCameraView().isLevelEnabled)
    }

    /** A setting changed after the camera shows reaches the camera. */
    @Test
    fun aChangedSettingReachesTheCamera() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        assertEquals(CameraView.Flash.AUTO, requireCameraView().flash)

        settings.flash = Flash.OFF
        settings.lensFacing = LensFacing.FRONT
        compose.waitForIdle()

        assertEquals(CameraView.Flash.OFF, requireCameraView().flash)
        assertEquals(CameraView.LensFacing.FRONT, requireCameraView().lensFacing)
    }

    /**
     * The controller exists before the camera does, publishes what the camera can do once it is
     * open, and switches the lens in the settings, which the camera then follows.
     */
    @Test
    fun theControllerTogglesTheLensInTheSettings() {
        val settings = CameraSettings()
        lateinit var controller: CameraController
        compose.setContent {
            controller = rememberCameraController()
            Camera(settings = settings, controller = controller)
        }
        awaitUntil { controller.state != null }
        assertTrue(controller.state!!.hasFrontFacingCamera)

        controller.toggleCamera()
        compose.waitForIdle()

        assertEquals(LensFacing.FRONT, settings.lensFacing)
        assertEquals(CameraView.LensFacing.FRONT, requireCameraView().lensFacing)
    }

    /** A zoom the camera reports, as a pinch does, is written back into the settings. */
    @Test
    fun aPinchedZoomIsWrittenBack() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        awaitUntil { requireCameraView().isOpen }
        val view = requireCameraView()
        val ratio = view.maxZoomRatio.coerceAtMost(2f)

        // What a pinch does: the view zooms, and tells its listener.
        view.setZoomRatio(ratio)
        compose.waitForIdle()

        assertEquals(view.zoomRatio, settings.zoomRatio!!, 0.01f)
    }

    /**
     * Each step of a pinch is written back into the settings, which runs the camera's update
     * again. The session survives it: only a setting that changed reaches the camera, where a
     * quality pushed again would rebuild the session on every step.
     */
    @Test
    fun aPinchKeepsTheSession() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        awaitUntil { requireCameraView().isOpen && activeSession() != null }
        val view = requireCameraView()
        val session = activeSession()

        view.setZoomRatio(2f)
        compose.waitForIdle()
        ShadowLooper.idleMainLooper()

        assertEquals("the pinch was written back", 2f, settings.zoomRatio!!, 0.01f)
        assertSame("a step of the pinch rebuilt the session", session, activeSession())
    }

    /** A setting the session is built around still rebuilds it when it does change. */
    @Test
    fun aChangedQualityRebuildsTheSession() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        awaitUntil { requireCameraView().isOpen && activeSession() != null }
        val session = activeSession()

        settings.quality = Quality.LOW
        compose.waitForIdle()
        awaitUntil { activeSession() != null }

        assertEquals(CameraView.Quality.LOW, requireCameraView().quality)
        assertNotSame("the session carries the quality", session, activeSession())
    }

    /**
     * The volume keys and the hold action, asked of the controller before the camera shows it, as
     * an app asks once at the start, reach the camera once it binds.
     */
    @Test
    fun keySettingsAskedBeforeTheCameraReachIt() {
        lateinit var controller: CameraController
        compose.setContent {
            controller = rememberCameraController()
            controller.setVolumeKeysEnabled(true)
            controller.setKeyHoldAction(KeyHoldAction.BURST)
            Camera(controller = controller)
        }
        awaitUntil { requireCameraView().isOpen }
        compose.waitForIdle()

        assertTrue(requireCameraView().isVolumeKeysEnabled)
        assertEquals(CameraView.KeyHoldAction.BURST, requireCameraView().keyHoldAction)
    }

    /** Calls before any camera shows the controller are dropped, and say so, rather than throw. */
    @Test
    fun anUnboundControllerDropsItsCalls() {
        lateinit var controller: CameraController
        compose.setContent { controller = rememberCameraController() }
        compose.waitForIdle()

        controller.takePicture(File("unused.jpg"))
        var finished = -1
        controller.startBurst(3, onFinished = { finished = it })

        assertNull(controller.state)
        assertEquals("a burst that cannot start finishes with none", 0, finished)
    }

    /** The controller answers for the camera showing it, and promises nothing before one does. */
    @Test
    @Config(shadows = [ShadowConcurrentCameraManager::class])
    fun theControllerSaysWhichLensCanStreamBesideIt() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
            FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID)
        try {
            lateinit var controller: CameraController
            val shown = mutableStateOf(false)
            compose.setContent {
                controller = rememberCameraController()
                if (shown.value) Camera(controller = controller)
            }
            compose.waitForIdle()
            assertFalse(controller.canStreamWith(LensFacing.FRONT))

            shown.value = true
            compose.waitForIdle()

            assertTrue(controller.canStreamWith(LensFacing.FRONT))
            assertFalse(controller.canStreamWith(LensFacing.BACK))
        } finally {
            // Robolectric runs no resetter for a shadow named in a test's own @Config.
            ShadowConcurrentCameraManager.reset()
        }
    }

    /** A controller from elsewhere, such as a test's fake, still shows a camera run by settings. */
    @Test
    fun anotherControllerStillShowsTheCamera() {
        val settings = CameraSettings().apply { flash = Flash.ON }
        val fake = object : CameraController by rememberlessController() {}
        compose.setContent { Camera(settings = settings, controller = fake) }
        compose.waitForIdle()

        assertEquals(CameraView.Flash.ON, requireCameraView().flash)
        assertNull(fake.state)
    }

    /** A controller to delegate a fake to, never bound to a camera. */
    private fun rememberlessController(): CameraController = HoistedCameraController()

    private fun requireCameraView(): CameraView {
        val found = findCameraView(compose.activity.window.decorView)
        assertNotNull("the composable should have added a CameraView", found)
        return found!!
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

    /** The Camera2 session the camera runs, or null between sessions. */
    private fun activeSession(): Any? {
        val moduleField = CameraView::class.java.getDeclaredField("mCameraModule")
        moduleField.isAccessible = true
        val module = moduleField.get(requireCameraView())
        val sessionField = Camera2Module::class.java.getDeclaredField("mActiveSession")
        sessionField.isAccessible = true
        return sessionField.get(module)
    }

    private fun awaitUntil(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!done() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        assertTrue("timed out", done())
    }
}
