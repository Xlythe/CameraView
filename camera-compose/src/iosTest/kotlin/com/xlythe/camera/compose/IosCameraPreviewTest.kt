@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRectMake
import platform.QuartzCore.CALayer
import platform.QuartzCore.CATransaction
import platform.UIKit.UIView
import platform.UIKit.UIWindow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The iOS preview hosts AVFoundation's layer, as [FakePreviewLayer] stands in for it, in real
 * views and layers: the first viewfinder takes it, it lands where camera-view puts the frames,
 * and it follows the display.
 */
class IosCameraPreviewTest {
    /** The frames of a 16:9 format, as AVFoundation's preset gives a phone's back camera. */
    private val buffer = Resolution(1920, 1080)

    /** Every layer made, in order. */
    private val made = mutableListOf<FakePreviewLayer>()

    /** The main thread, run by hand. */
    private val main = ManualQueue()

    /** A preview of a camera facing [facing], whose layers start at AVFoundation's [angle]. */
    private fun preview(facing: CameraFacing, angle: Int = 90, frames: Resolution = buffer) =
        IosCameraPreview(frames, facing, { mirrored, _ ->
            FakePreviewLayer(facing, mirrored).also {
                it.turnTo(angle)
                made += it
            }
        }, main)

    /**
     * The first viewfinder makes the layer, mirrored for a front camera alone, and hosts it, and
     * the frames' lie is read from it then: nothing is made before, and nothing shows until the
     * viewfinder places it.
     */
    @Test
    fun theFirstViewfinderMakesAndHostsTheLayer() {
        val back = preview(CameraFacing.BACK)
        assertNull(back.geometry.value)
        assertTrue(made.isEmpty())

        val view = back.host()
        val layer = made.single()
        assertFalse(layer.mirrored)
        assertEquals(view.layer, layer.layer.superlayer)
        assertEquals(view, layer.followed)
        assertFalse(view.userInteractionEnabled, "touches go to the overlay")
        assertTrue(view.clipsToBounds, "nothing shows past the viewfinder")
        assertTrue(layer.layer.hidden)
        assertEquals(PreviewGeometry(buffer, 90, false), back.geometry.value)

        val front = preview(CameraFacing.FRONT)
        front.host()
        assertTrue(made.last().mirrored)
        assertEquals(PreviewGeometry(buffer, 90, true), front.geometry.value)
    }

