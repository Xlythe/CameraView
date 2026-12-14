package com.xlythe.camera.compose

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import com.xlythe.camera.compose.FakeCameraProvider.Companion.FRONT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The viewfinder and the session it shows, composed as an app composes them over a fake
 * platform: one session however the composition changes, each camera released once, and the
 * preview and the overlay mapping through the same transform.
 */
@OptIn(ExperimentalTestApi::class)
class ViewfinderTest : PlatformTest() {
    /** The back camera's frames, 4:3 on a sensor mounted a quarter turn from a portrait display. */
    private val backGeometry = PreviewGeometry(
        Resolution(4032, 3024), relativeRotation(90, 0, CameraFacing.BACK), mirrorsPreview(BACK.facing))

    /** The front camera's frames, 16:9 on a sensor mounted three quarters round. */
    private val frontGeometry = PreviewGeometry(
        Resolution(1920, 1080), relativeRotation(270, 0, CameraFacing.FRONT),
        mirrorsPreview(FRONT.facing))

    /**
     * Recomposing, resizing and switching cameras keep one session; each camera opens once and
     * is released once, and its preview leaves the composition before it's released.
     */
    @Test
    fun oneSessionThroughRecompositionResizingAndSwitchingCameras() = runComposeUiTest {
        val provider = FakeCameraProvider()
        val sessions = mutableListOf<CameraSession>()
        var size by mutableStateOf(IntSize(1080, 2400))
        var camera by mutableStateOf(BACK.id)
        var recompositions by mutableStateOf(0)
        setContent {
            CompositionLocalProvider(LocalCameraProvider provides provider) {
                val session = rememberCameraSession()
                SideEffect { sessions += session }
                LaunchedEffect(camera) { session.open(camera) }
                // Read, so changing it recomposes everything here.
                recompositions.toString()
                Viewfinder(session, Modifier.pixels(size).testTag(VIEWFINDER))
            }
        }
        waitForIdle()
        val back = FakePreview(backGeometry)
        val backCamera = provider.opens.single().succeed(preview = back)
        waitForIdle()

        assertTrue(back.attached)
        assertEquals(Size(1080f, 2400f), back.transforms.last()?.viewSize)
        onNodeWithTag(VIEWFINDER).assertWidthIsEqualTo(dp(1080)).assertHeightIsEqualTo(dp(2400))
        onNodeWithTag(FakePreview.TAG).assertWidthIsEqualTo(dp(1080))
            .assertHeightIsEqualTo(dp(2400))

        recompositions++
        waitForIdle()
        size = IntSize(2400, 1080)
        waitForIdle()

        assertEquals(Size(2400f, 1080f), back.transforms.last()?.viewSize)
        assertEquals(1, provider.opens.size, "resizing never reopens")
        assertEquals(0, backCamera.closes)
        assertEquals(1, back.attaches, "nor recreates the preview")

        camera = FRONT.id
        waitForIdle()
        assertEquals(1, backCamera.closes)
        assertEquals(1, back.detaches)
        val front = FakePreview(frontGeometry)
        val frontCamera = provider.opens.last().succeed(preview = front)
        waitForIdle()

        assertEquals(2, provider.opens.size)
        assertTrue(front.attached)
        assertTrue(assertNotNull(front.transforms.last()).geometry.mirrored)
        assertEquals(1, backCamera.closes, "released once")
        assertEquals(0, frontCamera.closes)
        assertEquals(1, sessions.distinct().size, "one session throughout")
    }

