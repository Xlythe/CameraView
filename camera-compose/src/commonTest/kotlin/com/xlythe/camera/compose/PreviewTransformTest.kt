package com.xlythe.camera.compose

import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.ScaleFactor
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The shared mapping between a camera's frames and a viewfinder, stated as what callers depend
 * on: a point of the frame lands on that part of the scene, the view is covered or the frame
 * fitted without distortion, and a turn goes the right way round. CameraViewParityTest holds the
 * same math to camera-view's numbers.
 */
class PreviewTransformTest {
    @Test
    fun aFrameTheViewsShapeFillsItExactly() {
        val transform = transform(640, 480, viewWidth = 1280, viewHeight = 960)

        assertMapsTo(transform, 0f, 0f, 0f, 0f)
        assertMapsTo(transform, 640f, 480f, 1280f, 960f)
        assertMapsTo(transform, 320f, 240f, 640f, 480f)
    }

    /**
     * A 640x480 frame turned a quarter clockwise is 480 wide and 640 tall, the shape of the
     * view, so nothing is cropped and the frame's top left becomes the view's top right.
     */
    @Test
    fun aQuarterTurnPutsTheFrameUpright() {
        val transform = transform(640, 480, rotation = 90, viewWidth = 480, viewHeight = 640)

        assertMapsTo(transform, 0f, 0f, 480f, 0f)
        assertMapsTo(transform, 640f, 0f, 480f, 640f)
        assertMapsTo(transform, 0f, 480f, 0f, 0f)
        assertMapsTo(transform, 320f, 240f, 240f, 320f)
    }

    /** The frame's top left lands in the corner each turn, and each mirror of it, says. */
    @Test
    fun eachTurnAndMirrorPutsTheFramesCornerWhereItSays() {
        // For each turn, the view corner the frame's top left lands on: unmirrored, mirrored.
        val corners = mapOf(
            0 to listOf(Offset(0f, 0f), Offset(1000f, 0f)),
            90 to listOf(Offset(1000f, 0f), Offset(0f, 0f)),
            180 to listOf(Offset(1000f, 2000f), Offset(0f, 2000f)),
            270 to listOf(Offset(0f, 2000f), Offset(1000f, 2000f)),
        )
        for ((rotation, expected) in corners) {
            val sideways = rotation % 180 != 0
            for (mirrored in listOf(false, true)) {
                val transform = transform(
                    if (sideways) 2000 else 1000, if (sideways) 1000 else 2000, rotation, mirrored,
                    viewWidth = 1000, viewHeight = 2000)
                val corner = expected[if (mirrored) 1 else 0]
                assertMapsTo(transform, 0f, 0f, corner.x, corner.y, "turned $rotation, $mirrored")
            }
        }
    }

    /** Covering the view costs the overflow, split evenly, and never costs the aspect ratio. */
    @Test
    fun fillingCropsTheOverflowEvenlyRatherThanSquashing() {
        val transform = transform(1600, 800, viewWidth = 400, viewHeight = 400)

        assertNear(transform.bufferToView.a, transform.bufferToView.d, "the same scale both ways")
        // Scaled to cover a 400x400 view, the frame is 800 wide, so 200 is lost from each side.
        assertMapsTo(transform, 0f, 0f, -200f, 0f)
        assertMapsTo(transform, 1600f, 800f, 600f, 400f)
        assertMapsTo(transform, 800f, 400f, 200f, 200f)
    }

    @Test
    fun fittingLetterboxesRatherThanCrops() {
        val transform = transform(
            1600, 800, viewWidth = 400, viewHeight = 400, contentScale = ContentScale.Fit)

        // Scaled to fit a 400x400 view, the frame is 400 by 200, with 100 bare above and below.
        assertMapsTo(transform, 0f, 0f, 0f, 100f)
        assertMapsTo(transform, 1600f, 800f, 400f, 300f)
        assertNear(Rect(0f, 100f, 400f, 300f), transform.shown)
    }

    /** A turned frame is fitted by its upright shape. */
    @Test
    fun fittingTurnsTheFrameFirst() {
        val transform = transform(
            640, 480, rotation = 90, viewWidth = 960, viewHeight = 640,
            contentScale = ContentScale.Fit)

        // Upright, the frame is 480 by 640, so it fills the height and leaves 240 at each side.
        assertMapsTo(transform, 0f, 480f, 240f, 0f)
        assertMapsTo(transform, 640f, 0f, 720f, 640f)
    }

