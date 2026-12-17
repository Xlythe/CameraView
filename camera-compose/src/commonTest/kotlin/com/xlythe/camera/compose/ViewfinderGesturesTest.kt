package com.xlythe.camera.compose

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The viewfinder's own gestures over a fake camera whose frames fill it exactly, 400x300 on
 * 400x300 with no turn, so a viewfinder pixel is the frame point at the same fraction: taps and
 * clicks focus there, pinches, the wheel and the zoom keys zoom, and a screen reader adjusts the
 * zoom and focuses the middle. Each only where the camera can and the app leaves it on.
 */
@OptIn(ExperimentalTestApi::class)
class ViewfinderGesturesTest : PlatformTest() {
    /** The frames, the viewfinder's own shape. */
    private val geometry = PreviewGeometry(Resolution(WIDTH, HEIGHT), 0, false)

    /** Everything the gestures drive: zoom from 1 to 8, focus and metering at a point. */
    private val capable = FakeCameraProvider.PHONE_CAPABILITIES.copy(
        zoomRatio = Capability.Supported(SupportedRange(1f..8f, 0f)),
        focusPoint = Capability.Supported(Unit),
        meteringPoint = Capability.Supported(Unit),
    )

    /**
     * Shows a viewfinder over a camera with [control], able to do [capabilities], with the
     * gestures [tapToFocus] and [pinchToZoom] leave on and [overlay] over it, laid out in
     * [layoutDirection] with text at [fontScale], and returns its session once open.
     */
    private fun ComposeUiTest.showCamera(
        control: FakeCameraControl,
        capabilities: CameraCapabilities = capable,
        tapToFocus: Boolean = true,
        pinchToZoom: Boolean = true,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        fontScale: Float = 1f,
        overlay: @Composable ViewfinderScope.() -> Unit = {},
    ): CameraSession {
        val provider = FakeCameraProvider()
        var shown: CameraSession? = null
        setContent {
            CompositionLocalProvider(
                LocalCameraProvider provides provider,
                LocalLayoutDirection provides layoutDirection,
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
            ) {
                val session = rememberCameraSession()
                shown = session
                LaunchedEffect(Unit) { session.open(BACK.id) }
                Viewfinder(
                    session,
                    Modifier.pixels(IntSize(WIDTH, HEIGHT)).testTag(VIEWFINDER),
                    tapToFocus = tapToFocus,
                    pinchToZoom = pinchToZoom,
                    overlay = overlay,
                )
            }
        }
        waitForIdle()
        provider.opens.single().succeed(
            capabilities = capabilities, preview = FakePreview(geometry), control = control)
        waitForIdle()
        return shown!!
    }

    /** A camera that answers each focus at once. */
    private fun control() = FakeCameraControl().apply { focusAnswersAtOnce = true }

    @Test
    fun aTapOrAClickFocusesWhereItLands() = runComposeUiTest {
        val control = control()
        showCamera(control)

        onNodeWithTag(VIEWFINDER).performTouchInput { click(Offset(100f, 150f)) }
        waitForIdle()
        onNodeWithTag(VIEWFINDER).performMouseInput { click(Offset(300f, 75f)) }
        waitForIdle()

        assertEquals(listOf("focus 0.25,0.5", "focus 0.75,0.25"), control.calls)
    }

    /**
     * Right to left, with text at twice its size, a tap still focuses the spot it lands on: the
     * frames aren't flipped with the layout, and the gestures don't scale with text.
     */
    @Test
    fun rightToLeftAndLargeTextFocusWhereATapLands() = runComposeUiTest {
        val control = control()
        val session = showCamera(control, layoutDirection = LayoutDirection.Rtl, fontScale = 2f)

        onNodeWithTag(VIEWFINDER).performTouchInput { click(Offset(100f, 150f)) }
        waitForIdle()
        // From 50 pixels apart to 150: three times as far.
        onNodeWithTag(VIEWFINDER).performTouchInput {
            pinch(Offset(175f, 150f), Offset(125f, 150f), Offset(225f, 150f), Offset(275f, 150f))
        }
        waitForIdle()

        assertEquals("focus 0.25,0.5", control.calls.first())
        val zoom = session.controls.value.zoomRatio
        assertTrue(abs(zoom - 3f) < 0.2f, "zoomed to $zoom")
    }

    @Test
    fun aPinchZoomsByHowFarItSpreads() = runComposeUiTest {
        val control = control()
        val session = showCamera(control)

        // From 100 pixels apart to 300: three times as far.
        onNodeWithTag(VIEWFINDER).performTouchInput {
            pinch(Offset(150f, 150f), Offset(50f, 150f), Offset(250f, 150f), Offset(350f, 150f))
        }
        waitForIdle()

        val zoom = session.controls.value.zoomRatio
        assertTrue(abs(zoom - 3f) < 0.2f, "zoomed to $zoom")
        assertTrue(control.calls.all { it.startsWith("zoom ") }, "a pinch never focuses: ${control.calls}")

        // Back to where it started: as far in as it went out.
        onNodeWithTag(VIEWFINDER).performTouchInput {
            pinch(Offset(50f, 150f), Offset(150f, 150f), Offset(350f, 150f), Offset(250f, 150f))
        }
        waitForIdle()
        assertTrue(abs(session.controls.value.zoomRatio - 1f) < 0.1f)
    }

