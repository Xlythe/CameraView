package com.xlythe.camera.compose

import android.graphics.Matrix
import android.graphics.RectF
import android.widget.ImageView
import com.xlythe.view.camera.ICameraModule
import com.xlythe.view.camera.TransformMath
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Camera-view still gives [CameraViewNumbers], which CameraViewParityTest holds the shared math
 * to: so the two agree, and a change to either shows here. This runs camera-view's own code, the
 * TransformMath its preview, focus areas and overlays go through.
 */
class CameraViewNumbersTest : PlatformTest() {
    @Test
    fun cameraViewPlacesFramesAsRecorded() {
        for (case in CameraViewNumbers.placements) {
            val crop = RectF(case.crop.left, case.crop.top, case.crop.right, case.crop.bottom)
            val matrix = when (case.placement) {
                Placement.PREVIEW_CROP -> TransformMath.centerCrop(
                    crop, case.rotation, case.mirrored, case.viewWidth, case.viewHeight)
                Placement.PREVIEW_FIT -> TransformMath.centerInside(
                    crop, case.rotation, case.mirrored, case.viewWidth, case.viewHeight)
                else -> TransformMath.place(
                    crop, case.rotation, case.mirrored, case.viewWidth, case.viewHeight,
                    ImageView.ScaleType.valueOf(case.placement.name))
            }
            val values = FloatArray(9)
            matrix.getValues(values)
            for (i in 0 until 6) {
                assertTrue(abs(case.expected[i] - values[i]) <= 1e-3f,
                    "entry $i of $case: recorded ${case.expected[i]}, now ${values[i]}")
            }
            assertEquals(0f, values[Matrix.MPERSP_0], "$case")
            assertEquals(0f, values[Matrix.MPERSP_1], "$case")
        }
    }

    @Test
    fun cameraViewMetersAsRecorded() {
        for (case in CameraViewNumbers.metering) {
            val frame = RectF(0f, 0f, case.frameWidth.toFloat(), case.frameHeight.toFloat())

            val area = TransformMath.meteringArea(
                case.x, case.y, case.viewWidth, case.viewHeight, case.rotation, case.mirrored,
                frame, 1f)
            val shown = TransformMath.viewArea(
                area, case.viewWidth, case.viewHeight, case.rotation, case.mirrored, frame)

            assertEquals(
                case.area.toList(), listOf(area.left, area.top, area.right, area.bottom), "$case")
            val now = listOf(shown.left, shown.top, shown.right, shown.bottom)
            for (i in 0 until 4) {
                assertTrue(abs(case.viewArea[i] - now[i]) <= 1e-3f,
                    "edge $i of $case: recorded ${case.viewArea[i]}, now ${now[i]}")
            }
        }
    }

    @Test
    fun cameraViewTurnsFramesAsRecorded() {
        var case = 0
        for (facing in listOf(CameraFacing.BACK, CameraFacing.FRONT, CameraFacing.EXTERNAL)) {
            for (sensor in listOf(0, 90, 180, 270)) {
                for (display in listOf(0, 90, 180, 270)) {
                    // Camera-view's backends call a camera front-facing only when it faces the
                    // user, so an external camera turns as a back one does.
                    assertEquals(
                        CameraViewNumbers.relativeRotations[case++],
                        ICameraModule.getRelativeImageOrientation(
                            display, sensor, facing == CameraFacing.FRONT, false),
                        "$facing sensor at $sensor on a display at $display")
                }
            }
        }
    }
}