    @Test
    fun mirroringReflectsAcrossTheViewRatherThanMovingTheFrame() {
        val plain = transform(640, 480, viewWidth = 640, viewHeight = 480)
        val mirrored = transform(640, 480, mirrored = true, viewWidth = 640, viewHeight = 480)

        assertMapsTo(plain, 0f, 100f, 0f, 100f)
        assertMapsTo(mirrored, 0f, 100f, 640f, 100f)
        assertMapsTo(mirrored, 640f, 100f, 0f, 100f)
        assertEquals(plain.shown, mirrored.shown)
    }

    /** A crop that's a region of the frame, as a view port makes, maps that region onto the view. */
    @Test
    fun onlyTheCropIsShown() {
        val transform = transform(
            640, 480, viewWidth = 320, viewHeight = 240, crop = Rect(160f, 120f, 480f, 360f))

        assertMapsTo(transform, 160f, 120f, 0f, 0f)
        assertMapsTo(transform, 480f, 360f, 320f, 240f)
        assertNear(Rect(0f, 0f, 320f, 240f), transform.shown)
        assertNull(transform.viewToFrame(Offset(-1f, 120f)), "beside the crop")
    }

    /** A fitted frame is placed where the alignment says, mirrored in a right-to-left layout. */
    @Test
    fun theAlignmentPlacesAFittedFrame() {
        // A 480x640 frame fitted to a 960x640 view is 480 wide, with 480 to spare across.
        fun left(alignment: Alignment, direction: LayoutDirection = LayoutDirection.Ltr) =
            transform(
                480, 640, viewWidth = 960, viewHeight = 640, contentScale = ContentScale.Fit,
                alignment = alignment, layoutDirection = direction).shown.left

        assertNear(0f, left(Alignment.TopStart))
        assertNear(240f, left(Alignment.Center))
        assertNear(480f, left(Alignment.TopEnd))
        assertNear(480f, left(Alignment.TopStart, LayoutDirection.Rtl), "start is right in RTL")
        assertNear(0f, left(AbsoluteAlignment.TopLeft, LayoutDirection.Rtl), "left is left")
        assertNear(480f, left(AbsoluteAlignment.TopRight))

        // And down: a 640x480 frame fitted to a 480x960 view is 360 tall, with 600 to spare.
        val top = transform(
            640, 480, viewWidth = 480, viewHeight = 960, contentScale = ContentScale.Fit,
            alignment = Alignment.BottomCenter).shown
        assertNear(600f, top.top)
        assertNear(960f, top.bottom)
    }

    /** An alignment of an app's own places the frame in whole pixels through its own align. */
    @Test
    fun anAlignmentOfAnAppsOwnPlacesInWholePixels() {
        val atTheEnd = object : Alignment {
            override fun align(
                size: IntSize,
                space: IntSize,
                layoutDirection: LayoutDirection,
            ): IntOffset = IntOffset(space.width - size.width, space.height - size.height)
        }

        // A 641x479 frame fitted to 1000x1000 is 1000 by 747.27, which rounds to 747.
        val transform = transform(
            641, 479, viewWidth = 1000, viewHeight = 1000, contentScale = ContentScale.Fit,
            alignment = atTheEnd)

        assertNear(0f, transform.shown.left)
        assertNear(253f, transform.shown.top)
    }

    @Test
    fun fillBoundsStretchesTheFrameOverTheView() {
        val transform = transform(
            640, 480, viewWidth = 300, viewHeight = 400, contentScale = ContentScale.FillBounds)

        assertMapsTo(transform, 0f, 0f, 0f, 0f)
        assertMapsTo(transform, 640f, 480f, 300f, 400f)
        assertNear(300.0 / 640, transform.bufferToView.a)
        assertNear(400.0 / 480, transform.bufferToView.d)
    }

    @Test
    fun aViewWithNoSizeHasNoTransform() {
        val geometry = PreviewGeometry(Resolution(640, 480), 0, false)
        for (size in listOf(Size(0f, 100f), Size(100f, 0f), Size.Zero)) {
            assertNull(previewTransform(
                geometry, size, ContentScale.Crop, Alignment.Center, LayoutDirection.Ltr))
        }
    }

    /** A frame scaled to nothing shows nowhere, so no tap lands on it. */
    @Test
    fun aFrameScaledToNothingShowsNowhere() {
        val nothing = object : ContentScale {
            override fun computeScaleFactor(srcSize: Size, dstSize: Size) = ScaleFactor(0f, 0f)
        }
        val transform = transform(
            640, 480, viewWidth = 100, viewHeight = 100, contentScale = nothing)

        assertNull(transform.viewToBuffer)
        assertNull(transform.viewToFrame(Offset(50f, 50f)))
    }

