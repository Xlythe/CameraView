@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import platform.CoreGraphics.CGRectMake
import platform.UIKit.UIView

/**
 * An open iOS camera's frames, which AVFoundation's preview layer draws: hosted by the first
 * viewfinder showing the camera, and placed where the shared transform puts the frames.
 *
 * AVFoundation turns the frames upright as the display stands, and mirrors a front camera's. The
 * geometry is read back from where AVFoundation says the frame's corners land on the layer, so a
 * tap the viewfinder maps to the frame is the point AVFoundation's own mapping gives.
 */
internal class IosCameraPreview(
    /** The size of the frames the camera streams. */
    private val buffer: Resolution,
    /** Which way the camera faces, which decides whether its frames are mirrored. */
    private val facing: CameraFacing,
    /**
     * Makes the camera's preview layer on the main thread: mirrored or not, and turned with the
     * device or not.
     */
    private val makeLayer: (mirrored: Boolean, turnsWithDevice: Boolean) -> PreviewLayer,
    /** Runs blocks on the main thread, where the layer lives. */
    private val main: SerialQueue,
) : CameraPreview {
    /** How the frames lie, once a viewfinder has shown the camera. */
    private val mutableGeometry = MutableStateFlow<PreviewGeometry?>(null)

    override val geometry: StateFlow<PreviewGeometry?> = mutableGeometry.asStateFlow()

    /** The preview layer, made as a viewfinder first shows the camera. Main thread only. */
    private var layer: PreviewLayer? = null

    /** The viewfinders showing the camera, oldest first; the first hosts the layer. Main thread. */
    private val hosts = mutableListOf<Host>()

    /** Whether the camera has closed, after which nothing more is made or hosted. Main thread. */
    private var released = false

    @Composable
    override fun Content(transform: PreviewTransform?, modifier: Modifier) {
        val placement by rememberUpdatedState(transform)
        val density by rememberUpdatedState(LocalDensity.current.density)
        UIKitView(
            factory = ::host,
            modifier = modifier,
            // Reads both through state, so it runs again whenever either changes.
            update = { view -> place(view, placement, density) },
            onRelease = ::unhost,
            // Not interactive either, so taps reach the viewfinder's overlay above it.
            properties = UIKitInteropProperties(
                interactionMode = null, isNativeAccessibilityEnabled = false),
        )
    }

    /** A new view for a viewfinder to host the frames in, which the first takes the layer into. */
    internal fun host(): UIView {
        // Takes no touches, which pass through to the viewfinder's overlay, and shows nothing
        // past the viewfinder's edges, where a cropped frame overflows.
        val view = UIView(CGRectMake(0.0, 0.0, 0.0, 0.0)).apply {
            userInteractionEnabled = false
            clipsToBounds = true
        }
        val host = Host(view)
        hosts += host
        if (hosts.size == 1) show(host)
        return host.view
    }

    /**
     * Records where [view]'s viewfinder puts the frames, at [density] pixels a point, and places
     * the layer there if [view] hosts it.
     */
    internal fun place(view: UIView, transform: PreviewTransform?, density: Float) {
        val host = hosts.firstOrNull { it.view == view } ?: return
        host.transform = transform
        host.density = density
        if (host === hosts.first()) {
            val layer = layer ?: return
            layer.refresh()
            placePreviewLayer(layer.layer, transform, density)
        }
    }

    /** Lets [view]'s viewfinder go, handing the layer to the next one where it hosted it. */
    internal fun unhost(view: UIView) {
        val index = hosts.indexOfFirst { it.view == view }
        if (index < 0) return
        hosts.removeAt(index)
        if (index > 0) return
        val layer = layer ?: return
        layer.stopFollowing()
        layer.layer.removeFromSuperlayer()
        hosts.firstOrNull()?.let { show(it) }
    }

    /** Lets go of the layer, from any thread, as the camera closes. */
    fun release() {
        main.async {
            released = true
            layer?.release()
            layer = null
        }
    }

    /** Hosts the layer in [host], making it the first time, and follows the display from there. */
    private fun show(host: Host) {
        if (released) return
        // A camera plugged in from outside doesn't turn with the device.
        val turns = facing != CameraFacing.EXTERNAL
        val layer = layer ?: makeLayer(mirrorsPreview(facing), turns).also {
            // Some size of the frames' shape, for AVFoundation to map onto until it's placed.
            it.layer.frame =
                CGRectMake(0.0, 0.0, buffer.width.toDouble(), buffer.height.toDouble())
            it.layer.hidden = true
            layer = it
        }
        host.view.layer.addSublayer(layer.layer)
        layer.follow(host.view, ::turned)
        turned()
        placePreviewLayer(layer.layer, host.transform, host.density)
    }

    /** Reads how the frames lie now, after the display turns or the layer is first shown. */
    private fun turned() {
        val layer = layer ?: return
        val size =
            layer.layer.bounds.useContents { Size(size.width.toFloat(), size.height.toFloat()) }
        mutableGeometry.value = inferGeometry(buffer, size, layer::layerPoint)
            ?: PreviewGeometry(
                buffer, rotationFromPreviewAngle(layer.angle.toDouble(), facing),
                mirrorsPreview(facing))
    }

    /** One viewfinder showing the camera, and where it last put the frames. */
    private class Host(
        /** The view it hosts the frames in. */
        val view: UIView,
    ) {
        /** Where the viewfinder puts the frames, or null while it can't yet. */
        var transform: PreviewTransform? = null

        /** Pixels a point, on the viewfinder's screen. */
        var density: Float = 1f
    }
}
