package com.xlythe.camera.compose

import android.Manifest
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.ColorSpaceTransform
import android.util.Range
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.AndroidComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runAndroidComposeUiTest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xlythe.view.camera.CameraView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowCameraCharacteristics
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Controls on Android, through camera-view's own setters on its Camera2 backend: what an open
 * camera says it can set, each setter reaching the view, a camera opening at the defaults
 * whatever the last one was set to, and a focus answered as camera-view answers it.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
// At API 34, as the module's other host tests are.
@Config(sdk = [34], shadows = [ShadowSurfaceTextureView::class, ShadowCameraExtensions::class])
class CameraViewControlTest {
    private val app = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA2)
    }

    @After
    fun tearDown() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO)
    }

    /**
     * The back camera zooms to 4x, compensates two stops either way in sixths, focuses and
     * meters at a point and holds both; it has no flash and one lens. The front camera does no
     * more than focus and meter.
     */
    @Test
    fun anOpenCameraSaysWhichControlsItHas() = runAndroidComposeUiTest<ComponentActivity> {
        FakeCameras.addBackAndFront(app)
        val harness = compose()

        val back = harness.openAndWait("BACK").capabilities
        assertEquals(
            Capability.Supported(SupportedRange(1f..FakeCameras.BACK_MAX_ZOOM, 0f)),
            back.zoomRatio)
        assertEquals(Capability.Supported(SupportedRange(-2f..2f, 1f / 6)), back.exposureCompensation)
        for (supported in listOf(
            back.focusPoint, back.meteringPoint, back.focusLock, back.exposureLock)) {
            assertEquals(Capability.Supported(Unit), supported)
        }
        assertEquals(Capability.Unsupported, back.torch, "it has no flash")
        assertEquals(Capability.Unsupported, back.lensSelection, "it has one lens")

        val front = harness.openAndWait("FRONT").capabilities
        assertEquals(Capability.Unsupported, front.zoomRatio)
        assertEquals(Capability.Unsupported, front.exposureCompensation)
        assertEquals(Capability.Supported(Unit), front.focusPoint)
    }

    @Test
    fun eachSetterReachesTheCamera() = runAndroidComposeUiTest<ComponentActivity> {
        addBackWithAFlash()
        val harness = compose()
        harness.openAndWait("BACK")
        val view = assertNotNull(harness.view())

        assertEquals(2f, harness.ask { setZoomRatio(2f) })
        assertEquals(1f, harness.ask { setExposureCompensation(1f) })
        harness.ask { setTorchEnabled(true) }
        harness.ask { setFocusLocked(true) }
        harness.ask { setExposureLocked(true) }

        assertEquals(2f, view.zoomRatio)
        assertEquals(6, view.exposureCompensation, "a stop is six of the camera's sixths")
        assertTrue(view.isTorchEnabled)
        assertTrue(view.isFocusLocked)
        assertTrue(view.isExposureLocked)
        assertEquals(
            CameraControls(
                zoomRatio = 2f, exposureCompensation = 1f, torchEnabled = true,
                focusLocked = true, exposureLocked = true),
            harness.session.controls.value)
        assertEquals(
            ControlFailure.Unsupported,
            assertIs<ControlException>(harness.attempt { setLens(null) }).failure,
            "a camera with one lens has none to hold")
    }

    /**
     * A back camera with a manual sensor and colour calibration takes ISO 100 to 3200, 1/8000 s
     * to 1/2 s, focus from infinity to 10 diopters and colour temperatures; the front camera,
     * with none of them, says so. The view keeps each setting, and null hands it back.
     */
    @Test
    fun manualControlsReachTheCamera() = runAndroidComposeUiTest<ComponentActivity> {
        addBackWithAManualSensor()
        FakeCameras.add(
            app, FakeCameras.FRONT_ID,
            FakeCameras.characteristics(CameraMetadata.LENS_FACING_FRONT, 270))
        val harness = compose()

        val back = harness.openAndWait("BACK").capabilities
        assertEquals(Capability.Supported(SupportedRange(100f..3200f, 1f)), back.iso)
        assertEquals(Capability.Supported(SupportedRange(0.000125f..0.5f, 0f)), back.exposureTime)
        assertEquals(
            Capability.Supported(FocusDistances(SupportedRange(0f..10f, 0f), calibrated = true)),
            back.focusDistance)
        assertEquals(
            Capability.Supported(SupportedRange(2000f..10000f, 1f)), back.colorTemperature)
        val view = assertNotNull(harness.view())

        assertEquals(400f, harness.ask { setIso(400f) })
        assertEquals(0.01f, harness.ask { setExposureTime(0.01f) })
        assertEquals(2f, harness.ask { setFocusDistance(2f) })
        assertEquals(5500f, harness.ask { setColorTemperature(5500f) })
        assertEquals(400, view.iso)
        assertEquals(10_000_000L, view.getExposureTime(TimeUnit.NANOSECONDS))
        assertEquals(2f, view.focusDistance)
        assertEquals(5500, view.colorTemperature)
        assertEquals(
            CameraControls(
                iso = 400f, exposureTime = 0.01f, focusDistance = 2f, colorTemperature = 5500f),
            harness.session.controls.value)

        assertEquals(null, harness.ask { setIso(null) })
        assertEquals(null, harness.ask { setFocusDistance(null) })
        assertEquals(CameraView.ISO_AUTO, view.iso)
        assertEquals(10_000_000L, view.getExposureTime(TimeUnit.NANOSECONDS), "still the app's")
        assertEquals(CameraView.FOCUS_DISTANCE_AUTO, view.focusDistance)

        val front = harness.openAndWait("FRONT").capabilities
        assertEquals(CameraControls(), harness.session.controls.value)
        assertEquals(CameraView.EXPOSURE_TIME_AUTO, view.getExposureTime(TimeUnit.NANOSECONDS))
        assertEquals(CameraView.COLOR_TEMPERATURE_AUTO, view.colorTemperature)
        for (none in listOf(front.iso, front.exposureTime, front.colorTemperature)) {
            assertEquals(Capability.Unsupported, none)
        }
        assertEquals(Capability.Unsupported, front.focusDistance)
        assertEquals(
            ControlFailure.Unsupported,
            assertIs<ControlException>(harness.attempt { setIso(100f) }).failure)
    }

    /** camera-view keeps its settings from one camera to the next; the session's cameras don't. */
    @Test
    fun aCameraOpensAtTheDefaultsWhateverTheLastWasSetTo() =
        runAndroidComposeUiTest<ComponentActivity> {
            FakeCameras.addBackAndFront(app)
            val harness = compose()
            harness.openAndWait("BACK")
            harness.ask { setZoomRatio(3f) }
            harness.ask { setExposureCompensation(-1f) }
            harness.ask { setExposureLocked(true) }
            harness.ask { setFocusLocked(true) }

            harness.openAndWait("FRONT")
            val view = assertNotNull(harness.view())
            assertEquals(CameraControls(), harness.session.controls.value)
            assertEquals(0, view.exposureCompensation)
            assertFalse(view.isExposureLocked)
            assertFalse(view.isFocusLocked)

            harness.openAndWait("BACK")
            assertEquals(1f, view.zoomRatio)
            assertEquals(0, view.exposureCompensation)
            assertFalse(view.isExposureLocked)
        }

    /**
     * A focus the camera takes is answered as camera-view answers it: here, where the camera
     * never reports converging, false once camera-view stops waiting. A second replaces a first
     * still waiting, which is answered false at once.
     */
    @Test
    fun aFocusIsAnsweredAsCameraViewAnswersIt() = runAndroidComposeUiTest<ComponentActivity> {
        FakeCameras.addBackAndFront(app)
        val harness = compose()
        harness.openAndWait("BACK")

        val first = harness.launch { focusAt(Offset(0.25f, 0.25f)) }
        idleFor(100)
        assertEquals(null, first.result, "the camera took it, and is focusing")
        val second = harness.launch { focusAt(Offset(0.75f, 0.75f)) }
        idleFor(100)
        assertEquals(false, first.result?.getOrThrow(), "the second replaced it")
        assertEquals(null, second.result)
        idleFor(CAMERA_VIEW_FOCUS_TIMEOUT_MILLIS)
        assertEquals(false, second.result?.getOrThrow())
    }

    /**
     * The session's look is drawn on the view through camera-view's own filter, holding the very
     * look the shared one means, for every camera the session opens; a look that grades nothing
     * takes the filter off again.
     */
    @Test
    fun theSessionsLookIsDrawnOnTheViewForEveryCamera() = runAndroidComposeUiTest<ComponentActivity> {
        FakeCameras.addBackAndFront(app)
        val harness = compose()
        val look = Look(ColorMatrix().apply { setToSaturation(0f) }, intensity = 0.5f)
        harness.session.setLook(look)
        harness.openAndWait("BACK")
        val view = assertNotNull(harness.view())
        await("the look is drawn") { (view.frameRenderer as? EffectsRenderer)?.filter?.look != null }
        assertEquals(cameraViewLook(look, null), (view.frameRenderer as EffectsRenderer).filter.look)
        // Once GL has had its chance to start, the camera says whether it draws the look.
        idleFor(1_100)
        assertEquals(
            supportedIf(view.isFrameEffectSupported),
            assertIs<CameraSessionState.Open>(harness.session.state.value).capabilities.look)

        harness.openAndWait("FRONT")
        assertEquals(cameraViewLook(look, null), (view.frameRenderer as? EffectsRenderer)?.filter?.look)

        harness.session.setLook(Look(intensity = 0.5f))
        await("the filter comes off") { view.frameRenderer == null }
        harness.session.setLook(look)
        await("the look is drawn again") { view.frameRenderer != null }
        harness.session.setLook(null)
        await("the filter comes off again") { view.frameRenderer == null }
        assertEquals(null, harness.session.look.value)
    }

    /**
     * The session's overlays are drawn on the view by the look's renderer, which stays on while
     * either is set and comes off once neither is; the camera says it draws them where it draws
     * a look.
     */
    @Test
    fun theSessionsOverlaysAreDrawnOnTheViewBesideTheLook() = runAndroidComposeUiTest<ComponentActivity> {
        FakeCameras.addBackAndFront(app)
        val harness = compose()
        // A bitmap made as an app makes one, which Robolectric can make.
        val image = Bitmap.createBitmap(8, 4, Bitmap.Config.ARGB_8888).asImageBitmap()
        val overlay = CameraOverlay(image, Rect(0.5f, 0.5f, 1f, 1f), alpha = 0.5f)
        harness.session.setOverlays(listOf(overlay))
        harness.openAndWait("BACK")
        val view = assertNotNull(harness.view())
        await("the overlays are drawn") { view.frameRenderer is EffectsRenderer }
        assertEquals(null, (view.frameRenderer as EffectsRenderer).filter.look, "with no look")
        idleFor(1_100)
        val capabilities = assertIs<CameraSessionState.Open>(harness.session.state.value).capabilities
        assertEquals(supportedIf(view.isFrameEffectSupported), capabilities.overlays)
        assertEquals(capabilities.look, capabilities.overlays)

        val look = Look(ColorMatrix().apply { setToSaturation(0f) })
        harness.session.setLook(look)
        await("the look joins them") { (view.frameRenderer as? EffectsRenderer)?.filter?.look != null }
        harness.session.setOverlays(emptyList())
        idleFor(200)
        assertIs<EffectsRenderer>(view.frameRenderer, "the look still draws")
        harness.session.setLook(null)
        await("the renderer comes off once nothing is drawn") { view.frameRenderer == null }
        harness.session.setOverlays(listOf(overlay))
        await("the overlays are drawn again") { view.frameRenderer is EffectsRenderer }
        harness.openAndWait("FRONT")
        assertIs<EffectsRenderer>(view.frameRenderer, "for every camera")
    }

    /** The back camera, with a flash. */
    /**
     * Registers a back camera with a manual sensor, a lens that focuses from infinity to 10
     * diopters, and the colour calibration that white balance by temperature works from.
     */
    private fun addBackWithAManualSensor() {
        FakeCameras.add(
            app, FakeCameras.BACK_ID,
            FakeCameras.characteristics(CameraMetadata.LENS_FACING_BACK, 90).also {
                val shadow = Shadow.extract<ShadowCameraCharacteristics>(it)
                shadow.set(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
                    intArrayOf(
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE,
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR,
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING))
                shadow.set(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE, Range(100, 3200))
                shadow.set(
                    CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE,
                    Range(125_000L, 500_000_000L))
                shadow.set(
                    CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES,
                    intArrayOf(CameraMetadata.CONTROL_AF_MODE_OFF, CameraMetadata.CONTROL_AF_MODE_AUTO))
                shadow.set(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE, 10f)
                shadow.set(
                    CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION,
                    CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE)
                shadow.set(
                    CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES,
                    intArrayOf(CameraMetadata.CONTROL_AWB_MODE_OFF, CameraMetadata.CONTROL_AWB_MODE_AUTO))
                shadow.set(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1, IDENTITY)
                shadow.set(CameraCharacteristics.SENSOR_FORWARD_MATRIX1, IDENTITY)
                shadow.set(
                    CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1,
                    CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65)
            })
    }

    private fun addBackWithAFlash() {
        FakeCameras.add(
            app, FakeCameras.BACK_ID,
            FakeCameras.characteristics(CameraMetadata.LENS_FACING_BACK, 90).also {
                val shadow = Shadow.extract<ShadowCameraCharacteristics>(it)
                shadow.set(CameraCharacteristics.FLASH_INFO_AVAILABLE, true)
                shadow.set(
                    CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM,
                    FakeCameras.BACK_MAX_ZOOM)
                shadow.set(
                    CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE, FakeCameras.EXPOSURE_RANGE)
                shadow.set(
                    CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP, FakeCameras.EXPOSURE_STEP)
            })
    }

    /** Something asked of the session, and how it came out once it has. */
    private class Asked<T> {
        /** What the session answered, or why it didn't, once it has. */
        @Volatile
        var result: Result<T>? = null
    }

    /** A session in a viewfinder, and what a test asks of it. */
    private class Harness(
        /** The test composing it. */
        private val test: AndroidComposeUiTest<ComponentActivity>,
    ) {
        /** The session, once composed. */
        lateinit var session: CameraSession

        /** The composition's scope, to ask the session in. */
        lateinit var scope: CoroutineScope

        /** The lifecycle the session runs in, resumed. */
        val lifecycle = object : LifecycleOwner {
            /** Where the lifecycle stands. */
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }

            override val lifecycle: Lifecycle
                get() = registry
        }

        /** The camera-view the viewfinder shows. */
        fun view(): BridgedCameraView? = test.cameraView()

        /** Opens the camera camera-view names [facing] and waits until it streams. */
        fun openAndWait(facing: String): CameraSessionState.Open {
            var result: CameraSessionState? = null
            scope.launch { result = session.open(CameraId(facing)) }
            test.await("$facing opens") { result is CameraSessionState.Open }
            return assertIs<CameraSessionState.Open>(result)
        }

        /** Asks [block] of the session, without waiting for its answer. */
        fun <T> launch(block: suspend CameraSession.() -> T): Asked<T> {
            val asked = Asked<T>()
            scope.launch { asked.result = runCatching { session.block() } }
            return asked
        }

        /** Asks [block] of the session and waits for its answer, which it returns. */
        fun <T> ask(block: suspend CameraSession.() -> T): T {
            val asked = launch(block)
            test.await("the session answers") { asked.result != null }
            return asked.result!!.getOrThrow()
        }

        /** Asks [block] of the session and returns what it threw. */
        fun attempt(block: suspend CameraSession.() -> Unit): Throwable {
            val asked = launch(block)
            test.await("the session answers") { asked.result != null }
            return assertNotNull(asked.result!!.exceptionOrNull())
        }
    }

    /** Composes a session and a viewfinder over it. */
    private fun AndroidComposeUiTest<ComponentActivity>.compose(): Harness {
        val harness = Harness(this)
        setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides harness.lifecycle) {
                Content(harness)
            }
        }
        waitForIdle()
        return harness
    }

    @Composable
    private fun Content(harness: Harness) {
        val session = rememberCameraSession()
        val scope = rememberCoroutineScope()
        SideEffect {
            harness.session = session
            harness.scope = scope
        }
        val side = with(LocalDensity.current) { VIEW_PIXELS.toDp() }
        Viewfinder(session, Modifier.requiredSize(side, side))
    }

    private companion object {
        /** The viewfinder's side, in pixels. */
        const val VIEW_PIXELS = 320

        /** A colour transform that changes nothing: a sensor whose colours are CIE XYZ's. */
        val IDENTITY = ColorSpaceTransform(
            intArrayOf(1, 1, 0, 1, 0, 1, 0, 1, 1, 1, 0, 1, 0, 1, 0, 1, 1, 1))

        /** Supported where [supported], and otherwise unsupported. */
        fun supportedIf(supported: Boolean): Capability<Unit> =
            if (supported) Capability.Supported(Unit) else Capability.Unsupported

        /** How long camera-view waits for a focus to converge before answering false. */
        const val CAMERA_VIEW_FOCUS_TIMEOUT_MILLIS = 3_100L
    }
}

