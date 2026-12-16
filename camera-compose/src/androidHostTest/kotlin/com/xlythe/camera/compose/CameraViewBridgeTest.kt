package com.xlythe.camera.compose

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Matrix
import android.hardware.Camera
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.display.DisplayManager
import android.os.Handler
import android.view.Display
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.AndroidComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runAndroidComposeUiTest
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.PortraitReaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowCamera
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The session on Android, over camera-view's own CameraView and its Camera2 backend, against
 * Robolectric's camera service: what it lists, how it opens, where the frames land, and what it
 * says as the viewfinder, the lifecycle, the permission and other apps take the camera away.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
// Composed at API 34, as the module's other host tests are: Compose's own view needs a platform
// call Robolectric stopped standing in for after it.
@Config(sdk = [34], shadows = [ShadowSurfaceTextureView::class, ShadowCameraExtensions::class])
class CameraViewBridgeTest {
    private val app = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        ShadowCameraExtensions.reset()
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA2)
        FakeCameras.addBackAndFront(app)
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
    }

    @After
    fun tearDown() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO)
        // Lets a question the service held go, so it holds up no later test.
        ShadowCameraExtensions.reset()
    }

    @Test
    fun theCamerasAreCameraViewsOnePerFacing() = runAndroidComposeUiTest<ComponentActivity> {
        val harness = compose()

        assertEquals(
            listOf(
                CameraInfo(CameraId("BACK"), CameraFacing.BACK, null, listOf(CameraLens(1f)), emptyList()),
                CameraInfo(CameraId("FRONT"), CameraFacing.FRONT, null, listOf(CameraLens(1f)), emptyList()),
            ),
            harness.session.cameras.value)
    }

    /**
     * A camera opens and says what it can do at once, though the phone maker's extension service
     * never answers which photo modes it runs: those are pending, and a mode can't be turned on,
     * and nothing waits on the main thread for the answer.
     */
    @Test
    fun aCameraWhoseExtensionServiceNeverAnswersOpensWithItsPhotoModesPending() =
        runAndroidComposeUiTest<ComponentActivity> {
            ShadowCameraExtensions.neverAnswer()
            val harness = compose()

            val open = harness.openAndWait("BACK")

            val pending = Capability.Unavailable(UnavailableReason.Pending)
            assertEquals(PhotoMode.entries.associateWith { pending }, open.capabilities.photoModes)
            await("the service is asked") { ShadowCameraExtensions.asked == 1 }
            val now = assertIs<CameraSessionState.Open>(harness.session.state.value)
            assertEquals(PhotoMode.entries.associateWith { pending }, now.capabilities.photoModes)
            var refused: Throwable? = null
            harness.scope.launch {
                refused = runCatching { harness.session.setPhotoMode(PhotoMode.NIGHT) }
                    .exceptionOrNull()
            }
            await("the mode is refused") { refused != null }
            assertEquals(
                ControlFailure.Unavailable(UnavailableReason.Pending),
                assertIs<ControlException>(refused).failure)
        }

    /**
     * Once camera-view answers, off the main thread, the camera's photo modes are as it says,
     * and each camera is asked once however often it opens.
     */
    @Test
    fun aCamerasPhotoModesAreKnownOnceCameraViewAnswers() =
        runAndroidComposeUiTest<ComponentActivity> {
            val harness = compose()

            harness.openAndWait("BACK")
            val view = assertNotNull(cameraView())
            await("the modes are known") {
                (harness.session.state.value as? CameraSessionState.Open)?.capabilities
                    ?.photoModes?.values?.none {
                        it == Capability.Unavailable(UnavailableReason.Pending)
                    } == true
            }

            val open = assertIs<CameraSessionState.Open>(harness.session.state.value)
            assertEquals(
                PhotoMode.entries.associateWith {
                    when {
                        view.isPhotoModeSupported(it.toCameraView()) -> Capability.Supported(Unit)
                        // Background blur without ML Kit's segmenter waits for the app to add it.
                        it == PhotoMode.BACKGROUND_BLUR && !PortraitReaders.hasSegmenter() ->
                            Capability.Unavailable(UnavailableReason.ModelMissing)
                        else -> Capability.Unsupported
                    }
                },
                open.capabilities.photoModes)
            assertEquals(Capability.Supported(Unit), open.capabilities.photoModes[PhotoMode.NIGHT])
            harness.session.close()
            val again = harness.openAndWait("BACK")
            assertEquals(open.capabilities.photoModes, again.capabilities.photoModes)
            assertEquals(1, ShadowCameraExtensions.asked)
        }

    @Test
    fun aCameraOpensThroughCameraViewAndStreamsIntoTheViewfinder() =
        runAndroidComposeUiTest<ComponentActivity> {
            val harness = compose()

            val open = harness.openAndWait("BACK")

            val view = assertNotNull(cameraView())
            assertEquals(CameraView.Backend.CAMERA2, view.backend)
            assertTrue(view.isOpen, "camera-view's own camera is open")
            assertEquals(CameraView.LensFacing.BACK, view.lensFacing)
            val geometry = assertNotNull(harness.geometry())
            assertEquals(PreviewGeometry(geometry.buffer, 90, false), geometry)
            assertEquals(CameraFormat(geometry.buffer, listOf(30f..30f, 60f..60f)), open.format)
            assertEquals(Capability.Supported(Unit), open.capabilities.photo)
            assertEquals(Capability.Supported(Unit), open.capabilities.video)
            assertEquals(
                Capability.Supported(SupportedRange(1f..FakeCameras.BACK_MAX_ZOOM, 0f)),
                open.capabilities.zoomRatio)
            val exposure = assertIs<Capability.Supported<SupportedRange>>(
                open.capabilities.exposureCompensation).value
            assertClose(-2f, exposure.range.start)
            assertClose(2f, exposure.range.endInclusive)
            assertClose(1f / 6, exposure.step)

            val listed = harness.session.cameras.value.first { it.id == CameraId("BACK") }
            assertEquals(listOf(open.format), listed.formats, "the format it streamed is listed")
            assertEquals(listed, open.camera)

            // And it opens in that format again by name.
            harness.session.close()
            harness.openAndWait("BACK", open.format)
        }

    /**
     * The old camera API's backend sizes its frames only after it asks for their transform, and
     * the camera still opens with them known.
     */
    @Test
    fun aCameraOpensThroughTheOldCameraApiToo() = runAndroidComposeUiTest<ComponentActivity> {
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY)
        ShadowCamera.addCameraInfo(0, Camera.CameraInfo().apply {
            facing = Camera.CameraInfo.CAMERA_FACING_BACK
            orientation = 90
        })
        try {
            val harness = compose()

            val open = harness.openAndWait("BACK")

            val view = assertNotNull(cameraView())
            assertEquals(CameraView.Backend.LEGACY, view.backend)
            assertTrue(view.isOpen, "camera-view's own camera is open")
            val geometry = assertNotNull(harness.geometry())
            assertEquals(PreviewGeometry(open.format.resolution, 90, false), geometry)
        } finally {
            ShadowCamera.clearCameraInfo()
        }
    }

    /**
     * On the old camera API, a preview size already in the viewfinder's shape shows whole, and
     * pictures and recordings take the viewfinder's shape as where it crops (#762), rather than
     * the camera's own.
     */
    @Test
    fun theOldCameraApisFramesInTheViewfindersShapeTakeCapturesInIt() =
        runAndroidComposeUiTest<ComponentActivity> {
            CameraView.setDefaultBackend(CameraView.Backend.LEGACY)
            ShadowCamera.addCameraInfo(0, Camera.CameraInfo().apply {
                facing = Camera.CameraInfo.CAMERA_FACING_BACK
                orientation = 90
            })
            try {
                listPreviewSizes(0, 640 to 480)
                val harness = compose(size = IntSize(480, 640))

                harness.openAndWait("BACK")

                val view = assertNotNull(cameraView())
                val geometry = assertNotNull(harness.geometry())
                assertEquals(Resolution(640, 480), geometry.buffer)
                assertEquals(90, geometry.rotationDegrees)
                await("captures take the viewfinder's shape") {
                    view.aspectRatio == CameraView.AspectRatio.VIEW
                }
            } finally {
                ShadowCamera.clearCameraInfo()
            }
        }

    /**
     * Captures take the view's shape wherever what the viewfinder shows fills it, and the
     * camera's own where frames of another shape fit whole between bars.
     */
    @Test
    fun capturesTakeTheShapeOfWhatTheViewfinderShows() {
        // The old camera API's frames on a tall phone: the screen's shape, to a pixel or so.
        val tall = PreviewGeometry(Resolution(2336, 1080), 90, false)
        val phone = Size(1080f, 2340f)
        assertEquals(CameraView.AspectRatio.VIEW, shapeOf(tall, phone, ContentScale.Crop))
        assertEquals(CameraView.AspectRatio.VIEW, shapeOf(tall, phone, ContentScale.Fit))
        // 4:3 frames in a square viewfinder: cropped to it, or whole between bars.
        val fourThree = PreviewGeometry(Resolution(640, 480), 90, false)
        val square = Size(320f, 320f)
        assertEquals(CameraView.AspectRatio.VIEW, shapeOf(fourThree, square, ContentScale.Crop))
        assertEquals(CameraView.AspectRatio.AUTO, shapeOf(fourThree, square, ContentScale.Fit))
    }

    @Test
    fun theFrontCameraIsMirroredAndTurnedTheOtherWay() = runAndroidComposeUiTest<ComponentActivity> {
        val harness = compose()
        harness.openAndWait("BACK")

        val open = harness.openAndWait("FRONT")

        assertEquals(CameraFacing.FRONT, open.camera.facing)
        assertEquals(CameraView.LensFacing.FRONT, assertNotNull(cameraView()).lensFacing)
        val geometry = assertNotNull(harness.geometry())
        assertEquals(PreviewGeometry(geometry.buffer, 270, true), geometry)
        assertEquals(Capability.Unsupported, open.capabilities.zoomRatio)
        assertEquals(Capability.Unsupported, open.capabilities.exposureCompensation)
    }

    /**
     * camera-view's own placement, centred and cropped to fill, is the viewfinder's default and
     * shows untouched; another placement moves the frames from it by the difference.
     */
    @Test
    fun theViewfindersPlacementMovesTheFramesFromCameraViews() =
        runAndroidComposeUiTest<ComponentActivity> {
            val harness = compose()
            harness.openAndWait("BACK")
            val texture = assertNotNull(cameraView()).asTextureView()
            val cropped = texture.getTransform(null)
            assertTrue(texture.isOpaque, "cropped frames cover the view")

            harness.contentScale.value = ContentScale.Fit
            await("the frames are fitted") { texture.getTransform(null) != cropped }

            val geometry = assertNotNull(harness.geometry())
            val upright = IntSize(geometry.buffer.height, geometry.buffer.width)
            val crop = max(VIEW.width / upright.width.toFloat(), VIEW.height / upright.height.toFloat())
            val fit = min(VIEW.width / upright.width.toFloat(), VIEW.height / upright.height.toFloat())
            val fitted = texture.getTransform(null)
            // Every point camera-view put somewhere lands that much nearer the centre.
            for (point in listOf(0f to 0f, VIEW.width.toFloat() to VIEW.height.toFloat(), 37f to 211f)) {
                val before = map(cropped, point)
                val after = map(fitted, point)
                assertClose(VIEW.width / 2f + (before.first - VIEW.width / 2f) * fit / crop, after.first)
                assertClose(VIEW.height / 2f + (before.second - VIEW.height / 2f) * fit / crop, after.second)
            }
            assertFalse(texture.isOpaque, "fitted frames leave the bars to what's behind")
        }

    @Test
    fun aCameraOpensOnceAViewfinderShowsIt() = runAndroidComposeUiTest<ComponentActivity> {
        val harness = compose(shown = false)

        harness.open("BACK")
        idleFor(500)

        assertIs<CameraSessionState.Opening>(harness.session.state.value)
        assertNull(cameraView(), "nothing shows the camera")

        harness.shown.value = true
        await("open") { harness.session.state.value is CameraSessionState.Open }
        assertTrue(assertNotNull(cameraView()).isOpen)
    }

    @Test
    fun aViewfinderLeavingInterruptsTheCameraUntilOneShowsItAgain() =
        runAndroidComposeUiTest<ComponentActivity> {
            val harness = compose()
            harness.openAndWait("BACK")
            val view = assertNotNull(cameraView())

            harness.shown.value = false
            await("interrupted") { harness.session.state.value is CameraSessionState.Interrupted }

            val interrupted = harness.session.state.value as CameraSessionState.Interrupted
            assertEquals(InterruptionReason.NOT_SHOWN, interrupted.reason)
            assertEquals(
                Capability.Unavailable(UnavailableReason.Interrupted(InterruptionReason.NOT_SHOWN)),
                interrupted.capabilities.zoomRatio)
            assertFalse(view.isOpen, "camera-view let its camera go with its surface")

            harness.shown.value = true
            await("open again") { harness.session.state.value is CameraSessionState.Open }
            assertSame(view, cameraView())
            assertTrue(view.isOpen)
        }

    /**
     * A view has one place on screen: of two viewfinders showing a session, the first shows the
     * camera, and the second takes it over once the first leaves.
     */
    @Test
    fun ofTwoViewfindersTheFirstShowsTheCameraAndTheSecondTakesOver() =
        runAndroidComposeUiTest<ComponentActivity> {
            val harness = compose(second = true)
            harness.openAndWait("BACK")
            val view = assertNotNull(cameraView())
            val first = view.parent

            harness.shown.value = false
            await("shown by the second") { view.parent != null && view.parent !== first && view.isOpen }

            assertIs<CameraSessionState.Open>(harness.session.state.value)
            assertSame(view, cameraView())
        }

    @Test
    fun theBackgroundInterruptsTheCameraUntilTheAppReturns() =
        runAndroidComposeUiTest<ComponentActivity> {
            val harness = compose()
            harness.openAndWait("BACK")
            val view = assertNotNull(cameraView())

            harness.lifecycle.registry.currentState = Lifecycle.State.CREATED
            await("interrupted") { harness.session.state.value is CameraSessionState.Interrupted }

            assertEquals(
                InterruptionReason.BACKGROUND,
                (harness.session.state.value as CameraSessionState.Interrupted).reason)
            assertFalse(view.isOpen, "the camera is let go in the background")

            harness.lifecycle.registry.currentState = Lifecycle.State.RESUMED
            await("open again") { harness.session.state.value is CameraSessionState.Open }
            assertTrue(view.isOpen)
        }

    @Test
    fun anOpenInTheBackgroundWaitsForTheApp() = runAndroidComposeUiTest<ComponentActivity> {
        val harness = compose()
        harness.lifecycle.registry.currentState = Lifecycle.State.CREATED

        harness.open("BACK")
        idleFor(500)
        assertIs<CameraSessionState.Opening>(harness.session.state.value)

        harness.lifecycle.registry.currentState = Lifecycle.State.RESUMED
        await("open") { harness.session.state.value is CameraSessionState.Open }
    }

    @Test
    fun turningTheDisplayTurnsTheFramesAndKeepsTheCameraOpen() =
        runAndroidComposeUiTest<ComponentActivity> {
            val harness = compose()
            harness.openAndWait("BACK")
            val states = mutableListOf<CameraSessionState>()
            harness.scope.launch { harness.session.state.collect { states += it } }

            val display = app.getSystemService(DisplayManager::class.java)
                .getDisplay(Display.DEFAULT_DISPLAY)
            Shadows.shadowOf(display).setRotation(Surface.ROTATION_90)
            await("turned") { harness.geometry()?.rotationDegrees == 0 }

            assertTrue(states.all { it is CameraSessionState.Open }, "never interrupted: $states")
            assertTrue(assertNotNull(cameraView()).isOpen)
        }

    @Test
    fun withoutPermissionTheOpenFailsSayingWhetherAskingCanHelp() =
        runAndroidComposeUiTest<ComponentActivity> {
            Shadows.shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
            val harness = compose()

            assertEquals(
                CameraSessionState.Failed(
                    CameraId("BACK"), CameraFailure.PermissionDenied(PermissionStatus.REQUESTABLE)),
                harness.openAndSettle("BACK"))

            // Refused once, Android asks for a rationale; refused for good, it stops asking.
            Shadows.shadowOf(app.packageManager)
                .setShouldShowRequestPermissionRationale(Manifest.permission.CAMERA, true)
            assertEquals(
                CameraFailure.PermissionDenied(PermissionStatus.REQUESTABLE),
                (harness.openAndSettle("BACK") as CameraSessionState.Failed).failure)
            Shadows.shadowOf(app.packageManager)
                .setShouldShowRequestPermissionRationale(Manifest.permission.CAMERA, false)
            assertEquals(
                CameraFailure.PermissionDenied(PermissionStatus.DENIED),
                (harness.openAndSettle("BACK") as CameraSessionState.Failed).failure)
            assertNull(cameraView(), "nothing is shown for a camera that can't open")
        }

    @Test
    fun aCameraAnotherAppHoldsFailsAsInUse() = runAndroidComposeUiTest<ComponentActivity> {
        val cameraManager = Mockito.mock(CameraManager::class.java)
        Mockito.`when`(cameraManager.cameraIdList).thenReturn(arrayOf(FakeCameras.BACK_ID))
        Mockito.`when`(cameraManager.getCameraCharacteristics(FakeCameras.BACK_ID))
            .thenReturn(FakeCameras.characteristics(CameraMetadata.LENS_FACING_BACK, 90))
        Mockito.doThrow(CameraAccessException(CameraAccessException.CAMERA_IN_USE))
            .`when`(cameraManager).openCamera(
                eq(FakeCameras.BACK_ID), any(CameraDevice.StateCallback::class.java),
                any(Handler::class.java))
        val busy = object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.CAMERA_SERVICE) cameraManager else super.getSystemService(name)
        }
        val harness = compose(context = busy)

        harness.open("BACK")
        // camera-view tries a busy camera again for a while before it gives up on it.
        await("failed") { harness.session.state.value is CameraSessionState.Failed }

        assertEquals(
            CameraSessionState.Failed(CameraId("BACK"), CameraFailure.InUse),
            harness.session.state.value)
        assertNull(harness.session.preview.value, "nothing is shown for a camera that failed")
    }

    @Test
    fun aCameraThatThrowsAsItOpensFailsAndTheNextStillOpens() =
        runAndroidComposeUiTest<ComponentActivity> {
            // A camera plugged in whose camera service throws an error, not an exception, when
            // asked its frame rates, which only the provider asks, once the camera streams.
            // camera-view catches runtime exceptions alone, so this one reaches the provider.
            val characteristics =
                Mockito.spy(FakeCameras.characteristics(CameraMetadata.LENS_FACING_EXTERNAL, 0))
            Mockito.doThrow(AssertionError("Unsupported key type"))
                .`when`(characteristics)
                .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            FakeCameras.add(app, EXTERNAL_ID, characteristics)
            val harness = compose()

            assertEquals(
                CameraSessionState.Failed(CameraId("EXTERNAL"), CameraFailure.SystemError(0)),
                harness.openAndSettle("EXTERNAL"))
            assertNull(harness.session.preview.value, "nothing is shown for a camera that failed")
            // The provider goes on to the next open.
            harness.openAndWait("BACK")
        }

    @Test
    fun closingTheSessionClosesCameraView() = runAndroidComposeUiTest<ComponentActivity> {
        val harness = compose()
        harness.openAndWait("BACK")
        val view = assertNotNull(cameraView())

        harness.session.close()
        await("closed") { harness.session.state.value == CameraSessionState.Closed }
        idleFor(100)

        assertFalse(view.isOpen)
        assertNull(harness.session.preview.value)
        assertNull(cameraView(), "the viewfinder shows nothing once the camera is closed")
    }

    /** What a test composes, and reads back from the composition. */
    private class Harness(
        /** The test composing it. */
        private val test: AndroidComposeUiTest<ComponentActivity>,
    ) {
        /** The session, once composed. */
        lateinit var session: CameraSession

        /** The composition's scope, to open the session in. */
        lateinit var scope: CoroutineScope

        /** Whether a viewfinder shows the session. */
        val shown = mutableStateOf(true)

        /** The first viewfinder's size, in pixels. */
        val size = mutableStateOf(VIEW)

        /** Whether a second viewfinder shows it too, after the first. */
        val second = mutableStateOf(false)

        /** How the viewfinder places the frames. */
        val contentScale = mutableStateOf(ContentScale.Crop)

        /** The lifecycle the session runs in. */
        val lifecycle = TestLifecycleOwner()

        /** What the last open returned, once it has. */
        var result: CameraSessionState? = null

        /** How the frames lie now. */
        fun geometry(): PreviewGeometry? = session.preview.value?.geometry?.value

        /** Asks to open the camera named [id]. */
        fun open(id: String, format: CameraFormat? = null) {
            result = null
            scope.launch { result = session.open(CameraId(id), format) }
        }

        /** Opens the camera named [id] and waits for the open's answer. */
        fun openAndSettle(id: String, format: CameraFormat? = null): CameraSessionState {
            open(id, format)
            test.await("$id answers") { result != null }
            return assertNotNull(result)
        }

        /** Opens the camera named [id] and waits until it streams. */
        fun openAndWait(id: String, format: CameraFormat? = null): CameraSessionState.Open =
            assertIs<CameraSessionState.Open>(openAndSettle(id, format))
    }

    /** Composes a session, and a viewfinder over it while [Harness.shown] says so. */
    private fun AndroidComposeUiTest<ComponentActivity>.compose(
        shown: Boolean = true,
        context: Context? = null,
        second: Boolean = false,
        size: IntSize = VIEW,
    ): Harness {
        val harness = Harness(this)
        harness.shown.value = shown
        harness.size.value = size
        harness.second.value = second
        setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides harness.lifecycle,
                LocalContext provides (context ?: LocalContext.current),
            ) {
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
        Column {
            if (harness.shown.value) {
                Viewfinder(
                    session, Modifier.pixels(harness.size.value),
                    contentScale = harness.contentScale.value)
            }
            if (harness.second.value) Viewfinder(session, Modifier.pixels(VIEW))
        }
    }

    /** A lifecycle a test moves by hand, resumed to start with. */
    private class TestLifecycleOwner : LifecycleOwner {
        /** Where the test moves it. */
        val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }

        override val lifecycle: Lifecycle
            get() = registry
    }

    private companion object {
        /** A camera plugged in, beside the back and front ones. */
        const val EXTERNAL_ID = "2"

        /**
         * The viewfinder's size, in pixels: square, a shape no camera streams, so fitting and
         * cropping the frames differ.
         */
        val VIEW = IntSize(320, 320)

        /** Within a hundredth of a pixel, or of a stop. */
        fun assertClose(expected: Float, actual: Float) {
            assertTrue(abs(expected - actual) < 0.01f, "expected $expected, was $actual")
        }

        /** The shape captures take for [geometry] placed in a viewfinder of [size] by [scale]. */
        fun shapeOf(
            geometry: PreviewGeometry,
            size: Size,
            scale: ContentScale,
        ): CameraView.AspectRatio? = captureShape(
            assertNotNull(
                previewTransform(geometry, size, scale, Alignment.Center, LayoutDirection.Ltr)))

        /**
         * Lists the old camera API's preview sizes for camera [id]. Robolectric keeps one set of
         * parameters for each camera, so camera-view's camera opens with them.
         */
        fun listPreviewSizes(id: Int, vararg sizes: Pair<Int, Int>) {
            val camera = Camera.open(id)
            val parameters = camera.parameters
            val shadow = Shadow.extract<ShadowCamera.ShadowParameters>(parameters)
            shadow.initSupportedPreviewSizes()
            for ((width, height) in sizes) shadow.addSupportedPreviewSize(width, height)
            camera.parameters = parameters
            camera.release()
        }

        /** Where [matrix] puts [point]. */
        fun map(matrix: Matrix, point: Pair<Float, Float>): Pair<Float, Float> {
            val values = floatArrayOf(point.first, point.second)
            matrix.mapPoints(values)
            return values[0] to values[1]
        }

        /** Exactly [size] pixels. */
        @Composable
        fun Modifier.pixels(size: IntSize): Modifier = with(LocalDensity.current) {
            requiredSize(size.width.toDp(), size.height.toDp())
        }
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
