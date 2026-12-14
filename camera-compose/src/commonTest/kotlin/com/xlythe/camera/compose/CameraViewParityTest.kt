package com.xlythe.camera.compose

import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.LayoutDirection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The shared math gives camera-view's numbers, on every target: where a frame lands on a view,
 * where a tap meters and where the metered area shows, and how far a frame turns. The numbers
 * are camera-view's own (see [CameraViewNumbers]), which CameraViewNumbersTest holds camera-view
 * to on Android.
 */
class CameraViewParityTest {
    /** Portrait and landscape views, each turn, mirrored and not, cropped, filled and fitted. */
    @Test
    fun framesLandWhereCameraViewPutsThem() {
        assertEquals(256, CameraViewNumbers.placements.size)
        for (case in CameraViewNumbers.placements) {
            val transform = assertNotNull(previewTransform(
                PreviewGeometry(
                    Resolution(case.bufferWidth, case.bufferHeight), case.rotation, case.mirrored,
                    case.crop),
                Size(case.viewWidth.toFloat(), case.viewHeight.toFloat()),
                case.placement.contentScale, case.placement.alignment, LayoutDirection.Ltr))
            val actual = transform.bufferToView
            val expected = case.expected
            // Android's order: scale x, skew x, translate x, skew y, scale y, translate y.
            assertNear(expected[0].toDouble(), actual.a, "scale x of $case")
            assertNear(expected[1].toDouble(), actual.c, "skew x of $case")
            assertNear(expected[3].toDouble(), actual.b, "skew y of $case")
            assertNear(expected[4].toDouble(), actual.d, "scale y of $case")
            // ImageView rounds where these scale types put the frame; the preview doesn't.
            val slack = if (case.placement.rounded) 0.5 else 0.01
            assertNear(expected[2].toDouble(), actual.tx, "translate x of $case", slack)
            assertNear(expected[5].toDouble(), actual.ty, "translate y of $case", slack)
        }
    }

    /**
     * A tap meters the middle of the area camera-view meters, to within the whole unit it
     * truncates to, and inside the area wherever camera-view pulled the area in from the frame's edge. The
     * area shows again where camera-view shows it.
     */
    @Test
    fun aTapMetersWhereCameraViewMeters() {
        assertEquals(96, CameraViewNumbers.metering.size)
        var centred = 0
        for (case in CameraViewNumbers.metering) {
            val transform = assertNotNull(previewTransform(
                PreviewGeometry(
                    Resolution(case.frameWidth, case.frameHeight), case.rotation, case.mirrored),
                Size(case.viewWidth.toFloat(), case.viewHeight.toFloat()),
                ContentScale.Crop, Alignment.Center, LayoutDirection.Ltr))
            val (left, top, right, bottom) = case.area.toList()

            val point = assertNotNull(transform.viewToFrame(Offset(case.x, case.y)), "$case")
            // Camera-view's areas run from -1000 to 1000 across the frame.
            val x = -1000 + 2000.0 * point.x
            val y = -1000 + 2000.0 * point.y
            assertTrue(x in left - 1.0..right + 1.0 && y in top - 1.0..bottom + 1.0,
                "($x, $y) inside ${case.area.toList()} for $case")
            if (right - left == 300 && bottom - top == 300) {
                // Not pulled in from an edge: the area is centred on the tap, rounded toward 0
                // from camera-view's float arithmetic, which can leave 240 as 239.9999.
                assertNear((left + right) / 2.0, x, "across, for $case", 1.01)
                assertNear((top + bottom) / 2.0, y, "down, for $case", 1.01)
                centred++
            }

            val shown = transform.frameToView(Rect(
                (left + 1000) / 2000f, (top + 1000) / 2000f,
                (right + 1000) / 2000f, (bottom + 1000) / 2000f))
            assertNear(case.viewArea[0], shown.left, "left of $case")
            assertNear(case.viewArea[1], shown.top, "top of $case")
            assertNear(case.viewArea[2], shown.right, "right of $case")
            assertNear(case.viewArea[3], shown.bottom, "bottom of $case")
        }
        assertTrue(centred > CameraViewNumbers.metering.size / 2, "most areas are centred")
    }

    @Test
    fun framesTurnAsCameraViewTurnsThem() {
        var case = 0
        for (facing in listOf(CameraFacing.BACK, CameraFacing.FRONT, CameraFacing.EXTERNAL)) {
            for (sensor in listOf(0, 90, 180, 270)) {
                for (display in listOf(0, 90, 180, 270)) {
                    assertEquals(
                        CameraViewNumbers.relativeRotations[case++],
                        relativeRotation(sensor, display, facing),
                        "$facing sensor at $sensor on a display at $display")
                }
            }
        }
        assertEquals(CameraViewNumbers.relativeRotations.size, case)
    }
}
