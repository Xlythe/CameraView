@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureVideoPreviewLayer
import platform.AVFoundation.AVLayerVideoGravityResize
import platform.CoreGraphics.CGPointMake
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.QuartzCore.CALayer
import platform.UIKit.UIApplication
import platform.UIKit.UIDevice
import platform.UIKit.UIDeviceOrientationDidChangeNotification
import platform.UIKit.UIView
import platform.darwin.NSObjectProtocol

/**
 * AVFoundation's preview layer over [session]: its frames stretched over the layer's bounds,
 * mirrored if [mirrored] says, and, where [turnsWithDevice] says the camera is the device's own,
 * turned upright as the interface stands.
 *
 * The turn is AVFoundation's video orientation, on every iOS version. iOS 17's rotation
 * coordinator would give the same angles for a built-in camera, but Kotlin/Native links every
 * Objective-C class it names strongly, so naming that class at all stops an app from launching
 * below iOS 17. A camera plugged in from outside stays at AVFoundation's own angle, as it doesn't
 * turn with the device.
 *
 * The orientation is read again as the device turns and after every layout, rather than
 * observed: the interface turns a quarter only with a layout, and half round only with the
 * device.
 */
internal class AvfPreviewLayer(
    session: AVCaptureSession,
    mirrored: Boolean,
    /** Whether the camera is the device's own, and so turns with it. */
    private val turnsWithDevice: Boolean,
    /**
     * A preview layer already attached to [session] before it started, or null to create one now.
     * Pre-attaching during session configuration avoids a multi-second AVFoundation lock stall if
     * the viewfinder attaches after ARKit has paused the session and taken the camera.
     */
    existing: AVCaptureVideoPreviewLayer? = null,
) : PreviewLayer {
    /** The layer AVFoundation draws into. */
    private val preview = (existing ?: AVCaptureVideoPreviewLayer(session = session)).apply {
        // Stretched, as the layer is given the turned frames' own shape.
        videoGravity = AVLayerVideoGravityResize
        connection?.let {
            if (it.isVideoMirroringSupported() &&
                (it.automaticallyAdjustsVideoMirroring || it.videoMirrored != mirrored)) {
                it.automaticallyAdjustsVideoMirroring = false
                it.videoMirrored = mirrored
            }
        }
    }

    /** The view the layer is shown in, while followed, whose interface turns it. */
    private var host: UIView? = null

    /** Hears the device turn, while followed. */
    private var observer: NSObjectProtocol? = null

    /** What to tell after the frames turn. */
    private var onTurned: () -> Unit = {}

    override val layer: CALayer
        get() = preview

    override val angle: Int
        get() = preview.connection?.let { previewAngleOf(it.videoOrientation) } ?: 0

    override fun follow(host: UIView, onTurned: () -> Unit) {
        stopFollowing()
        this.host = host
        this.onTurned = onTurned
        if (!turnsWithDevice) return
        UIDevice.currentDevice.beginGeneratingDeviceOrientationNotifications()
        observer = NSNotificationCenter.defaultCenter.addObserverForName(
            UIDeviceOrientationDidChangeNotification, null, NSOperationQueue.mainQueue,
        ) {
            refresh()
            // Again once the interface has had its turn to follow the device.
            NSOperationQueue.mainQueue.addOperationWithBlock { refresh() }
        }
        refresh()
    }

    override fun refresh() {
        if (!turnsWithDevice || host == null) return
        val connection = preview.connection ?: return
        val orientation = interfaceOrientation() ?: return
        if (connection.isVideoOrientationSupported() && connection.videoOrientation != orientation) {
            connection.videoOrientation = orientation
            onTurned()
        }
    }

    override fun stopFollowing() {
        observer?.let {
            NSNotificationCenter.defaultCenter.removeObserver(it)
            UIDevice.currentDevice.endGeneratingDeviceOrientationNotifications()
        }
        observer = null
        host = null
        onTurned = {}
    }

    override fun layerPoint(x: Double, y: Double): Offset? {
        if (preview.connection == null) return null
        return preview.pointForCaptureDevicePointOfInterest(CGPointMake(x, y)).useContents {
            if (this.x.isFinite() && this.y.isFinite()) Offset(this.x.toFloat(), this.y.toFloat())
            else null
        }
    }

    override fun release() {
        stopFollowing()
        preview.removeFromSuperlayer()
        preview.session = null
    }

    /** The orientation of the interface the layer shows in, where one is known. */
    private fun interfaceOrientation(): Long? =
        if (atLeastIos(13)) host?.window?.windowScene?.interfaceOrientation
        else UIApplication.sharedApplication.statusBarOrientation
}