/** Lets the main looper run, and its clock advance, until [condition] holds. */
@OptIn(ExperimentalTestApi::class)
private fun AndroidComposeUiTest<*>.await(description: String, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 10_000
    while (!condition()) {
        check(System.currentTimeMillis() < deadline) { "Timed out waiting until $description" }
        waitForIdle()
        ShadowLooper.idleMainLooper(FRAME_MILLIS, TimeUnit.MILLISECONDS)
        Thread.sleep(2)
    }
    waitForIdle()
}

/** Lets [millis] of the main looper's time pass. */
@OptIn(ExperimentalTestApi::class)
private fun AndroidComposeUiTest<*>.idleFor(millis: Long) {
    var left = millis
    while (left > 0) {
        waitForIdle()
        ShadowLooper.idleMainLooper(FRAME_MILLIS, TimeUnit.MILLISECONDS)
        left -= FRAME_MILLIS
    }
    waitForIdle()
}

/** The camera-view behind the viewfinder, while one shows it. */
@OptIn(ExperimentalTestApi::class)
private fun AndroidComposeUiTest<*>.cameraView(): BridgedCameraView? =
    assertNotNull(activity).window.decorView.findCameraView()

/** This view, or the first of its descendants, that's a bridged camera-view. */
private fun View.findCameraView(): BridgedCameraView? = when (this) {
    is BridgedCameraView -> this
    is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).findCameraView() }
    else -> null
}

/** A frame's worth of the main looper's time. */
private const val FRAME_MILLIS = 16L
