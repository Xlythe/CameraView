@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreGraphics.CGRectMake
import platform.QuartzCore.CALayer
import platform.QuartzCore.CATransaction
import platform.UIKit.UIInterfaceOrientationLandscapeLeft
import platform.UIKit.UIInterfaceOrientationLandscapeRight
import platform.UIKit.UIInterfaceOrientationPortraitUpsideDown
import platform.UIKit.UIView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * AVFoundation's preview layer for one capture session, as the viewfinder drives it from the main
 * thread: AVFoundation draws the frames turned upright and, for a front camera, mirrored, stretched
 * over the layer's bounds, and says where each point of the frame lands. [AvfPreviewLayer] is
 * AVFoundation's; the tests stand a plain layer in its place.
 */
internal interface PreviewLayer {
    /** The layer to host. */
    val layer: CALayer

    /**
     * Degrees AVFoundation turns the frames now, as its connection's rotation angle says: 0, 90,
     * 180 or 270.
     */
    val angle: Int

    /**
     * Turns the frames upright for the display [host] is on, and keeps them so as the display
     * turns, calling [onTurned] after each change, until [stopFollowing]: through the rotation
     * coordinator from iOS 17, and the interface's orientation before.
     */
    fun follow(host: UIView, onTurned: () -> Unit)

    /** Reads the display's turn again, as after a layout, and turns the frames if it changed. */
    fun refresh()

    /** Stops following the display. */
    fun stopFollowing()

    /**
     * Where the point ([x], [y]) of the frame, AVFoundation's point of interest, shows on the
     * layer, in its points, as AVFoundation maps it. Null where AVFoundation can't say yet.
     */
    fun layerPoint(x: Double, y: Double): Offset?

    /** Lets go of the session. */
    fun release()
}

/**
 * Degrees clockwise a camera's frames turn to stand upright, for AVFoundation's preview angle
 * [angle] on a camera facing [facing]. AVFoundation mirrors a front camera's frames before it turns
 * them, so the turn before a mirror, which the shared geometry states, runs the other way from
 * landscape: 180 less the angle.
 */
internal fun rotationFromPreviewAngle(angle: Double, facing: CameraFacing): Int {
    val quarter = within360((angle / 90).roundToInt() * 90)
    return if (facing == CameraFacing.FRONT) within360(180 - quarter) else quarter
}

/**
 * AVFoundation's preview angle for the interface orientation [orientation], as its
 * AVCaptureVideoOrientation of the same name turns the frames before iOS 17: portrait is a
 * quarter turn, landscape with the home button on the right none.
 */
internal fun previewAngleOf(orientation: Long): Int = when (orientation) {
    UIInterfaceOrientationLandscapeRight -> 0
    UIInterfaceOrientationPortraitUpsideDown -> 270
    UIInterfaceOrientationLandscapeLeft -> 180
    else -> 90
}

/**
 * How [buffer]'s frames lie on a layer of [layerSize] points, read from where AVFoundation says
 * the frame's corners land on it: the turn and mirroring whose stretched placement puts every
 * corner there. Null where AVFoundation can't say yet, or says something no quarter turn does.
 */
internal fun inferGeometry(
    buffer: Resolution,
    layerSize: Size,
    layerPoint: (Double, Double) -> Offset?,
): PreviewGeometry? {
    if (layerSize.width <= 0f || layerSize.height <= 0f) return null
    val corners = listOf(Offset(0f, 0f), Offset(1f, 0f), Offset(0f, 1f), Offset(1f, 1f))
    val actual = corners.map { layerPoint(it.x.toDouble(), it.y.toDouble()) ?: return null }
    // Within a hundredth of the layer, which AVFoundation's own rounding stays well inside.
    val tolerance = 0.01f * maxOf(layerSize.width, layerSize.height)
    for (turn in listOf(0, 90, 180, 270)) {
        for (mirrored in listOf(false, true)) {
            val geometry = PreviewGeometry(buffer, turn, mirrored)
            val transform = previewTransform(
                geometry, layerSize, ContentScale.FillBounds, Alignment.Center, LayoutDirection.Ltr)
                ?: continue
            val fits = corners.indices.all { i ->
                val expected = transform.frameToView(corners[i])
                abs(expected.x - actual[i].x) <= tolerance &&
                    abs(expected.y - actual[i].y) <= tolerance
            }
            if (fits) return geometry
        }
    }
    return null
}

/**
 * Places [layer], whose frames AVFoundation turns, mirrors and stretches over its bounds, where
 * [transform] puts the turned frame on the viewfinder: its frame is the transform's shown region,
 * in points at [density] pixels each. Hidden while there's no transform. Not animated, since
 * Compose has already moved everything else.
 */
internal fun placePreviewLayer(layer: CALayer, transform: PreviewTransform?, density: Float) {
    CATransaction.begin()
    CATransaction.setDisableActions(true)
    if (transform == null) {
        layer.hidden = true
    } else {
        val shown = transform.shown
        layer.frame = CGRectMake(
            shown.left.toDouble() / density, shown.top.toDouble() / density,
            shown.width.toDouble() / density, shown.height.toDouble() / density)
        layer.hidden = false
    }
    CATransaction.commit()
}