    @Test
    fun theWheelAndTheKeysZoomAndEnterFocusesTheMiddle() = runComposeUiTest {
        val control = control()
        val session = showCamera(control)

        // A notch away zooms in a step.
        onNodeWithTag(VIEWFINDER).performMouseInput { scroll(-1f) }
        waitForIdle()
        assertEquals(1.1f, session.controls.value.zoomRatio, 0.001f)

        onNodeWithTag(VIEWFINDER).requestFocus()
        onNodeWithTag(VIEWFINDER).performKeyInput { pressKey(Key.Equals) }
        waitForIdle()
        assertEquals(1.375f, session.controls.value.zoomRatio, 0.001f)
        onNodeWithTag(VIEWFINDER).performKeyInput { pressKey(Key.Minus) }
        onNodeWithTag(VIEWFINDER).performKeyInput { pressKey(Key.Minus) }
        waitForIdle()
        assertEquals(1f, session.controls.value.zoomRatio, 0.001f, "held to the camera's range")

        onNodeWithTag(VIEWFINDER).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals("focus 0.5,0.5", control.calls.last())
    }

    @Test
    fun aScreenReaderAdjustsTheZoomAndFocusesTheMiddle() = runComposeUiTest {
        val control = control()
        val session = showCamera(control)
        val viewfinder = onNodeWithTag(VIEWFINDER)

        viewfinder.assert(hasProgressBarRangeInfo(ProgressBarRangeInfo(1f, 1f..8f)))
        viewfinder.performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }
        waitForIdle()
        assertEquals(4f, session.controls.value.zoomRatio)
        viewfinder.assert(hasProgressBarRangeInfo(ProgressBarRangeInfo(4f, 1f..8f)))

        viewfinder.performSemanticsAction(SemanticsActions.OnClick)
        waitForIdle()
        assertEquals("focus 0.5,0.5", control.calls.last())
    }

    @Test
    fun aCameraThatCanDoNeitherTakesNoGestureAndOffersNoAction() = runComposeUiTest {
        val control = control()
        showCamera(control, capabilities = FakeCameraProvider.WEBCAM_CAPABILITIES)
        val viewfinder = onNodeWithTag(VIEWFINDER)

        viewfinder.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ProgressBarRangeInfo))
        viewfinder.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.SetProgress))
        viewfinder.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        viewfinder.performTouchInput { click(Offset(100f, 150f)) }
        viewfinder.performMouseInput { scroll(-1f) }
        waitForIdle()

        assertEquals(emptyList(), control.calls)
    }

    @Test
    fun gesturesTheAppTurnsOffDoNothing() = runComposeUiTest {
        val control = control()
        showCamera(control, tapToFocus = false, pinchToZoom = false)
        val viewfinder = onNodeWithTag(VIEWFINDER)

        viewfinder.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.SetProgress))
        viewfinder.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        viewfinder.performTouchInput { click(Offset(100f, 150f)) }
        viewfinder.performTouchInput {
            pinch(Offset(150f, 150f), Offset(50f, 150f), Offset(250f, 150f), Offset(350f, 150f))
        }
        viewfinder.performMouseInput { scroll(-1f) }
        waitForIdle()

        assertEquals(emptyList(), control.calls)
    }

    @Test
    fun aTapTheOverlayTakesNeverFocuses() = runComposeUiTest {
        val control = control()
        var clicks = 0
        showCamera(control) {
            Box(Modifier.pixels(IntSize(100, 100)).testTag(BUTTON).clickable { clicks++ })
        }

        onNodeWithTag(VIEWFINDER).performTouchInput { click(Offset(50f, 50f)) }
        waitForIdle()

        assertEquals(1, clicks)
        assertEquals(emptyList(), control.calls)
    }

    private companion object {
        /** The viewfinder's test tag. */
        const val VIEWFINDER = "viewfinder"

        /** The overlay's button's test tag. */
        const val BUTTON = "button"

        /** The viewfinder's and the frames' width. */
        const val WIDTH = 400

        /** Their height. */
        const val HEIGHT = 300
    }
}

/** Sizes a composable to exactly [size] pixels, whatever the test's density. */
@Composable
private fun Modifier.pixels(size: IntSize): Modifier = with(LocalDensity.current) {
    requiredSize(size.width.toDp(), size.height.toDp())
}
