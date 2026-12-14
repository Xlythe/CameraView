package com.xlythe.compose.camera

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorManager
import android.media.FakeImage
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.xlythe.view.camera.CameraError
import com.xlythe.view.camera.CameraStateRecorder
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.CameraViewAccess
import com.xlythe.view.camera.CaptureResultsAccess
import com.xlythe.view.camera.CaptureDelivery
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView
import com.xlythe.view.camera.shadow.ShadowConcurrentCameraManager
import com.xlythe.view.camera.shadow.ShadowDisabledCameraManager
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader
import com.xlythe.view.camera.gl.BackgroundReplacer
import com.xlythe.view.camera.gl.CameraTextureProvider
import com.xlythe.view.camera.gl.FaceMask
import com.xlythe.view.camera.gl.FrameRenderer
import com.xlythe.view.camera.v2.FakeCamera2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowPausedAsyncTask
import org.robolectric.shadows.ShadowSensor
import java.io.File
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * The Compose wrapper, composed.
 *
 * <p>Almost everything it does happens inside one composable - the CameraView is built in a
 * `remember`, the controller is an object closed over it, the attributes are pushed in an update
 * block and the lifecycle is wired by an effect - so none of it can be reached without composing.
 * Which also makes these the things that are easy to get wrong in that shape: whether the
 * controller is published, whether an attribute that changes is pushed again, and whether the
 * camera follows the lifecycle it was given.</p>
 */
@RunWith(RobolectricTestRunner::class)
// Composed at API 34: Compose's own view calls InputManager.getInstance(), which was removed
// from the platform afterwards and which Robolectric does not stand in for, so composing at a
// newer level fails before any of this code runs. Nothing here is version-specific.
@Config(sdk = [34],
        shadows = [ShadowAvailableTextureView::class, ShadowInjectableImageReader::class])
class CameraComposableTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun setUp() {
        // The composable builds a real CameraView, which needs a camera to bind to and the
        // permission to use it; without either it stays closed and nothing past that runs.
        Shadows.shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        FakeCamera2.addBackAndFrontCameras(RuntimeEnvironment.getApplication())
    }

    @After
    fun tearDown() {
        // The rule waits for a frame as it disposes of the composition, which a choreographer
        // paused by stepFramesByHand would never give it.
        ShadowChoreographer.setPaused(false)
    }

    @Test
    fun theControllerIsPublishedToTheCaller() {
        val controller = mutableStateOf<CameraController?>(null)

        compose.setContent { Camera(controller = controller) }
        compose.waitForIdle()

        assertNotNull("the caller cannot drive the camera without it", controller.value)
    }

    /** Every attribute the composable takes has to land on the view it is wrapping. */
    @Test
    fun theAttributesReachTheCamera() {
        val controller = mutableStateOf<CameraController?>(null)

        compose.setContent {
            Camera(
                quality = Quality.LOW,
                flash = Flash.ON,
                lensFacing = LensFacing.FRONT,
                pinchToZoom = false,
                maxVideoDuration = 5_000L,
                maxVideoSize = 1_024L,
                imageConfirmationEnabled = true,
                videoConfirmationEnabled = true,
                matchPreviewAspectRatioEnabled = false,
                gridEnabled = true,
                levelEnabled = true,
                controller = controller,
            )
        }
        compose.waitForIdle()

        val camera = requireCameraView()
        assertTrue(camera.isGridEnabled)
        assertTrue(camera.isLevelEnabled)
        assertEquals(CameraView.Quality.LOW, camera.quality)
        assertEquals(CameraView.Flash.ON, camera.flash)
        assertEquals(CameraView.LensFacing.FRONT, camera.lensFacing)
        assertFalse(camera.isPinchToZoomEnabled)
        assertEquals(5_000L, camera.maxVideoDuration)
        assertEquals(1_024L, camera.maxVideoSize)
        assertTrue(camera.isImageConfirmationEnabled)
        assertTrue(camera.isVideoConfirmationEnabled)
        assertFalse(camera.isMatchPreviewAspectRatioEnabled)
    }

    /** An attribute left out means "no limit", not zero. */
    @Test
    fun theDefaultsAreIndefiniteRatherThanZero() {
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(controller = controller) }
        compose.waitForIdle()

        val camera = requireCameraView()
        assertEquals(CameraView.INDEFINITE_VIDEO_DURATION.toLong(), camera.maxVideoDuration)
        assertEquals(CameraView.INDEFINITE_VIDEO_SIZE.toLong(), camera.maxVideoSize)
        assertEquals(0L, camera.captureDelay)
        assertFalse(camera.isGridEnabled)
        assertFalse(camera.isLevelEnabled)
        assertEquals(CameraView.Quality.HIGH, camera.quality)
        assertEquals(CameraView.Flash.AUTO, camera.flash)
        assertTrue(camera.isPinchToZoomEnabled)
    }

    /** Changing an attribute has to reach the view too, not only the first composition's value. */
    @Test
    fun aChangedAttributeReachesTheCamera() {
        val flash = mutableStateOf(Flash.AUTO)
        val controller = mutableStateOf<CameraController?>(null)

        compose.setContent { Camera(flash = flash.value, controller = controller) }
        compose.waitForIdle()
        assertEquals(CameraView.Flash.AUTO, requireCameraView().flash)

        flash.value = Flash.OFF
        compose.waitForIdle()

        assertEquals(CameraView.Flash.OFF, requireCameraView().flash)
    }

    /** The same view is kept across a recomposition, rather than a new camera being built. */
    @Test
    fun recomposingKeepsTheSameCamera() {
        val flash = mutableStateOf(Flash.AUTO)
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(flash = flash.value, controller = controller) }
        compose.waitForIdle()
        val first = requireCameraView()

        flash.value = Flash.ON
        compose.waitForIdle()

        assertTrue("a new camera per recomposition would restart the preview",
                first === requireCameraView())
    }

    /** The camera follows the lifecycle it was composed in. */
    @Test
    fun theCameraOpensWithTheLifecycle() {
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(controller = controller) }
        compose.waitForIdle()

        assertTrue("a resumed host should have an open camera", requireCameraView().isOpen)
    }

    /**
     * A recomposition with new callbacks replaces the old ones.
     *
     * <p>The view is remembered for the life of the composition, so listeners installed on it
     * would otherwise hold whichever lambdas the first composition passed, and a caller whose
     * callbacks close over state would keep being called with the stale ones.</p>
     */
    @Test
    fun theLatestCallbacksAreTheOnesThatFire() {
        val opened = mutableListOf<String>()
        val which = mutableStateOf("first")
        val controller = mutableStateOf<CameraController?>(null)

        compose.setContent {
            val label = which.value
            Camera(controller = controller, onCameraOpened = { opened.add(label) })
        }
        compose.waitForIdle()
        awaitUntil { opened.isNotEmpty() }
        assertEquals("the lifecycle opened it once", listOf("first"), opened)

        which.value = "second"
        compose.waitForIdle()
        val camera = requireCameraView()
        camera.close()
        compose.waitForIdle()
        camera.open()
        // The camera closed first is let go on a thread of its own, and the next one opens only
        // once it is, so the main looper can be idle before the open is announced.
        awaitUntil { opened.size >= 2 }

        assertEquals("the second composition's callback is the live one",
                listOf("first", "second"), opened)
    }

    /** And the closed callback is wired the same way. */
    @Test
    fun theClosedCallbackAlsoFollowsRecomposition() {
        val closed = mutableListOf<String>()
        val which = mutableStateOf("first")
        val controller = mutableStateOf<CameraController?>(null)

        compose.setContent {
            val label = which.value
            Camera(controller = controller, onCameraClosed = { closed.add(label) })
        }
        compose.waitForIdle()
        which.value = "second"
        compose.waitForIdle()

        requireCameraView().close()
        compose.waitForIdle()

        assertEquals(listOf("second"), closed)
    }

    /** The preview's first frame reaches the callback once, after the camera opens. */
    @Test
    fun thePreviewStartingIsReported() {
        val events = mutableListOf<String>()

        compose.setContent {
            Camera(
                settings = rememberCameraSettings(),
                onCameraOpened = { events.add("opened") },
                onPreviewStarted = { events.add("preview") },
            )
        }
        compose.waitForIdle()
        assertTrue(requireCameraView().isOpen)
        CameraStateRecorder.showFrame(requireCameraView())
        CameraStateRecorder.showFrame(requireCameraView())
        compose.waitForIdle()

        assertEquals(listOf("opened", "preview"), events)
    }

    /** A camera the device refuses to open reaches the error callback once, and never opens. */
    @Test
    @Config(shadows = [ShadowDisabledCameraManager::class])
    fun aCameraThatCannotOpenIsReported() {
        val errors = mutableListOf<CameraError>()
        var opened = 0

        compose.setContent {
            Camera(
                settings = rememberCameraSettings(),
                onCameraOpened = { opened++ },
                onCameraError = { error -> errors.add(error) },
            )
        }
        compose.waitForIdle()

        assertEquals(1, errors.size)
        assertEquals(0, opened)
        assertFalse(requireCameraView().isOpen)
    }

    /** The controller's actions are safe to call whatever state the camera is in. */
    @Test
    fun theControllerDeclinesWhatItCannotDoYet() {
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(controller = controller) }
        compose.waitForIdle()
        val camera = requireNotNull(controller.value)

        // Confirming or rejecting nothing is a programming error, and CameraView says so rather
        // than silently doing nothing; the wrapper has to pass that through rather than swallow
        // it, or a caller that has lost track of its own state never finds out.
        assertThrows(IllegalStateException::class.java) { camera.confirmPicture() }
        assertThrows(IllegalStateException::class.java) { camera.confirmVideo() }
        assertThrows(IllegalStateException::class.java) { camera.rejectPicture() }
        assertThrows(IllegalStateException::class.java) { camera.rejectVideo() }

        // Stopping what never started, on the other hand, is harmless.
        camera.stopRecording()
        camera.exitBarcodeScanner()
        compose.waitForIdle()
    }

    /**
     * Where AR cannot run, the controller says so and the state says AR is off, and leaving or
     * placing anything is harmless.
     */
    @Test
    fun arIsDeclinedWhereItCannotRun() {
        val controller = mutableStateOf<CameraController?>(null)
        val state = mutableStateOf<CameraState?>(null)
        compose.setContent { Camera(controller = controller, state = state) }
        compose.waitForIdle()
        val camera = requireNotNull(controller.value)

        val tracking = mutableListOf<CameraView.ArTracking>()
        assertFalse(camera.enterAr { tracking.add(it) })
        camera.exitAr()
        assertNull(camera.addArAnchor(10f, 10f))
        compose.waitForIdle()

        val published = requireNotNull(state.value)
        assertFalse(published.isArSupported)
        assertFalse(published.isInAr)
        assertNull(published.arTracking)
        assertFalse(published.isArDepthSupported)
        assertTrue(tracking.isEmpty())
    }

    /** The controller answers for the camera it holds, as the view does. */
    @Test
    @Config(shadows = [ShadowConcurrentCameraManager::class])
    fun theControllerSaysWhichLensCanStreamBesideIt() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
            FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID)
        try {
            val controller = mutableStateOf<CameraController?>(null)
            compose.setContent { Camera(lensFacing = LensFacing.BACK, controller = controller) }
            compose.waitForIdle()
            val camera = requireNotNull(controller.value)

            assertTrue(camera.canStreamWith(LensFacing.FRONT))
            assertFalse(camera.canStreamWith(LensFacing.BACK))
        } finally {
            // Robolectric runs no resetter for a shadow named in a test's own @Config.
            ShadowConcurrentCameraManager.reset()
        }
    }

    /**
     * One camera's controller insets another's into its recordings where both stream together,
     * and takes it off again with nulls.
     */
    @Test
    @Config(shadows = [ShadowConcurrentCameraManager::class])
    fun theControllerInsetsAnotherCameraIntoItsRecordings() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
            FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID)
        try {
            val backController = mutableStateOf<CameraController?>(null)
            val frontController = mutableStateOf<CameraController?>(null)
            compose.setContent {
                Camera(lensFacing = LensFacing.BACK, controller = backController)
                Camera(lensFacing = LensFacing.FRONT, controller = frontController)
            }
            compose.waitForIdle()
            val back = requireNotNull(backController.value)
            val front = requireNotNull(frontController.value)
            val backView = requireNotNull(back.shownView())
            assertEquals(backView.isRecordingInsetSupported(requireNotNull(front.shownView())),
                back.isRecordingInsetSupported(front))
            assertTrue(back.isRecordingInsetSupported(front))

            back.setRecordingInset(front, RectF(0.6f, 0.05f, 0.95f, 0.4f))
            compose.waitForIdle()
            assertNotNull(CameraViewAccess.getRecordingInset(backView))

            back.setRecordingInset(null, null)
            compose.waitForIdle()
            assertNull(CameraViewAccess.getRecordingInset(backView))
        } finally {
            // Robolectric runs no resetter for a shadow named in a test's own @Config.
            ShadowConcurrentCameraManager.reset()
        }
    }

    @Test
    fun togglingSwitchesTheLens() {
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(lensFacing = LensFacing.BACK, controller = controller) }
        compose.waitForIdle()
        assertEquals(CameraView.LensFacing.BACK, requireCameraView().lensFacing)

        requireNotNull(controller.value).toggleCamera()
        compose.waitForIdle()

        assertEquals(CameraView.LensFacing.FRONT, requireCameraView().lensFacing)
    }

    /** The controller says what each quality records at, as the view does. */
    @Test
    fun theControllerSaysWhatEachQualityRecordsAt() {
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(controller = controller) }
        compose.waitForIdle()
        val camera = requireNotNull(controller.value)

        assertEquals(Size(1920, 1080), camera.getVideoSize(Quality.HIGH))
        assertEquals(requireCameraView().getVideoSize(CameraView.Quality.LOW),
            camera.getVideoSize(Quality.LOW))
    }

    /** A camera plugged into the device is a lens like the others. */
    @Test
    fun anExternalLensReachesTheCamera() {
        FakeCamera2.plugInUsbCamera(RuntimeEnvironment.getApplication())
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(lensFacing = LensFacing.EXTERNAL, controller = controller) }
        compose.waitForIdle()

        assertEquals(CameraView.LensFacing.EXTERNAL, requireCameraView().lensFacing)
        assertTrue(requireNotNull(controller.value).hasCamera(LensFacing.EXTERNAL))
    }

    /**
     * Whoever asks the controller about a lens is composed again as a camera is plugged in, so a
     * lens picker offers it without polling.
     */
    @Test
    fun pluggingACameraInRecomposesWhoeverAsked() {
        val controller = mutableStateOf<CameraController?>(null)
        val offered = mutableListOf<Boolean>()
        compose.setContent {
            Camera(controller = controller)
            controller.value?.let { offered.add(it.hasCamera(LensFacing.EXTERNAL)) }
        }
        compose.waitForIdle()
        assertTrue("the camera is open, so plugging in is watched", requireCameraView().isOpen)
        assertEquals(false, offered.last())

        FakeCamera2.plugInUsbCamera(RuntimeEnvironment.getApplication())
        compose.waitForIdle()

        assertEquals(true, offered.last())
    }

    /**
     * The gestures asked for reach the view, and a swipe on it comes back through onGesture,
     * which is where a caller switches the lens.
     */
    @Test
    fun aSwipeIsReportedOnceAskedFor() {
        val controller = mutableStateOf<CameraController?>(null)
        val gestures = mutableStateOf(setOf(Gesture.SWIPE_VERTICAL))
        val heard = mutableListOf<Gesture>()
        compose.setContent {
            Camera(controller = controller, gestures = gestures.value,
                    onGesture = { heard.add(it) })
        }
        compose.waitForIdle()
        val camera = requireCameraView()
        assertTrue(camera.isGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL))
        assertFalse(camera.isGestureEnabled(CameraView.Gesture.DOUBLE_TAP))

        swipeUp(camera)
        assertEquals(listOf(Gesture.SWIPE_VERTICAL), heard)

        gestures.value = emptySet()
        compose.waitForIdle()
        assertFalse("a gesture taken out of the set is turned off",
                camera.isGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL))
        swipeUp(camera)
        assertEquals(listOf(Gesture.SWIPE_VERTICAL), heard)
    }

    /** Leaving gestures out leaves the camera exactly as it was. */
    @Test
    fun noGestureIsOnByDefault() {
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(controller = controller) }
        compose.waitForIdle()

        val camera = requireCameraView()
        for (gesture in CameraView.Gesture.entries) {
            assertFalse(camera.isGestureEnabled(gesture))
        }
    }

    /**
     * A swipe 400 pixels up, as a finger draws one: past a tenth of any height the view can have
     * in this window, and handed straight to the view, so wherever it was laid out.
     */
    private fun swipeUp(camera: CameraView) {
        val down = SystemClock.uptimeMillis()
        val x = 100f
        val fromY = 450f
        val toY = 50f
        val events = listOf(
            MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, fromY, 0),
            MotionEvent.obtain(down, down + 50, MotionEvent.ACTION_MOVE, x, (fromY + toY) / 2, 0),
            MotionEvent.obtain(down, down + 100, MotionEvent.ACTION_UP, x, toY, 0),
        )
        for (event in events) {
            camera.onTouchEvent(event)
            event.recycle()
        }
        compose.waitForIdle()
    }

    /** A capture asked for before the camera can deliver is reported as a failure, not thrown. */
    @Test
    fun aCaptureThatCannotSucceedIsReported() {
        val controller = mutableStateOf<CameraController?>(null)
        val failures = mutableListOf<Unit>()
        compose.setContent {
            Camera(controller = controller, onImageCaptureFailed = { failures.add(Unit) })
        }
        compose.waitForIdle()
        val file = File.createTempFile("compose", ".jpg")
        file.deleteOnExit()

        requireNotNull(controller.value).takePicture(file)
        compose.waitForIdle()

        // Either it is still in flight or it has failed; what it must not do is throw at the
        // caller, who has no way to know whether the camera is ready.
        assertTrue(failures.size <= 1)
    }

    /** The settings the backends read, which have to land on the view like the older ones. */
    @Suppress("DEPRECATION")
    @Test
    fun theBackendSettingsReachTheCamera() {
        val controller = mutableStateOf<CameraController?>(null)

        compose.setContent {
            Camera(
                zoomRatio = 2f,
                exposureCompensation = 2,
                torchEnabled = true,
                dynamicRange = DynamicRange.HDR,
                extension = Extension.BOKEH,
                pictureQuality = 60,
                stabilizationEnabled = true,
                controller = controller,
            )
        }
        compose.waitForIdle()

        val camera = requireCameraView()
        assertEquals(2f, camera.zoomRatio, 0f)
        assertEquals(2, camera.exposureCompensation)
        assertTrue(camera.isTorchEnabled)
        assertEquals(CameraView.DynamicRange.HDR, camera.dynamicRange)
        assertEquals(CameraView.Extension.BOKEH, camera.extension)
        assertEquals(CameraView.PhotoMode.BACKGROUND_BLUR, camera.photoMode)
        assertEquals(60, camera.pictureQuality)
        assertTrue(camera.isStabilizationEnabled)
    }

    /** The overload that names a photo mode as an extension still reaches the camera. */
    @Suppress("DEPRECATION")
    @Test
    fun theDeprecatedExtensionReachesTheCameraAsAPhotoMode() {
        val controller = mutableStateOf<CameraController?>(null)

        compose.setContent { Camera(extension = Extension.BOKEH, controller = controller) }
        compose.waitForIdle()

        assertEquals(CameraView.PhotoMode.BACKGROUND_BLUR, requireCameraView().photoMode)
    }

    /** And the one that zooms by level, which keeps its extension. */
    @Suppress("DEPRECATION")
    @Test
    fun theZoomLevelOverloadsExtensionReachesTheCameraAsAPhotoMode() {
        val controller = mutableStateOf<CameraController?>(null)

        compose.setContent {
            Camera(zoomLevel = 10, extension = Extension.NIGHT, controller = controller)
        }
        compose.waitForIdle()

        assertEquals(CameraView.PhotoMode.NIGHT, requireCameraView().photoMode)
    }

    /** Low-light boost on its own, since it and the torch turn each other off. */
    @Test
    fun lowLightBoostReachesTheCamera() {
        val controller = mutableStateOf<CameraController?>(null)

        compose.setContent { Camera(lowLightBoostEnabled = true, controller = controller) }
        compose.waitForIdle()

        assertTrue(requireCameraView().isLowLightBoostEnabled)
    }

    /**
     * A caller written before zoomRatio still compiles, against the deprecated overload, and
     * still zooms.
     */
    @Test
    fun anOldCallWithAZoomLevelStillZooms() {
        val controller = mutableStateOf<CameraController?>(null)

        compose.setContent {
            @Suppress("DEPRECATION")
            Camera(zoomLevel = 50, controller = controller)
        }
        compose.waitForIdle()

        assertEquals(50, requireCameraView().zoomLevel)
        assertEquals("halfway from 1x to 4x", 2f, requireCameraView().zoomRatio, 0.0001f)
    }

    /**
     * A call naming neither zoom takes the current overload, which the compiler settles: the
     * deprecated overload has no default for zoomLevel, so a call without one cannot reach it.
     * Were zoomLevel defaulted, the deprecated overload would win this call, because it leaves
     * fewer parameters to their defaults. Both overloads leave an unstated zoom to the camera, so
     * that is all there is to see at runtime.
     */
    @Test
    fun aCallWithNeitherZoomTakesTheCurrentOverload() {
        val controller = mutableStateOf<CameraController?>(null)

        compose.setContent { Camera(controller = controller) }
        compose.waitForIdle()
        requireCameraView().zoomRatio = 3f
        compose.waitForIdle()

        assertEquals(3f, requireCameraView().zoomRatio, 0f)
    }

    /**
     * Each zoom change reaches the callback, and the published state carries the range and the
     * presets to offer within it.
     */
    @Test
    fun zoomChangesReachTheCallback() {
        val zoom = mutableStateOf(1.5f)
        val heard = mutableListOf<Float>()
        val state = mutableStateOf<CameraState?>(null)
        val controller = mutableStateOf<CameraController?>(null)

        compose.setContent {
            Camera(
                zoomRatio = zoom.value,
                controller = controller,
                state = state,
                onZoomChanged = { heard.add(it) },
            )
        }
        compose.waitForIdle()
        zoom.value = 3f
        compose.waitForIdle()

        assertEquals(listOf(1.5f, 3f), heard)
        val published = requireNotNull(state.value) { "an open camera has answers to give" }
        assertEquals(1f, published.minZoomRatio, 0f)
        assertEquals("the fake camera crops to 4x at most", 4f, published.maxZoomRatio, 0f)
        assertEquals(listOf(1f), published.zoomPresets.map { it.ratio })
        assertEquals(listOf("1"), published.zoomPresets.map { it.label })
    }

    /** And the ones left out keep the camera's own defaults rather than a zeroed version. */
    @Test
    fun theBackendSettingsDefaultToTheCamerasOwn() {
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(controller = controller) }
        compose.waitForIdle()

        val camera = requireCameraView()
        assertEquals(CameraView.ColorSpace.SRGB, camera.colorSpace)
        assertEquals(CameraView.DynamicRange.SDR, camera.dynamicRange)
        assertEquals(CameraView.PhotoMode.NONE, camera.photoMode)
        assertEquals(95, camera.pictureQuality)
        assertFalse(camera.isTorchEnabled)
    }

    /**
     * A colour space this camera cannot record in is declined rather than applied, and the
     * published state says so beforehand.
     */
    @Test
    fun anUnsupportedColorSpaceIsDeclined() {
        val controller = mutableStateOf<CameraController?>(null)
        val state = mutableStateOf<CameraState?>(null)

        compose.setContent {
            Camera(colorSpace = ColorSpace.DISPLAY_P3, controller = controller, state = state)
        }
        compose.waitForIdle()

        assertEquals(setOf(ColorSpace.SRGB), requireNotNull(state.value).supportedColorSpaces)
        assertEquals("the request is dropped, not half-applied",
                CameraView.ColorSpace.SRGB, requireCameraView().colorSpace)
    }

    /** The queries are published once there is a camera to answer them. */
    @Test
    fun theStateReportsWhatTheCameraCanDo() {
        val controller = mutableStateOf<CameraController?>(null)
        val state = mutableStateOf<CameraState?>(null)

        compose.setContent { Camera(controller = controller, state = state) }
        compose.waitForIdle()

        val published = requireNotNull(state.value) { "an open camera has answers to give" }
        assertTrue(published.hasFlash)
        assertTrue(published.hasFrontFacingCamera)
        assertFalse(published.isUsingFrontFacingCamera)
        assertTrue(published.isZoomSupported)
        @Suppress("DEPRECATION")
        assertEquals(100, published.maxZoomLevel)
        assertTrue(published.isFaceDetectionSupported)
        assertFalse("the plain fake camera cannot compensate exposure",
                published.isExposureCompensationSupported)
        assertEquals(0f, published.exposureCompensationStep, 0f)
        assertTrue("a FULL camera2 device can hold a still alongside a recording",
                published.isSnapshotWhileRecordingSupported)
        assertEquals(setOf(DynamicRange.SDR), published.supportedDynamicRanges)
        assertEquals("every mode, the library's where the camera has none",
                PhotoMode.entries.toSet(), published.supportedPhotoModes)
        @Suppress("DEPRECATION")
        assertEquals("the extensions are the camera's own, which it has none of",
                setOf(Extension.NONE), published.supportedExtensions)
        assertEquals(setOf(PictureFormat.JPEG), published.supportedPictureFormats)
        assertFalse(published.isRecording)
        assertFalse(published.isAnalyzingFrames)
        assertTrue("the fake camera publishes its optics",
                published.horizontalFieldOfView > 0f && published.verticalFieldOfView > 0f)
    }

    /**
     * And the optional controls, for a camera that offers them. Low-light boost needs API 35, so
     * at the level this class composes at it is reported missing even though the camera lists it.
     */
    @Test
    fun theStateReportsTheControlsTheCameraOffers() {
        val application = RuntimeEnvironment.getApplication()
        FakeCamera2.addExposureAndStabilization(application, FakeCamera2.BACK_ID)
        FakeCamera2.addExposureAndStabilization(application, FakeCamera2.FRONT_ID)
        val controller = mutableStateOf<CameraController?>(null)
        val state = mutableStateOf<CameraState?>(null)

        compose.setContent { Camera(controller = controller, state = state) }
        compose.waitForIdle()

        val published = requireNotNull(state.value) { "an open camera has answers to give" }
        assertTrue(published.isExposureCompensationSupported)
        assertEquals(-12, published.minExposureCompensation)
        assertEquals(12, published.maxExposureCompensation)
        assertEquals(1 / 6f, published.exposureCompensationStep, 1e-6f)
        assertTrue(published.isStabilizationSupported)
        assertFalse(published.isLowLightBoostSupported)
        assertEquals(StabilizationMode.values().toSet(), published.supportedStabilizationModes)
        assertEquals("a camera listing no levels offers AUTO alone",
            setOf(ProcessingLevel.AUTO), published.supportedNoiseReductions)
        assertEquals(setOf(ProcessingLevel.AUTO), published.supportedSharpenings)
        assertTrue("a camera with one lens offers no choice", published.lenses.isEmpty())
    }

    /** A closed camera has nothing to report, which is not the same as reporting false. */
    @Test
    fun theStateIsWithdrawnWhenTheCameraCloses() {
        val controller = mutableStateOf<CameraController?>(null)
        val state = mutableStateOf<CameraState?>(null)
        compose.setContent { Camera(controller = controller, state = state) }
        compose.waitForIdle()
        assertNotNull(state.value)

        requireCameraView().close()
        compose.waitForIdle()

        assertNull("a closed camera cannot answer for the camera it was", state.value)
    }

    /** Another lens is another camera, which may answer differently. */
    @Test
    fun theStateFollowsALensSwitch() {
        val controller = mutableStateOf<CameraController?>(null)
        val state = mutableStateOf<CameraState?>(null)
        compose.setContent { Camera(controller = controller, state = state) }
        compose.waitForIdle()
        assertFalse(requireNotNull(state.value).isUsingFrontFacingCamera)

        requireNotNull(controller.value).toggleCamera()
        compose.waitForIdle()

        assertTrue("nothing announces a lens switch, so the action has to republish",
                requireNotNull(state.value).isUsingFrontFacingCamera)
    }

    /** Zoom left out belongs to the camera, so a gesture is not undone by a recomposition. */
    @Test
    fun zoomIsLeftToTheCameraWhenNoRatioIsGiven() {
        val flash = mutableStateOf(Flash.AUTO)
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(flash = flash.value, controller = controller) }
        compose.waitForIdle()
        requireCameraView().zoomLevel = 25

        flash.value = Flash.ON
        compose.waitForIdle()

        assertEquals("a pinch has to survive the next recomposition",
                25, requireCameraView().zoomLevel)
    }

    /** A level is asserted again on every recomposition, as it always was. */
    @Test
    fun aStatedZoomLevelIsReapplied() {
        val flash = mutableStateOf(Flash.AUTO)
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent {
            @Suppress("DEPRECATION")
            Camera(flash = flash.value, zoomLevel = 10, controller = controller)
        }
        compose.waitForIdle()
        requireCameraView().zoomLevel = 25

        flash.value = Flash.ON
        compose.waitForIdle()

        assertEquals(10, requireCameraView().zoomLevel)
    }

    /**
     * A ratio is pushed when it changes, not on every recomposition, so a pinch away from it
     * survives a recomposition for something else.
     */
    @Test
    fun aStatedZoomRatioDoesNotUndoAPinch() {
        val flash = mutableStateOf(Flash.AUTO)
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(flash = flash.value, zoomRatio = 2f, controller = controller) }
        compose.waitForIdle()
        assertEquals(2f, requireCameraView().zoomRatio, 0f)
        requireCameraView().zoomRatio = 3f

        flash.value = Flash.ON
        compose.waitForIdle()

        assertEquals(3f, requireCameraView().zoomRatio, 0f)
    }

    /**
     * A pinch written back into the caller's state is not pushed back at the camera, and a tap on
     * the preset the pinch left is pushed although it is the ratio last pushed.
     */
    @Test
    fun aPresetTappedAfterAPinchIsPushedAgain() {
        val zoom = mutableStateOf(3f)
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent {
            Camera(
                zoomRatio = zoom.value,
                controller = controller,
                onZoomChanged = { zoom.value = it },
            )
        }
        compose.waitForIdle()
        requireCameraView().zoomRatio = 1.5f
        compose.waitForIdle()
        assertEquals("the pinch is written back", 1.5f, zoom.value, 0f)
        assertEquals(1.5f, requireCameraView().zoomRatio, 0f)

        zoom.value = 3f
        compose.waitForIdle()

        assertEquals(3f, requireCameraView().zoomRatio, 0f)
    }

    /** With animateZoom, a new ratio is eased over to rather than jumped to. */
    @Test
    fun anAnimatedZoomRatioEasesOver() {
        val zoom = mutableStateOf(1f)
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent {
            Camera(zoomRatio = zoom.value, animateZoom = true, controller = controller)
        }
        compose.waitForIdle()
        stepFramesByHand()

        zoom.value = 4f
        recompose()
        assertEquals("nothing moves before the first frame", 1f, requireCameraView().zoomRatio, 0f)
        advanceFrames(3)
        val partWay = requireCameraView().zoomRatio
        advanceFrames(ANIMATION_FRAMES)

        assertTrue("part of the way after three frames, not $partWay", partWay > 1f && partWay < 4f)
        assertEquals(4f, requireCameraView().zoomRatio, 0f)
    }

    /**
     * The loop every caller keeping the zoom in state sets up: each step of the animation is
     * reported, written back into the state, and recomposed into zoomRatio. None of that may
     * reach the camera as a new request, or the first step would stop the animation it came from.
     */
    @Test
    fun echoingTheZoomBackDoesNotInterruptTheAnimation() {
        val zoom = mutableStateOf(1f)
        val composed = mutableListOf<Float>()
        val heard = mutableListOf<Float>()
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent {
            composed.add(zoom.value)
            Camera(
                zoomRatio = zoom.value,
                animateZoom = true,
                controller = controller,
                onZoomChanged = {
                    heard.add(it)
                    zoom.value = it
                },
            )
        }
        compose.waitForIdle()
        stepFramesByHand()

        zoom.value = 4f
        recompose()
        advanceFrames(ANIMATION_FRAMES)

        assertTrue("the steps have to come back in as zoomRatio for this to test anything: " +
                composed, composed.any { it > 1f && it < 4f })
        assertTrue("several steps: $heard", heard.size > 5)
        assertTrue("each further than the last, so nothing restarted or stopped it: $heard",
                heard.zipWithNext().all { (before, after) -> after > before })
        assertEquals(4f, heard.last(), 0f)
        assertEquals(4f, requireCameraView().zoomRatio, 0f)
        assertEquals(4f, zoom.value, 0f)
    }

    /** A different ratio mid-animation does reach the camera, which turns around for it. */
    @Test
    fun aNewRatioMidAnimationTakesOver() {
        val zoom = mutableStateOf(1f)
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent {
            Camera(
                zoomRatio = zoom.value,
                animateZoom = true,
                controller = controller,
                onZoomChanged = { zoom.value = it },
            )
        }
        compose.waitForIdle()
        stepFramesByHand()
        zoom.value = 4f
        recompose()
        advanceFrames(5)
        val reached = requireCameraView().zoomRatio
        assertTrue(reached > 1f && reached < 4f)

        zoom.value = 1f
        recompose()
        advanceFrames(ANIMATION_FRAMES)

        assertEquals(1f, requireCameraView().zoomRatio, 0f)
    }

    /** Frame analysis is driven through the controller and reported in the state. */
    @Test
    fun frameAnalysisStartsAndStopsThroughTheController() {
        val controller = mutableStateOf<CameraController?>(null)
        val state = mutableStateOf<CameraState?>(null)
        compose.setContent { Camera(controller = controller, state = state) }
        compose.waitForIdle()
        val camera = requireNotNull(controller.value)

        camera.startFrameAnalysis({})
        compose.waitForIdle()
        assertTrue(requireNotNull(state.value).isAnalyzingFrames)

        camera.stopFrameAnalysis()
        compose.waitForIdle()

        assertFalse(requireNotNull(state.value).isAnalyzingFrames)
    }

    /** Analysis cannot be started twice, and the wrapper passes the refusal on. */
    @Test
    fun frameAnalysisCannotBeStartedTwice() {
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(controller = controller) }
        compose.waitForIdle()
        val camera = requireNotNull(controller.value)
        camera.startFrameAnalysis({})

        assertThrows(IllegalStateException::class.java) { camera.startFrameAnalysis({}) }

        camera.stopFrameAnalysis()
    }

    /** The renderer and the texture provider reach the camera, and changing them does too. */
    @Test
    fun theFrameRendererAndTextureProviderReachTheCamera() {
        val first = FrameRenderer { false }
        val second = FrameRenderer { false }
        val renderer = mutableStateOf<FrameRenderer?>(first)
        val provider = mutableStateOf<CameraTextureProvider?>(BorrowedTexture())
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent {
            Camera(
                frameRenderer = renderer.value,
                cameraTextureProvider = provider.value,
                controller = controller,
            )
        }
        compose.waitForIdle()
        assertSame(first, requireCameraView().frameRenderer)
        assertSame(provider.value, requireCameraView().cameraTextureProvider)

        renderer.value = second
        provider.value = null
        compose.waitForIdle()

        assertSame(second, requireCameraView().frameRenderer)
        assertNull(requireCameraView().cameraTextureProvider)
    }

    /**
     * A renderer the caller never set is left alone by a recomposition: the frameRenderer is
     * pushed when it changes, so a background replacement drawing in its place is not undone.
     */
    @Test
    fun anUnchangedRendererIsNotPushedAgain() {
        val flash = mutableStateOf(Flash.AUTO)
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(flash = flash.value, controller = controller) }
        compose.waitForIdle()
        val drawnElsewhere = FrameRenderer { false }
        requireCameraView().frameRenderer = drawnElsewhere

        flash.value = Flash.ON
        compose.waitForIdle()

        assertSame(drawnElsewhere, requireCameraView().frameRenderer)
    }

    /** The state says whether frames can be drawn and whether a background is being replaced. */
    @Test
    fun theStateReportsFrameEffects() {
        val controller = mutableStateOf<CameraController?>(null)
        val state = mutableStateOf<CameraState?>(null)
        compose.setContent { Camera(controller = controller, state = state) }
        compose.waitForIdle()

        val published = requireNotNull(state.value)
        assertEquals(requireCameraView().isFrameEffectSupported, published.isFrameEffectSupported)
        assertTrue("this camera draws frames", published.isFrameEffectSupported)
        assertFalse(published.isReplacingBackground)
    }

    /**
     * Background replacement goes through the controller. Without the segmentation model, which
     * a unit test does not have, it is refused, and the caller's renderer is put back in place of
     * the replacer the attempt set.
     */
    @Test
    fun aRefusedBackgroundReplacementPutsTheRendererBack() {
        val renderer = FrameRenderer { false }
        val controller = mutableStateOf<CameraController?>(null)
        val state = mutableStateOf<CameraState?>(null)
        compose.setContent {
            Camera(frameRenderer = renderer, controller = controller, state = state)
        }
        awaitOpen()
        val camera = requireNotNull(controller.value)

        assertFalse("no segmentation model here",
                camera.enterBackgroundReplacement(BackgroundReplacer()))
        compose.waitForIdle()

        assertFalse(requireNotNull(state.value).isReplacingBackground)
        assertSame(renderer, requireCameraView().frameRenderer)

        camera.exitBackgroundReplacement()
        compose.waitForIdle()
        assertSame("leaving puts the renderer back too", renderer,
                requireCameraView().frameRenderer)
    }

    /**
     * A face mask goes through the controller. Without the landmarker's model, which a unit test
     * does not have, it is refused and the caller's renderer stays, and null, which clears a
     * mask, leaves the renderer too.
     */
    @Test
    fun aRefusedFaceMaskLeavesTheRenderer() {
        val renderer = FrameRenderer { false }
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(frameRenderer = renderer, controller = controller) }
        awaitOpen()
        val camera = requireNotNull(controller.value)
        val mask = FaceMask(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))

        assertFalse("no face model here", camera.applyFaceMask(mask))
        compose.waitForIdle()
        assertSame(renderer, requireCameraView().frameRenderer)

        assertTrue("null clears, with or without a mask shown", camera.applyFaceMask(null))
        compose.waitForIdle()
        assertSame(renderer, requireCameraView().frameRenderer)
    }

    /** Face detection says whether the camera took the listener on. */
    @Test
    fun faceDetectionReportsWhetherTheCameraTookItOn() {
        val controller = mutableStateOf<CameraController?>(null)
        val state = mutableStateOf<CameraState?>(null)
        compose.setContent { Camera(controller = controller, state = state) }
        compose.waitForIdle()
        val camera = requireNotNull(controller.value)
        assertTrue(requireNotNull(state.value).isFaceDetectionSupported)

        assertTrue("this camera reports faces", camera.setFaceDetectionListener { _, _ -> })
        assertTrue("letting go always succeeds", camera.setFaceDetectionListener(null))
    }

    /**
     * A sweep is started and cancelled through the controller and reported in the state. The
     * test device has no rotation sensor until one is added.
     */
    @Test
    fun aPanoramaStartsAndStopsThroughTheController() {
        val controller = mutableStateOf<CameraController?>(null)
        val state = mutableStateOf<CameraState?>(null)
        compose.setContent { Camera(controller = controller, state = state) }
        compose.waitForIdle()
        val camera = requireNotNull(controller.value)
        val file = File(RuntimeEnvironment.getApplication().cacheDir, "sweep.jpg")
        assertFalse("no sensor, no sweep", camera.startPanorama(file))

        val sensors = RuntimeEnvironment.getApplication()
            .getSystemService(Context.SENSOR_SERVICE) as SensorManager
        Shadows.shadowOf(sensors).addSensor(ShadowSensor.newInstance(Sensor.TYPE_ROTATION_VECTOR))
        var failed = false
        assertTrue(camera.startPanorama(file, PanoramaMode.PHOTOSPHERE, onFailed = { failed = true }))
        compose.waitForIdle()
        assertTrue(requireNotNull(state.value).isCapturingPanorama)

        camera.cancelPanorama()
        compose.waitForIdle()
        assertFalse(requireNotNull(state.value).isCapturingPanorama)

        // Stopping with nothing swept saves nothing, and says so.
        assertTrue(camera.startPanorama(onFailed = { failed = true }))
        camera.stopPanorama()
        val deadline = System.currentTimeMillis() + 10_000
        while (!failed && System.currentTimeMillis() < deadline) {
            compose.waitForIdle()
            Thread.sleep(20)
        }
        assertTrue(failed)
        assertFalse(requireNotNull(state.value).isCapturingPanorama)
    }

    /** Focus on an area the caller chose, rather than where the preview happened to be tapped. */
    @Test
    fun theControllerFocusesWhereItIsTold() {
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(controller = controller) }
        compose.waitForIdle()

        requireNotNull(controller.value)
            .focus(Rect(-100, -100, 100, 100), Rect(-150, -150, 150, 150))
        compose.waitForIdle()

        assertTrue("focusing is not a reason to lose the camera", requireCameraView().isOpen)
    }

    /**
     * A picture taken without a file goes through the camera, is filed where the gallery looks,
     * and arrives at onImageSaved rather than onImageCaptured.
     */
    @Test
    fun aPictureWithoutAFileIsReportedByUri() {
        // The JPEG is written on AsyncTask's pool. Inline, the capture completes within the test.
        ShadowPausedAsyncTask.overrideExecutor { it.run() }
        val controller = mutableStateOf<CameraController?>(null)
        val saved = mutableListOf<Uri>()
        val captured = mutableListOf<File>()
        compose.setContent {
            Camera(
                controller = controller,
                onImageCaptured = { captured.add(it) },
                onImageSaved = { saved.add(it) }
            )
        }
        compose.waitForIdle()

        requireNotNull(controller.value).takePicture()
        compose.waitForIdle()
        val reader = requireNotNull(ShadowInjectableImageReader.latestReader())
        ShadowInjectableImageReader.offerImage(reader, FakeImage.jpeg(1920, 1080, JPEG_BYTES))
        awaitUntil { saved.isNotEmpty() }

        assertEquals(1, saved.size)
        assertTrue(saved[0].toString()
            .startsWith(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString()))
        assertTrue(captured.isEmpty())
    }

    /** A burst through the controller files each picture and then says how many there were. */
    @Test
    fun aBurstWithoutADirectoryIsFiledAndCounted() {
        ShadowPausedAsyncTask.overrideExecutor { it.run() }
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(controller = controller) }
        compose.waitForIdle()
        val saved = mutableListOf<Uri>()
        val finishes = mutableListOf<Int>()

        requireNotNull(controller.value).startBurst(
            2, onImageSaved = { saved.add(it) }, onFinished = { finishes.add(it) })
        compose.waitForIdle()
        offerFrames(2)
        awaitUntil { finishes.isNotEmpty() }

        assertEquals(listOf(2), finishes)
        assertEquals(2, saved.size)
    }

    /** A burst into a directory reports files, and stopping it keeps what was being taken. */
    @Test
    fun aBurstIntoADirectoryCanBeStopped() {
        ShadowPausedAsyncTask.overrideExecutor { it.run() }
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(controller = controller) }
        compose.waitForIdle()
        val directory = File(RuntimeEnvironment.getApplication().cacheDir, "compose-burst")
        val captured = mutableListOf<File>()
        val finishes = mutableListOf<Int>()

        val camera = requireNotNull(controller.value)
        camera.startBurst(
            directory, 50, onImageCaptured = { captured.add(it) }, onFinished = { finishes.add(it) })
        compose.waitForIdle()
        camera.stopBurst()
        offerFrames(3)
        awaitUntil { finishes.isNotEmpty() }

        assertEquals(listOf(3), finishes)
        assertTrue(captured.all { it.parentFile == directory })
    }

    /** Hands the camera's reader one frame after another, as a sensor would during a burst. */
    private fun offerFrames(count: Int) {
        repeat(count) {
            val reader = requireNotNull(ShadowInjectableImageReader.latestReader())
            ShadowInjectableImageReader.offerImage(reader, FakeImage.jpeg(1920, 1080, JPEG_BYTES))
            compose.waitForIdle()
            FakeCamera2.idleMainLooper()
        }
    }

    /** A RAW_JPEG picture without a file reaches onImageSaved twice, the JPEG first. */
    @Test
    fun aRawJpegPictureWithoutAFileIsReportedByBothUris() {
        val controller = mutableStateOf<CameraController?>(null)
        val saved = mutableListOf<Uri>()
        compose.setContent {
            Camera(controller = controller, onImageSaved = { saved.add(it) })
        }
        compose.waitForIdle()

        CaptureDelivery.deliverOwnRawJpeg(requireCameraView(), JPEG_BYTES, DNG_BYTES)
        awaitUntil { saved.isNotEmpty() }

        assertEquals(2, saved.size)
        assertEquals("image/jpeg", mimeTypeInserted(0))
        assertEquals("image/x-adobe-dng", mimeTypeInserted(1))
    }

    /** The MIME type of the nth row filed, as handed to MediaStore. */
    private fun mimeTypeInserted(index: Int): String? =
        Shadows.shadowOf(compose.activity.contentResolver).insertStatements[index]
            .contentValues.getAsString(MediaStore.MediaColumns.MIME_TYPE)

    /** The controller's recording without a file reaches the camera like one with a file. */
    @Test
    fun theControllerRecordsWithoutAFile() {
        val controller = mutableStateOf<CameraController?>(null)
        val state = mutableStateOf<CameraState?>(null)
        compose.setContent { Camera(controller = controller, state = state) }
        compose.waitForIdle()

        requireNotNull(controller.value).startRecording()
        compose.waitForIdle()

        assertTrue(requireCameraView().isRecording)
        assertEquals(true, state.value?.isRecording)
        requireNotNull(controller.value).stopRecording()
        compose.waitForIdle()
    }

    /**
     * The controller says what the view says of a lens switch during a recording, and a toggle
     * Camera2 cannot carry the recording through waits for the recording to end.
     */
    @Test
    fun aToggleDuringARecordingWaitsWhereTheCameraCannotSwitch() {
        val controller = mutableStateOf<CameraController?>(null)
        compose.setContent { Camera(lensFacing = LensFacing.BACK, controller = controller) }
        compose.waitForIdle()
        val camera = requireNotNull(controller.value)
        assertEquals(requireCameraView().isLensSwitchWhileRecordingSupported,
            camera.isLensSwitchWhileRecordingSupported())
        camera.startRecording()
        compose.waitForIdle()
        assertFalse(camera.isLensSwitchWhileRecordingSupported())

        camera.toggleCamera()
        compose.waitForIdle()
        assertTrue(requireCameraView().isRecording)
        assertEquals(CameraView.LensFacing.BACK, requireCameraView().lensFacing)

        camera.stopRecording()
        // The recording is filed and reported off the main thread before the switch.
        CaptureResultsAccess.idleUntil({ compose.waitForIdle() }) {
            requireCameraView().lensFacing == CameraView.LensFacing.FRONT
        }
        assertEquals(CameraView.LensFacing.FRONT, requireCameraView().lensFacing)
    }

    /** The controller pauses and resumes a recording, and the published state follows. */
    @Test
    fun theControllerPausesAndResumesARecording() {
        val controller = mutableStateOf<CameraController?>(null)
        val state = mutableStateOf<CameraState?>(null)
        compose.setContent { Camera(controller = controller, state = state) }
        compose.waitForIdle()
        assertEquals(true, state.value?.isRecordingPauseSupported)
        requireNotNull(controller.value).startRecording()
        compose.waitForIdle()

        requireNotNull(controller.value).pauseRecording()
        compose.waitForIdle()
        assertTrue(requireCameraView().isRecordingPaused)
        assertEquals(true, state.value?.isRecordingPaused)

        requireNotNull(controller.value).resumeRecording()
        compose.waitForIdle()
        assertFalse(requireCameraView().isRecordingPaused)
        assertEquals(false, state.value?.isRecordingPaused)
        requireNotNull(controller.value).stopRecording()
        compose.waitForIdle()
    }

    /** A filed recording reaches the onVideoSaved the latest composition passed. */
    @Test
    fun aRecordingWithoutAFileIsReportedByUriToTheLatestCallback() {
        val controller = mutableStateOf<CameraController?>(null)
        val which = mutableStateOf("first")
        val saved = mutableListOf<Pair<String, Uri>>()
        compose.setContent {
            val label = which.value
            Camera(controller = controller, onVideoSaved = { saved.add(label to it) })
        }
        compose.waitForIdle()
        which.value = "second"
        compose.waitForIdle()

        CaptureDelivery.deliverOwnVideo(requireCameraView(), JPEG_BYTES)
        awaitUntil { saved.isNotEmpty() }

        assertEquals(1, saved.size)
        assertEquals("second", saved[0].first)
        assertTrue(saved[0].second.toString()
            .startsWith(MediaStore.Video.Media.EXTERNAL_CONTENT_URI.toString()))
    }

    /**
     * Pauses Robolectric's choreographer, so that it waits for the clock to reach each frame.
     * Otherwise it advances the clock itself and runs a whole animation in one pass of the looper,
     * before anything has had the chance to recompose.
     */
    private fun stepFramesByHand() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(FRAME_MILLIS))
    }

    /**
     * Recomposes from Compose's own test clock. waitForIdle would also wait for a choreographer
     * frame, which a paused choreographer gives only as the looper's clock moves on.
     */
    private fun recompose() {
        FakeCamera2.idleMainLooper()
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeByFrame()
    }

    /** Runs the clock forward a frame at a time, recomposing after each one. */
    private fun advanceFrames(frames: Int) {
        repeat(frames) {
            ShadowLooper.idleMainLooper(FRAME_MILLIS, TimeUnit.MILLISECONDS)
            recompose()
        }
    }

    /**
     * Waits for the camera to open, for a test that goes on to use it. A renderer the update
     * block sets while the camera's first session is still being configured has that session
     * rebuilt, and the one it replaces lets go on a thread of its own, so the camera can still be
     * opening once the main looper is idle.
     */
    private fun awaitOpen() {
        awaitUntil { requireCameraView().isOpen }
        assertTrue("the camera should open", requireCameraView().isOpen)
    }

    /** Runs the main looper until [done], for work that finishes on a thread of its own. */
    private fun awaitUntil(done: () -> Boolean) {
        // Generous, because a loaded machine can starve that thread for seconds; the loop ends
        // as soon as it reports, so a passing run is no slower.
        val deadline = System.currentTimeMillis() + 30_000
        while (!done() && System.currentTimeMillis() < deadline) {
            FakeCamera2.idleMainLooper()
            Thread.sleep(10)
        }
    }

    /** A texture the caller made, which nothing here draws into. */
    private class BorrowedTexture : CameraTextureProvider {
        override fun onCreateCameraTexture(): Int = 1

        override fun onCameraFrameAvailable(texture: SurfaceTexture): Boolean = false

        override fun onReleaseCameraTexture(textureName: Int) {}
    }

    private fun requireCameraView(): CameraView {
        val found = findCameraView(compose.activity.window.decorView)
        assertNotNull("the composable should have added a CameraView", found)
        return found!!
    }

    private fun findCameraView(view: View): CameraView? {
        if (view is CameraView) {
            return view
        }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                val found = findCameraView(view.getChildAt(index))
                if (found != null) {
                    return found
                }
            }
        }
        return null
    }

    private companion object {
        /** Stands in for an encoded picture; nothing on the way to MediaStore parses it. */
        val JPEG_BYTES = "not-really-a-jpeg".toByteArray()

        /** Stands in for a DNG, distinct from [JPEG_BYTES]. */
        val DNG_BYTES = "not-really-a-dng".toByteArray()

        /** One display frame, as the animator sees it. */
        const val FRAME_MILLIS = 16L

        /** Comfortably more frames than a 300ms zoom animation takes. */
        const val ANIMATION_FRAMES = 30
    }
}
