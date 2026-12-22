@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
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
import kotlin.concurrent.Volatile

/**
 * An open iOS camera's frames, which AVFoundation's preview layer draws: hosted by the first
 * viewfinder showing the camera, and placed where the shared transform puts the frames.
 *
 * AVFoundation turns the frames upright as the display stands, and mirrors a front camera's. The
 * geometry is read back from where AVFoundation says the frame's corners land on the layer, so a
 * tap the viewfinder maps to the frame is the point AVFoundation's own mapping gives.
 *
 * While a look is drawn, its [EffectsPreview]'s layer lies over AVFoundation's, in the same place,
 * showing the frames graded; AVFoundation's layer still maps points and follows the display.
 * While AR runs, its images lie over both in the same way, as AR stops the camera's own session.
 */
internal class IosCameraPreview(
    /** The size of the frames the camera streams, until [resize] says otherwise. Main thread. */
    private var buffer: Resolution,
    /** Which way the camera faces, which decides whether its frames are mirrored. */
    private val facing: CameraFacing,
    /**
     * Makes the camera's preview layer on the main thread: mirrored or not, and turned with the
     * device or not.
     */
    private val makeLayer: (mirrored: Boolean, turnsWithDevice: Boolean) -> PreviewLayer,
    /** Runs blocks on the main thread, where the layer lives. */
    private val main: SerialQueue,
    /** Where the camera's frames come out for a look or overlays, or null where it draws none. */
    effectFrames: EffectFrames? = null,
    /** The interface's orientation, which the effects' and AR's frames turn with. */
    private val orientation: InterfaceOrientation = UiInterfaceOrientation,
) : CameraPreview, ArViewfinder {
    /** Draws a look and overlays over the preview, where the camera gives frames for them. */
    private val effects = effectFrames?.let {
        EffectsPreview(it, facing == CameraFacing.FRONT, orientation, main) { shownVisibleFrame() }
    }

    /** Whether the effects' layer is shown over AVFoundation's. Main thread only. */
    private var effectsShown = false

    /** Draws AR's images over everything while AR runs, or null. Set from any thread. */
    @Volatile
    private var arImages: EffectsPreview? = null

    /** The layer of [arImages] while it's hosted. Main thread only. */
    private var arLayerShown: EffectsPreview? = null

    /** How the frames lie, once a viewfinder has shown the camera. */
    private val mutableGeometry = MutableStateFlow<PreviewGeometry?>(null)

    override val geometry: StateFlow<PreviewGeometry?> = mutableGeometry.asStateFlow()

    /** The preview layer, made as a viewfinder first shows the camera. Main thread only. */
    private var layer: PreviewLayer? = null

    /** The viewfinders showing the camera, oldest first; the first hosts the layer. Main thread. */
    private val hosts = mutableListOf<Host>()

    /** Whether the camera has closed, after which nothing more is made or hosted. Main thread. */
    private var released = false

    /**
     * The part of the frame the viewfinder hosting the layer shows, which captures keep to, or
     * null where it shows none or nothing is placed yet. Read from any thread.
     */
    @Volatile
    var visibleFrame: Rect? = null
        private set

    /**
     * Draws [drawn] over the preview from the next frame on, or AVFoundation's own preview again
     * for null. Any thread.
     */
    fun setEffects(drawn: CoreImageEffects?) {
        val effects = effects ?: return
        val on = effects.set(drawn)
        main.async { showEffects(on) }
    }

    override fun showAr(frames: EffectFrames) {
        if (!CoreImageEffects.available) return
        val images = EffectsPreview(frames, facing == CameraFacing.FRONT, orientation, main) {
            shownVisibleFrame()
        }
        if (!images.set(CoreImageEffects.plain())) return
        arImages = images
        main.async { showArLayer() }
    }

    override fun hideAr() {
        val images = arImages ?: return
        arImages = null
        images.stop()
        main.async { showArLayer() }
    }

    /** Hosts AR's layer over the rest while AR's images are drawn, or takes it away. */
    private fun showArLayer() {
        val wanted = arImages.takeUnless { released }
        val shown = arLayerShown
        if (wanted === shown) return
        shown?.layer?.removeFromSuperlayer()
        arLayerShown = null
        val host = hosts.firstOrNull() ?: return
        val layer = layer ?: return
        if (wanted == null) return
        arLayerShown = wanted
        host.view.layer.addSublayer(wanted.layer)
        placeLayers(layer, host.transform, host.density)
    }

    /**
     * The part of the frame the viewfinder shows, in fractions of the frame turned and mirrored as
     * the preview shows it, or null for all of it. Any thread.
     */
    private fun shownVisibleFrame(): Rect? {
        val view = captureView()
        return view.visibleFrame?.let { uprightRect(it, view.rotationDegrees, view.mirrored) }
    }

    /** The drawn frame the preview showed last, retained for the caller, or null for none. */
    internal fun effectsFrame() = effects?.shownFrame()

    /** How the viewfinder shows the camera now, which every capture keeps to. Any thread. */
    fun captureView(): CaptureView {
        val geometry = mutableGeometry.value
        return CaptureView(
            orientation = captureOrientation(),
            visibleFrame = visibleFrame,
            rotationDegrees = geometry?.rotationDegrees ?: 0,
            mirrored = geometry?.mirrored ?: false,
        )
    }

    /**
     * How the preview turns and mirrors the frames now, which a capture's connection copies so
     * its picture or video stands as the preview does. Read from any thread.
     */
    fun captureOrientation(): CaptureOrientation {
        val geometry = mutableGeometry.value
            ?: return CaptureOrientation(VIDEO_PORTRAIT, facing == CameraFacing.FRONT)
        // The shared turn runs the other way from AVFoundation's for a front camera, which
        // AVFoundation mirrors before it turns.
        val angle = if (facing == CameraFacing.FRONT) {
            within360(180 - geometry.rotationDegrees)
        } else {
            within360(geometry.rotationDegrees)
        }
        val orientation = when (angle) {
            0 -> VIDEO_LANDSCAPE_RIGHT
            180 -> VIDEO_LANDSCAPE_LEFT
            270 -> VIDEO_PORTRAIT_UPSIDE_DOWN
            else -> VIDEO_PORTRAIT
        }
        return CaptureOrientation(orientation, geometry.mirrored)
    }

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
            visibleFrame = transform?.visibleFrame
            val layer = layer ?: return
            layer.refresh()
            placeLayers(layer, transform, density)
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
        if (effectsShown) effects?.layer?.removeFromSuperlayer()
        arLayerShown?.layer?.removeFromSuperlayer()
        arLayerShown = null
        hosts.firstOrNull()?.let { show(it) }
    }

    /** Lets go of the layer, from any thread, as the camera closes. */
    fun release() {
        effects?.stop()
        arImages?.stop()
        arImages = null
        main.async {
            released = true
            if (effectsShown) effects?.layer?.removeFromSuperlayer()
            effectsShown = false
            arLayerShown?.layer?.removeFromSuperlayer()
            arLayerShown = null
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
        if (effectsShown) effects?.let { host.view.layer.addSublayer(it.layer) }
        layer.follow(host.view, ::turned)
        turned()
        placeLayers(layer, host.transform, host.density)
        showArLayer()
    }

    /** Shows the effects' layer over AVFoundation's where [on] says, or takes it away. */
    private fun showEffects(on: Boolean) {
        val effects = effects ?: return
        if (released || on == effectsShown) return
        effectsShown = on
        if (!on) {
            effects.layer.removeFromSuperlayer()
            return
        }
        val host = hosts.firstOrNull() ?: return
        val layer = layer ?: return
        host.view.layer.addSublayer(effects.layer)
        // AR's images stay on top.
        arLayerShown?.let { host.view.layer.addSublayer(it.layer) }
        placeLayers(layer, host.transform, host.density)
    }

    /** Places AVFoundation's layer, and the effects' over it while they're shown, as [transform] says. */
    private fun placeLayers(layer: PreviewLayer, transform: PreviewTransform?, density: Float) {
        placePreviewLayer(layer.layer, transform, density)
        if (effectsShown) effects?.let { placePreviewLayer(it.layer, transform, density) }
        arLayerShown?.let { placePreviewLayer(it.layer, transform, density) }
    }

    /**
     * Follows the camera into frames of [size], as its session's preset moves: the geometry is
     * read again on the main thread, and the viewfinders place the frames anew. Any thread.
     */
    fun resize(size: Resolution) = main.async {
        if (released) return@async
        buffer = size
        turned()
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

/** AVCaptureVideoOrientationPortrait. */
private const val VIDEO_PORTRAIT = 1L

/** AVCaptureVideoOrientationPortraitUpsideDown. */
private const val VIDEO_PORTRAIT_UPSIDE_DOWN = 2L

/** AVCaptureVideoOrientationLandscapeRight: the home button on the right. */
private const val VIDEO_LANDSCAPE_RIGHT = 3L

/** AVCaptureVideoOrientationLandscapeLeft: the home button on the left. */
private const val VIDEO_LANDSCAPE_LEFT = 4L
