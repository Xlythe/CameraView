@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceRotationCoordinator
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
import kotlin.math.roundToInt

/**
 * AVFoundation's preview layer over [session], which streams [device]: its frames stretched over
 * the layer's bounds, mirrored if [mirrored] says, and turned upright by the angle the device's
 * rotation coordinator gives from iOS 17, and the interface's orientation before.
 *
 * The angle is read again as the device turns and after every layout, rather than observed: the
 * interface turns a quarter only with a layout, and half round only with the device.
 */
internal class AvfPreviewLayer(
    session: AVCaptureSession,
    /** The camera, whose rotation coordinator says how far to turn the frames from iOS 17. */
    private val device: AVCaptureDevice,
    mirrored: Boolean,
) : PreviewLayer {
    /** The layer AVFoundation draws into. */
    private val preview = AVCaptureVideoPreviewLayer(session = session).apply {
        // Stretched, as the layer is given the turned frames' own shape.
        videoGravity = AVLayerVideoGravityResize
        connection?.let {
            if (it.isVideoMirroringSupported()) {
                it.automaticallyAdjustsVideoMirroring = false
                it.videoMirrored = mirrored
            }
        }
    }

    /** The view the layer is shown in, while followed, whose interface turns it before iOS 17. */
    private var host: UIView? = null

    /** Says how far to turn the frames, from iOS 17, while followed. */
    private var coordinator: AVCaptureDeviceRotationCoordinator? = null

    /** Hears the device turn, while followed. */
    private var observer: NSObjectProtocol? = null

    /** What to tell after the frames turn. */
    private var onTurned: () -> Unit = {}

    override val layer: CALayer
        get() = preview

    override val angle: Int
        get() {
            val connection = preview.connection ?: return 0
            return if (atLeastIos(17)) {
                within360((connection.videoRotationAngle / 90).roundToInt() * 90)
            } else {
                previewAngleOf(connection.videoOrientation)
            }
        }

    override fun follow(host: UIView, onTurned: () -> Unit) {
        stopFollowing()
        this.host = host
        this.onTurned = onTurned
        if (atLeastIos(17)) {
            coordinator =
                AVCaptureDeviceRotationCoordinator(device = device, previewLayer = preview)
        }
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
        val connection = preview.connection ?: return
        val coordinator = coordinator
        if (coordinator != null) {
            val angle = coordinator.videoRotationAngleForHorizonLevelPreview
            if (connection.isVideoRotationAngleSupported(angle) &&
                connection.videoRotationAngle != angle) {
                connection.videoRotationAngle = angle
                onTurned()
            }
        } else if (host != null) {
            val orientation = interfaceOrientation() ?: return
            if (connection.isVideoOrientationSupported() &&
                connection.videoOrientation != orientation) {
                connection.videoOrientation = orientation
                onTurned()
            }
        }
    }

    override fun stopFollowing() {
        observer?.let {
            NSNotificationCenter.defaultCenter.removeObserver(it)
            UIDevice.currentDevice.endGeneratingDeviceOrientationNotifications()
        }
        observer = null
        coordinator = null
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