    /** The middle of the view is the middle of the frame, whichever way round the camera is. */
    @Test
    fun theMiddleOfTheViewIsTheMiddleOfTheFrameAtEveryTurn() {
        for (rotation in listOf(0, 90, 180, 270)) {
            for (mirrored in listOf(false, true)) {
                val transform = transform(
                    4032, 3024, rotation, mirrored, viewWidth = 1080, viewHeight = 2400)

                val middle = assertNotNull(transform.viewToFrame(Offset(540f, 1200f)))

                assertNear(0.5f, middle.x, "across, turned $rotation, $mirrored")
                assertNear(0.5f, middle.y, "down, turned $rotation, $mirrored")
            }
        }
    }

    /**
     * Which corner of the frame a tap lands on depends on how the camera is turned: easy to get
     * wrong and hard to notice, since a camera focusing on the wrong corner still focuses.
     * These are camera-view's own cases, on a frame the view's shape once turned.
     */
    @Test
    fun theTurnDecidesWhichCornerOfTheFrameATapLandsOn() {
        fun tap(x: Float, y: Float, rotation: Int, mirrored: Boolean): Offset {
            val sideways = rotation % 180 != 0
            return assertNotNull(transform(
                if (sideways) 2000 else 1000, if (sideways) 1000 else 2000, rotation, mirrored,
                viewWidth = 1000, viewHeight = 2000).viewToFrame(Offset(x, y)))
        }

        assertEquals(Offset(0f, 0f), tap(0f, 0f, 0, false), "upright, the top left is the top left")
        assertEquals(Offset(1f, 1f), tap(0f, 0f, 180, false), "upside down, the far corner")
        // A quarter turn clockwise puts the frame's bottom on the view's left and its left on
        // top, so a tap at the left edge, a quarter of the way down, lands a quarter of the way
        // across the frame and at its bottom.
        assertEquals(Offset(0.25f, 1f), tap(0f, 500f, 90, false))
        // Mirrored, the view's left edge shows the frame's top instead.
        assertEquals(Offset(0.25f, 0f), tap(0f, 500f, 90, true))
        // Mirrored but not turned, the view's left edge is the frame's right.
        assertEquals(Offset(1f, 0.25f), tap(0f, 500f, 0, true))
    }

    /** Every point of the frame comes back from the view to where it was, however it's placed. */
    @Test
    fun aPointOfTheFrameComesBackFromTheView() {
        val scales = listOf(ContentScale.Crop, ContentScale.Fit, ContentScale.FillBounds)
        val alignments = listOf(Alignment.Center, Alignment.TopStart, Alignment.BottomEnd)
        for (rotation in listOf(0, 90, 180, 270, -90, 450)) {
            for (mirrored in listOf(false, true)) {
                for (scale in scales) {
                    for (alignment in alignments) {
                        val transform = transform(
                            1920, 1440, rotation, mirrored, viewWidth = 1080, viewHeight = 2400,
                            crop = Rect(100f, 50f, 1700f, 1250f), contentScale = scale,
                            alignment = alignment)
                        for (point in listOf(Offset(0.2f, 0.3f), Offset(0.5f, 0.5f),
                                Offset(0.8f, 0.6f))) {
                            val back = assertNotNull(
                                transform.viewToFrame(transform.frameToView(point)))
                            val where = "$point turned $rotation, $mirrored, $scale, $alignment"
                            assertNear(point.x, back.x, "across, $where", 1e-4f)
                            assertNear(point.y, back.y, "down, $where", 1e-4f)
                        }
                    }
                }
            }
        }
    }

    /** A tap beside a fitted frame lands on nothing; one on its edge lands on its edge. */
    @Test
    fun aTapBesideAFittedFrameLandsOnNothing() {
        // A 640x480 frame fitted to a 480x960 view shows from 300 to 660 down.
        val transform = transform(
            640, 480, viewWidth = 480, viewHeight = 960, contentScale = ContentScale.Fit)

        assertNull(transform.viewToFrame(Offset(240f, 10f)))
        assertNull(transform.viewToFrame(Offset(240f, 299f)))
        assertEquals(Offset(0.5f, 0f), transform.viewToFrame(Offset(240f, 300f)))
        assertEquals(Offset(0.5f, 1f), transform.viewToFrame(Offset(240f, 660f)))
        assertNull(transform.viewToFrame(Offset(240f, 661f)))
    }

