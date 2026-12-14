@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreGraphics.CGRectMake
import platform.UIKit.UIInterfaceOrientationLandscapeLeft
import platform.UIKit.UIInterfaceOrientationLandscapeRight
import platform.UIKit.UIInterfaceOrientationPortrait
import platform.UIKit.UIInterfaceOrientationPortraitUpsideDown
import platform.UIKit.UIInterfaceOrientationUnknown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * How the iOS preview reads AVFoundation's turn: from its rotation angle, from the interface's
 * orientation before iOS 17, and from where AVFoundation says the frame's corners land.
 */
class IosPreviewMathTest {
    /**
     * A back or external camera turns by AVFoundation's angle; a front camera, which AVFoundation
     * mirrors before it turns, the other way from landscape. Angles between quarters round.
     */
    @Test
    fun anglesBecomeTurns() {
        for ((angle, front) in listOf(0 to 180, 90 to 90, 180 to 0, 270 to 270)) {
            assertEquals(angle, rotationFromPreviewAngle(angle.toDouble(), CameraFacing.BACK))
            assertEquals(angle, rotationFromPreviewAngle(angle.toDouble(), CameraFacing.EXTERNAL))
            assertEquals(front, rotationFromPreviewAngle(angle.toDouble(), CameraFacing.FRONT))
        }
        assertEquals(90, rotationFromPreviewAngle(89.6, CameraFacing.BACK))
        assertEquals(270, rotationFromPreviewAngle(-90.0, CameraFacing.BACK))
        assertEquals(0, rotationFromPreviewAngle(360.0, CameraFacing.BACK))
    }

    /**
     * Before iOS 17 the turn follows the interface, and comes to what Android's rule gives a
     * camera mounted a quarter turn from portrait, as both of an iPhone's are: the display turned
     * a quarter clockwise is the home button on the right.
     */
    @Test
    fun theInterfaceTurnsTheFramesAsAndroidsRuleDoes() {
        val displayRotations = mapOf(
            UIInterfaceOrientationPortrait to 0,
            UIInterfaceOrientationLandscapeRight to 90,
            UIInterfaceOrientationPortraitUpsideDown to 180,
            UIInterfaceOrientationLandscapeLeft to 270,
        )
        for ((orientation, display) in displayRotations) {
            for (facing in listOf(CameraFacing.BACK, CameraFacing.FRONT)) {
                assertEquals(
                    relativeRotation(90, display, facing),
                    rotationFromPreviewAngle(previewAngleOf(orientation).toDouble(), facing),
                    "$facing at $orientation")
            }
        }
        assertEquals(90, previewAngleOf(UIInterfaceOrientationUnknown), "taken as portrait")
    }

    /** Each turn and mirroring is read back from where the corners land, on any layer's shape. */
    @Test
    fun theCornersSayHowTheFramesLie() {
        val buffers = listOf(Resolution(1920, 1080), Resolution(4032, 3024), Resolution(640, 480))
        val layers = listOf(Size(390f, 844f), Size(1920f, 1080f), Size(100f, 100f))
        for (buffer in buffers) {
            for (size in layers) {
                for (angle in listOf(0, 90, 180, 270)) {
                    for (facing in listOf(CameraFacing.BACK, CameraFacing.FRONT)) {
                        val mirrored = facing == CameraFacing.FRONT
                        val avFoundation = stretched(size, facing, mirrored, angle)
                        assertEquals(
                            PreviewGeometry(
                                buffer, rotationFromPreviewAngle(angle.toDouble(), facing), mirrored),
                            inferGeometry(buffer, size, avFoundation),
                            "$buffer on $size at $angle, $facing")
                    }
                    // Mirrored and not, either way round, as an external camera may be.
                    val unmirroredFront = stretched(size, CameraFacing.FRONT, false, angle)
                    assertEquals(
                        PreviewGeometry(
                            buffer, rotationFromPreviewAngle(angle.toDouble(), CameraFacing.FRONT),
                            false),
                        inferGeometry(buffer, size, unmirroredFront))
                }
            }
        }
    }

    /** AVFoundation's own rounding, well within a hundredth of the layer, reads the same. */
    @Test
    fun roundingReadsTheSame() {
        val size = Size(390f, 844f)
        val exact = stretched(size, CameraFacing.BACK, false, 90)
        val rounded = { x: Double, y: Double ->
            exact(x, y)?.let { Offset(it.x + 3f, it.y - 2.5f) }
        }
        assertEquals(
            PreviewGeometry(Resolution(1920, 1080), 90, false),
            inferGeometry(Resolution(1920, 1080), size, rounded))
    }

    /**
     * Nothing is read from a layer with no size, a mapping AVFoundation can't give, or one no
     * quarter turn makes.
     */
    @Test
    fun aMappingThatSaysNothingReadsNothing() {
        val buffer = Resolution(1920, 1080)
        val size = Size(390f, 844f)
        assertNull(inferGeometry(buffer, Size(0f, 844f), stretched(size, CameraFacing.BACK, false, 90)))
        assertNull(inferGeometry(buffer, size) { _, _ -> null })
        assertNull(inferGeometry(buffer, size) { _, _ -> Offset(0f, 0f) })
        assertNull(inferGeometry(buffer, size) { x, y -> Offset(x.toFloat(), y.toFloat()) })
        // Half the layer's width: stretched over another layer than this one.
        assertNull(inferGeometry(buffer, size) { x, y ->
            Offset((x * 195).toFloat(), (y * 844).toFloat())
        })
    }

    /** Where a [FakePreviewLayer] of [size] puts each point, as AVFoundation would. */
    private fun stretched(size: Size, facing: CameraFacing, mirrored: Boolean, angle: Int) =
        FakePreviewLayer(facing, mirrored).let { layer ->
            layer.layer.bounds =
                CGRectMake(0.0, 0.0, size.width.toDouble(), size.height.toDouble())
            layer.turnTo(angle)
            layer::layerPoint
        }
}