    /**
     * Every placement in camera-view's numbers that has the whole frame, as AVFoundation's layer
     * always does, lands where camera-view put it: the frame's corners and middle, as AVFoundation
     * maps them on its layer, are where camera-view's matrix takes them on the viewfinder.
     */
    @Test
    fun framesLandWhereCameraViewPutsThem() {
        val whole = CameraViewNumbers.placements.filter {
            it.crop == Rect(0f, 0f, it.bufferWidth.toFloat(), it.bufferHeight.toFloat())
        }
        assertEquals(192, whole.size)
        // Three pixels a point, as on most iPhones, so points and pixels can't be confused.
        val density = 3f
        for (case in whole) {
            made.clear()
            val facing = if (case.mirrored) CameraFacing.FRONT else CameraFacing.BACK
            val angle = within360(if (case.mirrored) 180 - case.rotation else case.rotation)
            val frames = Resolution(case.bufferWidth, case.bufferHeight)
            val preview = preview(facing, angle, frames)
            val view = preview.host()
            val geometry = assertNotNull(preview.geometry.value, "$case")
            assertEquals(PreviewGeometry(frames, case.rotation, case.mirrored), geometry, "$case")
            val transform = assertNotNull(previewTransform(
                geometry, Size(case.viewWidth.toFloat(), case.viewHeight.toFloat()),
                case.placement.contentScale, case.placement.alignment, LayoutDirection.Ltr))
            preview.place(view, transform, density)

            val layer = made.single()
            assertFalse(layer.layer.hidden, "$case")
            // Camera-view rounds these placements to whole pixels; within that, and float error.
            val slack = if (case.placement.rounded) 0.51f else 0.05f
            for ((x, y) in listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f, 0.5f to 0.5f, 0.25f to 0.75f)) {
                val onLayer = assertNotNull(layer.layerPoint(x.toDouble(), y.toDouble()))
                val onView = view.layer.convertPoint(
                    CGPointMake(onLayer.x.toDouble(), onLayer.y.toDouble()), fromLayer = layer.layer)
                    .useContents { Offset(this.x.toFloat() * density, this.y.toFloat() * density) }
                val px = x * case.bufferWidth
                val py = y * case.bufferHeight
                val m = case.expected
                assertNear(m[0] * px + m[1] * py + m[2], onView.x, "x of ($x, $y) in $case", slack)
                assertNear(m[3] * px + m[4] * py + m[5], onView.y, "y of ($x, $y) in $case", slack)
            }
        }
    }

    /**
     * Placing it moves it at once, with none of Core Animation's implicit animations, in a
     * window where a plain layer moved the same way animates.
     */
    @Test
    fun placingDoesNotAnimate() {
        val preview = preview(CameraFacing.BACK)
        val view = preview.host()
        val window = UIWindow(CGRectMake(0.0, 0.0, 390.0, 844.0))
        window.addSubview(view)
        window.hidden = false
        val plain = CALayer()
        view.layer.addSublayer(plain)
        CATransaction.flush()
        try {
            val layer = made.single().layer
            val transform = assertNotNull(previewTransform(
                assertNotNull(preview.geometry.value), Size(1170f, 2532f), ContentScale.Crop,
                Alignment.Center, LayoutDirection.Ltr))
            preview.place(view, transform, 3f)
            plain.frame = layer.frame
            assertNotNull(plain.animationKeys(), "Core Animation animates a plain move here")
            assertNull(layer.animationKeys())
            assertNear(844f, layer.bounds.useContents { size.height }.toFloat(), "fills the height")
        } finally {
            window.hidden = true
        }
    }

    /** It hides when its viewfinder can't place it, and shows again when it can. */
    @Test
    fun withoutATransformNothingShows() {
        val preview = preview(CameraFacing.BACK)
        val view = preview.host()
        val transform = previewTransform(
            assertNotNull(preview.geometry.value), Size(1080f, 2400f), ContentScale.Crop,
            Alignment.Center, LayoutDirection.Ltr)
        preview.place(view, transform, 2f)
        assertFalse(made.single().layer.hidden)
        preview.place(view, null, 2f)
        assertTrue(made.single().layer.hidden)
    }

    /**
     * Only the first viewfinder hosts the layer; a second one's placements leave it alone, and
     * it takes the layer over, placed where it last put the frames, as the first leaves.
     */
    @Test
    fun theNextViewfinderTakesOverWhenTheFirstLeaves() {
        val preview = preview(CameraFacing.BACK)
        val first = preview.host()
        val second = preview.host()
        val layer = made.single()
        val geometry = assertNotNull(preview.geometry.value)
        val big = previewTransform(
            geometry, Size(1080f, 2400f), ContentScale.Crop, Alignment.Center, LayoutDirection.Ltr)
        val small = previewTransform(
            geometry, Size(300f, 300f), ContentScale.Fit, Alignment.Center, LayoutDirection.Ltr)
        preview.place(first, big, 1f)
        preview.place(second, small, 1f)
        assertEquals(first.layer, layer.layer.superlayer)
        assertNear(1350f, layer.layer.bounds.useContents { size.width }.toFloat(), "still the first's")

        preview.unhost(first)
        assertEquals(second.layer, layer.layer.superlayer)
        assertEquals(second, layer.followed)
        assertNear(300f, layer.layer.bounds.useContents { size.height }.toFloat(), "the second's")
        assertEquals(1, made.size, "the same layer")

        preview.unhost(second)
        assertNull(layer.layer.superlayer)
        assertNull(layer.followed)
        assertFalse(layer.released, "the camera's still open")
        preview.unhost(second)
    }

    /**
     * Turning the display turns the frames: the lie is read again, with the same layer, and a
     * layout looks at the display again.
     */
    @Test
    fun turningTheDisplayTurnsTheFrames() {
        val preview = preview(CameraFacing.FRONT)
        val view = preview.host()
        assertEquals(90, preview.geometry.value?.rotationDegrees)
        made.single().turnTo(0)
        assertEquals(PreviewGeometry(buffer, 180, true), preview.geometry.value)
        made.single().turnTo(180)
        assertEquals(PreviewGeometry(buffer, 0, true), preview.geometry.value)

        val refreshes = made.single().refreshes
        preview.place(view, null, 3f)
        assertEquals(refreshes + 1, made.single().refreshes)
        assertEquals(1, made.size)
    }

    /** Where AVFoundation can't map the frame yet, the turn comes from its angle. */
    @Test
    fun withoutAMappingTheAngleSaysHowTheFramesLie() {
        val preview = IosCameraPreview(buffer, CameraFacing.FRONT, { mirrored, _ ->
            FakePreviewLayer(CameraFacing.FRONT, mirrored).also {
                it.connected = false
                it.turnTo(0)
                made += it
            }
        }, main)
        preview.host()
        assertEquals(PreviewGeometry(buffer, 180, true), preview.geometry.value)
    }

    /**
     * Releasing lets the layer go on the main thread, from wherever the camera closes; nothing is
     * made or hosted after.
     */
    @Test
    fun releasingLetsTheLayerGoOnTheMainThread() {
        val preview = preview(CameraFacing.BACK)
        val view = preview.host()
        val layer = made.single()
        preview.release()
        assertFalse(layer.released, "not until the main thread runs it")
        main.runAll()
        assertTrue(layer.released)
        assertNull(layer.layer.superlayer)

        preview.host()
        preview.place(view, null, 1f)
        assertEquals(1, made.size, "nothing made after")
        assertEquals(0, view.layer.sublayers?.size ?: 0)
    }

    /** A camera released before any viewfinder showed it never makes a layer. */
    @Test
    fun aCameraNeverShownMakesNoLayer() {
        val preview = preview(CameraFacing.BACK)
        preview.release()
        main.runAll()
        val view: UIView = preview.host()
        assertTrue(made.isEmpty())
        assertNull(preview.geometry.value)
        preview.unhost(view)
    }

    /**
     * A tap on the viewfinder becomes the point of the frame shown under it, as the overlay maps
     * it: where AVFoundation maps that point is where the tap was, for either camera, upright or
     * turned either way.
     */
    @Test
    fun aTapIsThePointAVFoundationShowsThere() {
        val density = 3f
        val portrait = Size(1170f, 2532f)
        val landscape = Size(2532f, 1170f)
        for (facing in listOf(CameraFacing.BACK, CameraFacing.FRONT)) {
            for ((angle, size) in listOf(90 to portrait, 0 to landscape, 180 to landscape)) {
                made.clear()
                val preview = preview(facing, angle)
                val view = preview.host()
                val transform = assertNotNull(previewTransform(
                    assertNotNull(preview.geometry.value), size, ContentScale.Crop,
                    Alignment.Center, LayoutDirection.Ltr))
                preview.place(view, transform, density)
                val layer = made.single()
                val taps = listOf(
                    Offset(size.width / 2, size.height / 2), Offset(100f, 200f),
                    Offset(size.width - 50f, size.height - 80f))
                for (tap in taps) {
                    val point = assertNotNull(transform.viewToFrame(tap))
                    val onLayer =
                        assertNotNull(layer.layerPoint(point.x.toDouble(), point.y.toDouble()))
                    val onView = view.layer.convertPoint(
                        CGPointMake(onLayer.x.toDouble(), onLayer.y.toDouble()),
                        fromLayer = layer.layer,
                    ).useContents { Offset(x.toFloat() * density, y.toFloat() * density) }
                    assertNear(tap.x, onView.x, "x of $tap, $facing at $angle", 0.05f)
                    assertNear(tap.y, onView.y, "y of $tap, $facing at $angle", 0.05f)
                }
            }
        }
    }
}