    /** A region of the frame maps to the bounds of its turned corners, in order. */
    @Test
    fun aRegionOfTheFrameMapsToTheBoundsOfItsTurnedCorners() {
        val transform = transform(
            640, 480, rotation = 90, mirrored = true, viewWidth = 480, viewHeight = 640)

        assertEquals(transform.shown, transform.frameToView(Rect(0f, 0f, 1f, 1f)))
        // The frame's left half, turned a quarter and mirrored, is the view's top half.
        val half = transform.frameToView(Rect(0f, 0f, 0.5f, 1f))
        assertNear(0f, half.left)
        assertNear(0f, half.top)
        assertNear(480f, half.right)
        assertNear(320f, half.bottom)
    }

    /** A renderer drawing through Compose's Matrix draws each pixel where the transform says. */
    @Test
    fun theComposeMatrixMapsAsTheTransformDoes() {
        for (rotation in listOf(0, 90, 180, 270)) {
            for (mirrored in listOf(false, true)) {
                val transform = transform(
                    1920, 1080, rotation, mirrored, viewWidth = 1080, viewHeight = 2400)
                val matrix = transform.bufferToView.toMatrix()
                for (point in listOf(Offset(0f, 0f), Offset(1920f, 0f), Offset(333f, 777f))) {
                    val expected = transform.bufferToView.map(point)
                    val actual = matrix.map(point)
                    assertNear(expected.x, actual.x, "x of $point turned $rotation, $mirrored")
                    assertNear(expected.y, actual.y, "y of $point turned $rotation, $mirrored")
                }
            }
        }
    }

    @Test
    fun aQuarterTurnIsExact() {
        val turn = Affine.quarterTurns(1)
        assertEquals(Offset(-2f, 1f), turn.map(Offset(1f, 2f)))
        assertEquals(Offset(-1f, -2f), Affine.quarterTurns(2).map(Offset(1f, 2f)))
        assertEquals(Offset(2f, -1f), Affine.quarterTurns(3).map(Offset(1f, 2f)))
        assertEquals(Offset(1f, 2f), Affine.quarterTurns(4).map(Offset(1f, 2f)))
        assertEquals(Offset(2f, -1f), Affine.quarterTurns(-1).map(Offset(1f, 2f)))
    }

    @Test
    fun transformsApplyInOrderAndUndo() {
        val moveThenScale = Affine.translate(10.0, 0.0).then(Affine.scale(2.0, 3.0))
        val scaleThenMove = Affine.scale(2.0, 3.0).then(Affine.translate(10.0, 0.0))

        assertEquals(Offset(22f, 3f), moveThenScale.map(Offset(1f, 1f)))
        assertEquals(Offset(12f, 3f), scaleThenMove.map(Offset(1f, 1f)))
        val turned = moveThenScale.then(Affine.quarterTurns(1)).then(Affine.scale(-1.0, 1.0))
        val undone = turned.then(assertNotNull(turned.inverse())).map(Offset(7f, -5f))
        assertNear(7f, undone.x)
        assertNear(-5f, undone.y)
        assertNull(Affine.scale(0.0, 1.0).inverse(), "a collapse can't be undone")
    }

    @Test
    fun rotationsNormalizeIntoACircle() {
        assertEquals(0, within360(0))
        assertEquals(90, within360(90))
        assertEquals(270, within360(-90))
        assertEquals(90, within360(450))
        assertEquals(180, within360(-900))
    }

    /** As in camera-view: only a front camera's preview is mirrored, and its captures with it. */
    @Test
    fun onlyAFrontCamerasPreviewIsMirrored() {
        assertTrue(mirrorsPreview(CameraFacing.FRONT))
        assertEquals(false, mirrorsPreview(CameraFacing.BACK))
        assertEquals(false, mirrorsPreview(CameraFacing.EXTERNAL))
    }

    @Test
    fun aGeometryIsAFrameTurnedInQuarterTurns() {
        assertFailsWith<IllegalArgumentException> {
            PreviewGeometry(Resolution(0, 480), 0, false)
        }
        assertFailsWith<IllegalArgumentException> {
            PreviewGeometry(Resolution(640, 480), 45, false)
        }
        assertFailsWith<IllegalArgumentException> {
            PreviewGeometry(Resolution(640, 480), 0, false, Rect(0f, 0f, 641f, 480f))
        }
        assertFailsWith<IllegalArgumentException> {
            PreviewGeometry(Resolution(640, 480), 0, false, Rect(10f, 10f, 10f, 20f))
        }
        assertEquals(
            Rect(0f, 0f, 640f, 480f), PreviewGeometry(Resolution(640, 480), -270, true).crop)
    }

