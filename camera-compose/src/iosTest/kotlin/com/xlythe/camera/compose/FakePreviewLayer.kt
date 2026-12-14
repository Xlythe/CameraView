@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.QuartzCore.CALayer
import platform.UIKit.UIView

/**
 * AVFoundation's preview layer as this library takes it to behave, over a plain layer: it turns
 * a camera facing [facing] by its connection's [angle], as [rotationFromPreviewAngle] reads it,
 * mirrors if [mirrored] says, and stretches the frame over its bounds. Its point mapping is worked
 * out here from those, apart from the shared math the preview places it with.
 */
internal class FakePreviewLayer(
    /** Which way the camera faces, which decides which way its frames turn. */
    private val facing: CameraFacing,
    /** Whether it mirrors the frames, as it was made to. */
    val mirrored: Boolean,
    /** Whether it was made to turn the frames with the device. */
    val turnsWithDevice: Boolean = true,
) : PreviewLayer {
    override val layer = CALayer()

    /** The connection's rotation angle: portrait's to start with. */
    override var angle = 90
        private set

    /** Whether AVFoundation can map points, as it can once the layer has a connection. */
    var connected = true

    /** The view it follows the display from, while it does. */
    var followed: UIView? = null
        private set

    /** How many times it has been looked at again after a layout. */
    var refreshes = 0
        private set

    /** Whether it has been released. */
    var released = false
        private set

    /** What to tell when it turns, while followed. */
    private var onTurned: (() -> Unit)? = null

    /** Turns the frames by [angle], as AVFoundation does as the interface turns. */
    fun turnTo(angle: Int) {
        this.angle = angle
        onTurned?.invoke()
    }

    override fun follow(host: UIView, onTurned: () -> Unit) {
        followed = host
        this.onTurned = onTurned
    }

    override fun refresh() {
        refreshes++
    }

    override fun stopFollowing() {
        followed = null
        onTurned = null
    }

    override fun layerPoint(x: Double, y: Double): Offset? {
        if (!connected) return null
        // Turned clockwise: a quarter takes the top left to the top right.
        val (u, v) = when (rotationFromPreviewAngle(angle.toDouble(), facing)) {
            0 -> x to y
            90 -> 1 - y to x
            180 -> 1 - x to 1 - y
            else -> y to 1 - x
        }
        val across = if (mirrored) 1 - u else u
        return layer.bounds.useContents {
            Offset((across * size.width).toFloat(), (v * size.height).toFloat())
        }
    }

    override fun release() {
        released = true
        stopFollowing()
        layer.removeFromSuperlayer()
    }
}

/** A queue that runs each block at once, on the caller's thread. */
internal object ImmediateQueue : SerialQueue {
    override fun async(block: () -> Unit) = block()
}