    /** The session's owner leaving releases its camera once, and a later owner gets its own. */
    @Test
    fun leavingTheCompositionReleasesTheCameraOnce() = runComposeUiTest {
        val provider = FakeCameraProvider()
        val sessions = mutableListOf<CameraSession>()
        var shown by mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalCameraProvider provides provider) {
                if (shown) {
                    val session = rememberCameraSession()
                    SideEffect { sessions += session }
                    LaunchedEffect(Unit) { session.open(BACK.id) }
                    Viewfinder(session, Modifier.pixels(IntSize(300, 400)))
                }
            }
        }
        waitForIdle()
        val first = FakePreview(backGeometry)
        val firstCamera = provider.opens.single().succeed(preview = first)
        waitForIdle()

        shown = false
        waitForIdle()

        assertEquals(1, firstCamera.closes)
        assertFalse(first.attached)
        assertEquals(CameraSessionState.Closed, sessions.single().state.value)

        shown = true
        waitForIdle()
        val secondCamera = provider.opens.last().succeed(preview = FakePreview(backGeometry))
        waitForIdle()
        assertEquals(2, sessions.distinct().size, "a new owner, a new session")

        shown = false
        waitForIdle()
        assertEquals(1, firstCamera.closes)
        assertEquals(1, secondCamera.closes)
    }

    /** A camera the platform opens after its session's owner left is released at once. */
    @Test
    fun aCameraOpenedAfterItsOwnerLeftIsReleasedAtOnce() = runComposeUiTest {
        val provider = FakeCameraProvider()
        var shown by mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalCameraProvider provides provider) {
                if (shown) {
                    val session = rememberCameraSession()
                    LaunchedEffect(Unit) { session.open(BACK.id) }
                    Viewfinder(session, Modifier.pixels(IntSize(300, 400)))
                }
            }
        }
        waitForIdle()
        val open = provider.opens.single()

        shown = false
        waitForIdle()
        assertEquals(1, open.cancels, "the open is given up")
        val late = open.succeed(preview = FakePreview(backGeometry))
        waitForIdle()

        assertEquals(1, late.closes)
    }

    /** The viewfinder only shows the camera: taking it away leaves the camera open. */
    @Test
    fun aViewfinderLeavingLeavesTheCameraOpen() = runComposeUiTest {
        val provider = FakeCameraProvider()
        var shown by mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalCameraProvider provides provider) {
                val session = rememberCameraSession()
                LaunchedEffect(Unit) { session.open(BACK.id) }
                if (shown) Viewfinder(session, Modifier.pixels(IntSize(300, 400)))
            }
        }
        waitForIdle()
        val preview = FakePreview(backGeometry)
        val camera = provider.opens.single().succeed(preview = preview)
        waitForIdle()

        shown = false
        waitForIdle()
        assertFalse(preview.attached)
        assertEquals(0, camera.closes)

        shown = true
        waitForIdle()
        assertTrue(preview.attached)
        assertEquals(2, preview.attaches)
        assertEquals(1, provider.opens.size)
        assertEquals(0, camera.closes)
    }

    /**
     * The overlay maps through the transform the preview draws with: the frame's middle is the
     * viewfinder's, a tap there is the frame's middle, and the whole frame is where it's shown.
     */
    @Test
    fun theOverlayMapsAsThePreviewDraws() = runComposeUiTest {
        val provider = FakeCameraProvider()
        var scope: ViewfinderScope? = null
        setContent {
            CompositionLocalProvider(LocalCameraProvider provides provider) {
                val session = rememberCameraSession()
                LaunchedEffect(Unit) { session.open(BACK.id) }
                Viewfinder(session, Modifier.pixels(IntSize(1080, 2400))) {
                    SideEffect { scope = this }
                }
            }
        }
        waitForIdle()
        assertNull(assertNotNull(scope).toFrame(Offset(540f, 1200f)), "nothing to map onto yet")
        assertNull(assertNotNull(scope).toView(Offset(0.5f, 0.5f)))
        val preview = FakePreview(backGeometry)
        provider.opens.single().succeed(preview = preview)
        waitForIdle()

        val overlay = assertNotNull(scope)
        val drawn = assertNotNull(preview.transforms.last())
        assertEquals(drawn.shown, overlay.toView(Rect(0f, 0f, 1f, 1f)))
        val middle = assertNotNull(overlay.toView(Offset(0.5f, 0.5f)))
        assertNear(540f, middle.x)
        assertNear(1200f, middle.y)
        val tapped = assertNotNull(overlay.toFrame(Offset(540f, 1200f)))
        assertNear(0.5f, tapped.x)
        assertNear(0.5f, tapped.y)
        // Turned a quarter clockwise, the frame's top left is at the viewfinder's top right,
        // past its edge, where the viewfinder crops the 3:4 frame to its own 9:20.
        val corner = assertNotNull(overlay.toView(Offset(0f, 0f)))
        assertNear(1440f, corner.x)
        assertNear(0f, corner.y)
    }

    /** Fitted inside the viewfinder, the frame leaves bars where a tap lands on nothing. */
    @Test
    fun aFittedFrameLeavesBarsATapLandsNothingOn() = runComposeUiTest {
        val provider = FakeCameraProvider()
        var scope: ViewfinderScope? = null
        setContent {
            CompositionLocalProvider(LocalCameraProvider provides provider) {
                val session = rememberCameraSession()
                LaunchedEffect(Unit) { session.open(BACK.id) }
                Viewfinder(
                    session, Modifier.pixels(IntSize(1080, 2400)),
                    contentScale = ContentScale.Fit, alignment = Alignment.TopCenter) {
                    SideEffect { scope = this }
                }
            }
        }
        waitForIdle()
        provider.opens.single().succeed(preview = FakePreview(backGeometry))
        waitForIdle()

        // Upright, the 4032x3024 frame is 3:4, so it's 1080 by 1440 at the top.
        val overlay = assertNotNull(scope)
        assertNear(Rect(0f, 0f, 1080f, 1440f), assertNotNull(overlay.toView(Rect(0f, 0f, 1f, 1f))))
        assertNotNull(overlay.toFrame(Offset(540f, 1400f)))
        assertNull(overlay.toFrame(Offset(540f, 1500f)))
    }

    /** The display turning moves the frames without reopening the camera. */
    @Test
    fun theDisplayTurningMovesTheFramesWithoutReopening() = runComposeUiTest {
        val provider = FakeCameraProvider()
        setContent {
            CompositionLocalProvider(LocalCameraProvider provides provider) {
                val session = rememberCameraSession()
                LaunchedEffect(Unit) { session.open(BACK.id) }
                Viewfinder(session, Modifier.pixels(IntSize(1080, 2400)))
            }
        }
        waitForIdle()
        val preview = FakePreview(backGeometry)
        val camera = provider.opens.single().succeed(preview = preview)
        waitForIdle()
        assertEquals(90, preview.transforms.last()?.geometry?.rotationDegrees)

        preview.geometryFlow.value =
            backGeometry.copy(rotationDegrees = relativeRotation(90, 90, CameraFacing.BACK))
        waitForIdle()

        assertEquals(0, preview.transforms.last()?.geometry?.rotationDegrees)
        assertEquals(1, provider.opens.size)
        assertEquals(0, camera.closes)
        assertEquals(1, preview.attaches)
    }

    /**
     * The platform's preview is composed from the start, as one may stream only once it's in
     * place, with no transform until the frames' shape is known.
     */
    @Test
    fun thePreviewIsComposedBeforeItsFramesAreKnown() = runComposeUiTest {
        val provider = FakeCameraProvider()
        setContent {
            CompositionLocalProvider(LocalCameraProvider provides provider) {
                val session = rememberCameraSession()
                LaunchedEffect(Unit) { session.open(BACK.id) }
                Viewfinder(session, Modifier.pixels(IntSize(1080, 2400)))
            }
        }
        waitForIdle()
        val preview = FakePreview(geometry = null)
        provider.opens.single().succeed(preview = preview)
        waitForIdle()

        assertTrue(preview.attached)
        assertNull(preview.transforms.last())

        preview.geometryFlow.value = backGeometry
        waitForIdle()
        assertNotNull(preview.transforms.last())
    }

    /** With no size, the viewfinder has nothing to place frames on, and shows nothing. */
    @Test
    fun aViewfinderWithNoSizeShowsNothing() = runComposeUiTest {
        val provider = FakeCameraProvider()
        setContent {
            CompositionLocalProvider(LocalCameraProvider provides provider) {
                val session = rememberCameraSession()
                LaunchedEffect(Unit) { session.open(BACK.id) }
                Viewfinder(session, Modifier.pixels(IntSize(0, 0)))
            }
        }
        waitForIdle()
        val preview = FakePreview(backGeometry)
        provider.opens.single().succeed(preview = preview)
        waitForIdle()

        assertTrue(preview.transforms.isNotEmpty())
        assertTrue(preview.transforms.all { it == null })
    }

    /** A right-to-left layout puts a frame aligned to the start at the right. */
    @Test
    fun theLayoutDirectionDecidesWhereTheStartIs() = runComposeUiTest {
        val provider = FakeCameraProvider()
        setContent {
            CompositionLocalProvider(
                LocalCameraProvider provides provider,
                LocalLayoutDirection provides LayoutDirection.Rtl,
            ) {
                val session = rememberCameraSession()
                LaunchedEffect(Unit) { session.open(BACK.id) }
                Viewfinder(
                    session, Modifier.pixels(IntSize(2400, 1080)),
                    contentScale = ContentScale.Fit, alignment = Alignment.CenterStart)
            }
        }
        waitForIdle()
        val preview = FakePreview(backGeometry)
        provider.opens.single().succeed(preview = preview)
        waitForIdle()

        // Upright, the 3:4 frame fitted to 1080 tall is 810 wide, at the right.
        val shown = assertNotNull(preview.transforms.last()).shown
        assertNear(1590f, shown.left)
        assertNear(2400f, shown.right)
    }

    /**
     * On a platform whose cameras this library doesn't reach yet, a session lists none and finds
     * none. Provided here, since Android's own are camera-view's.
     */
    @Test
    fun aPlatformThisLibraryDoesNotReachYetHasNoCameras() = runComposeUiTest {
        var session: CameraSession? = null
        var opened: CameraSessionState? = null
        setContent {
            CompositionLocalProvider(LocalCameraProvider provides NoCameras) {
                val remembered = rememberCameraSession()
                SideEffect { session = remembered }
                LaunchedEffect(Unit) { opened = remembered.open(CameraId("0")) }
                Viewfinder(remembered, Modifier.pixels(IntSize(300, 400)))
            }
        }
        waitForIdle()

        assertEquals(emptyList<CameraInfo>(), assertNotNull(session).cameras.value)
        val failed = assertIs<CameraSessionState.Failed>(opened)
        assertSame(CameraFailure.NotFound, failed.failure)
    }

    private fun ComposeUiTest.dp(pixels: Int) = with(density) { pixels.toDp() }

    private companion object {
        /** The viewfinder's test tag. */
        const val VIEWFINDER = "viewfinder"
    }
}

/**
 * Sizes a composable to exactly [size] pixels, whatever the test's density and however small its
 * window: a desktop test's is 1024x768.
 */
@Composable
private fun Modifier.pixels(size: IntSize): Modifier = with(LocalDensity.current) {
    requiredSize(size.width.toDp(), size.height.toDp())
}