    /**
     * A 4:3 frame, turned upright on a tall view, is cropped at its long sides to the view's
     * shape: what a capture keeps to is the middle of the frame, across all of its width.
     */
    @Test
    fun aCroppedViewfinderShowsTheMiddleOfTheFrame() {
        // Upright, the 4000x3000 frame is 3000 wide and 4000 tall; a 1080x2400 view shows 1800
        // of its 3000 upright columns, which are 1800 of the sensor's 3000 rows.
        val transform = transform(4000, 3000, rotation = 90, viewWidth = 1080, viewHeight = 2400)

        assertFrame(Rect(0f, 0.2f, 1f, 0.8f), transform.visibleFrame)
    }

    @Test
    fun aFittedViewfinderShowsTheWholeFrameAndACropOnlyItsCrop() {
        val whole = transform(
            4000, 3000, rotation = 90, viewWidth = 1080, viewHeight = 2400,
            contentScale = ContentScale.Fit)
        assertFrame(Rect(0f, 0f, 1f, 1f), whole.visibleFrame)

        val cropped = transform(
            4000, 3000, viewWidth = 400, viewHeight = 300, contentScale = ContentScale.Fit,
            crop = Rect(1000f, 750f, 3000f, 2250f))
        assertFrame(Rect(0.25f, 0.25f, 0.75f, 0.75f), cropped.visibleFrame)
    }

    /** Off centre, the viewfinder shows the part of the frame its alignment puts there. */
    @Test
    fun anAlignedViewfinderShowsThePartItsAlignmentPicks() {
        val transform = transform(
            400, 300, viewWidth = 300, viewHeight = 300, alignment = Alignment.CenterStart)

        assertFrame(Rect(0f, 0f, 0.75f, 1f), transform.visibleFrame)
    }

    /** Asserts [actual] is [expected], each side to within arithmetic's error. */
    private fun assertFrame(expected: Rect, actual: Rect?) {
        assertNotNull(actual, "the viewfinder shows part of the frame")
        assertNear(expected.left.toDouble(), actual.left.toDouble(), "left", 1e-5)
        assertNear(expected.top.toDouble(), actual.top.toDouble(), "top", 1e-5)
        assertNear(expected.right.toDouble(), actual.right.toDouble(), "right", 1e-5)
        assertNear(expected.bottom.toDouble(), actual.bottom.toDouble(), "bottom", 1e-5)
    }

    private fun transform(
        bufferWidth: Int,
        bufferHeight: Int,
        rotation: Int = 0,
        mirrored: Boolean = false,
        viewWidth: Int,
        viewHeight: Int,
        crop: Rect = Rect(0f, 0f, bufferWidth.toFloat(), bufferHeight.toFloat()),
        contentScale: ContentScale = ContentScale.Crop,
        alignment: Alignment = Alignment.Center,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ): PreviewTransform = assertNotNull(previewTransform(
        PreviewGeometry(Resolution(bufferWidth, bufferHeight), rotation, mirrored, crop),
        Size(viewWidth.toFloat(), viewHeight.toFloat()), contentScale, alignment,
        layoutDirection))
}

/** Asserts [transform] puts buffer pixel ([x], [y]) at view pixel ([expectedX], [expectedY]). */
internal fun assertMapsTo(
    transform: PreviewTransform,
    x: Float,
    y: Float,
    expectedX: Float,
    expectedY: Float,
    message: String = "",
) {
    val mapped = transform.bufferToView.map(Offset(x, y))
    assertNear(expectedX, mapped.x, "x of ($x, $y) -> $mapped $message")
    assertNear(expectedY, mapped.y, "y of ($x, $y) -> $mapped $message")
}

/** Asserts [actual] is within [tolerance] of [expected]. */
internal fun assertNear(expected: Float, actual: Float, message: String = "", tolerance: Float = 0.01f) {
    assertTrue(abs(expected - actual) <= tolerance, "expected $expected, was $actual: $message")
}

/** Asserts each edge of [actual] is within [tolerance] of [expected]'s. */
internal fun assertNear(expected: Rect, actual: Rect, message: String = "", tolerance: Float = 0.01f) {
    assertTrue(
        abs(expected.left - actual.left) <= tolerance && abs(expected.top - actual.top) <= tolerance &&
            abs(expected.right - actual.right) <= tolerance &&
            abs(expected.bottom - actual.bottom) <= tolerance,
        "expected $expected, was $actual: $message")
}

/** Asserts [actual] is within [tolerance] of [expected]. */
internal fun assertNear(expected: Double, actual: Double, message: String = "", tolerance: Double = 1e-6) {
    assertTrue(abs(expected - actual) <= tolerance, "expected $expected, was $actual: $message")
}
