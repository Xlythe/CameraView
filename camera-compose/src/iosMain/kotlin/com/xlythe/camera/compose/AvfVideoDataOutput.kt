@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.useContents
import platform.AVFoundation.AVCaptureConnection
import platform.AVFoundation.AVCaptureOutput
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureVideoDataOutput
import platform.AVFoundation.AVCaptureVideoDataOutputSampleBufferDelegateProtocol
import platform.AVFoundation.AVMediaTypeVideo
import platform.CoreFoundation.CFRetain
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreMedia.CMTime
import platform.CoreMedia.kCMTimeFlags_Valid
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.Foundation.CFBridgingRelease
import platform.Foundation.NSNumber
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIDevice
import platform.UIKit.UIDeviceOrientationDidChangeNotification
import platform.UIKit.UIInterfaceOrientationPortrait
import platform.UIKit.UIInterfaceOrientationUnknown
import platform.UIKit.UISceneActivationStateForegroundActive
import platform.UIKit.UIWindowScene
import platform.darwin.NSObject
import platform.darwin.NSObjectProtocol
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_queue_create
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * AVFoundation's video data output on [session], while it's added: it hands each frame over on a
 * queue of its own and drops a frame that comes while the last is still being handed over, so
 * the newest goes next. Its frames' timestamps are their presentation times on the session's
 * clock, the host clock.
 */
internal class AvfVideoDataOutput(
    /** The session the output joins. */
    private val session: AVCaptureSession,
) : VideoDataOutput {
    /** The output while it's in the session. */
    private var output: AVCaptureVideoDataOutput? = null

    /** Takes the output's frames: held here, as the output doesn't keep it alive. */
    private var delegate: FrameDelegate? = null

    /** The orientation the connection gives frames as the sensor reads them, to turn back to. */
    private var sensorOrientation: Long? = null

    /** Where the frames are handed over, one at a time. */
    private val queue = dispatch_queue_create("camera.video", null)

    override fun add(
        pixelFormat: UInt?,
        frames: (CMSampleBufferRef) -> Unit,
        dropped: () -> Unit,
    ): Boolean {
        remove()
        val output = AVCaptureVideoDataOutput()
        output.alwaysDiscardsLateVideoFrames = true
        if (pixelFormat != null) {
            output.videoSettings = mapOf<Any?, Any?>(
                pixelFormatKey to NSNumber(unsignedInt = pixelFormat))
        }
        val delegate = FrameDelegate(frames, dropped)
        output.setSampleBufferDelegate(delegate, queue)
        session.beginConfiguration()
        try {
            if (!session.canAddOutput(output)) return false
            session.addOutput(output)
            // The frames as the sensor sees them, until a recording turns them.
            output.connectionWithMediaType(AVMediaTypeVideo)?.let {
                sensorOrientation = it.videoOrientation
                if (it.isVideoMirroringSupported()) {
                    it.automaticallyAdjustsVideoMirroring = false
                    it.videoMirrored = false
                }
            }
        } finally {
            session.commitConfiguration()
        }
        this.output = output
        this.delegate = delegate
        return true
    }

    override fun turn(orientation: CaptureOrientation?) {
        val connection = output?.connectionWithMediaType(AVMediaTypeVideo) ?: return
        val videoOrientation = orientation?.videoOrientation ?: sensorOrientation
        if (videoOrientation != null && connection.isVideoOrientationSupported()) {
            connection.videoOrientation = videoOrientation
        }
        if (connection.isVideoMirroringSupported()) {
            connection.automaticallyAdjustsVideoMirroring = false
            connection.videoMirrored = orientation?.mirrored ?: false
        }
    }

    override fun remove() {
        val output = output ?: return
        output.setSampleBufferDelegate(null, null)
        session.beginConfiguration()
        session.removeOutput(output)
        session.commitConfiguration()
        this.output = null
        delegate = null
        sensorOrientation = null
    }

    /** Hands each frame to [frames], and tells [dropped] of each the output drops. */
    private class FrameDelegate(
        /** Takes the frames. */
        private val frames: (CMSampleBufferRef) -> Unit,
        /** Hears of each frame the output drops. */
        private val dropped: () -> Unit,
    ) : NSObject(), AVCaptureVideoDataOutputSampleBufferDelegateProtocol {
        @ObjCSignatureOverride
        override fun captureOutput(
            output: AVCaptureOutput,
            didOutputSampleBuffer: CMSampleBufferRef?,
            fromConnection: AVCaptureConnection,
        ) {
            didOutputSampleBuffer?.let(frames)
        }

        @ObjCSignatureOverride
        override fun captureOutput(
            output: AVCaptureOutput,
            didDropSampleBuffer: CMSampleBufferRef?,
            fromConnection: AVCaptureConnection,
        ) {
            dropped()
        }
    }

    private companion object {
        /** The video settings' key for the pixel format, as Foundation's string. */
        val pixelFormatKey: Any? = CFBridgingRelease(CFRetain(kCVPixelBufferPixelFormatTypeKey))
    }
}

/** [time] in nanoseconds, or 0 where it isn't a time. */
internal fun nanosOf(time: CValue<CMTime>): Long = time.useContents {
    if (flags and kCMTimeFlags_Valid == 0u || timescale <= 0) {
        0
    } else {
        // In two parts, as a clock's ticks times a billion would overflow.
        value / timescale * 1_000_000_000L + value % timescale * 1_000_000_000L / timescale
    }
}

/**
 * The app's interface orientation, as a camera's preview follows it: read again each time the
 * device turns, and once more after, when the interface has had its turn to follow.
 */
internal object UiInterfaceOrientation : InterfaceOrientation {
    /** The orientation last read. */
    private val current = AtomicLong(UIInterfaceOrientationPortrait)

    /** How many follow it now. On the main thread. */
    private var followers = 0

    /** Hears the device turn, while any follow. On the main thread. */
    private var observer: NSObjectProtocol? = null

    override val value: Long
        get() = current.load()

    override fun follow(): AutoCloseable {
        dispatch_async(dispatch_get_main_queue()) { started() }
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                dispatch_async(dispatch_get_main_queue()) { stopped() }
            }
        }
    }

    private fun started() {
        if (followers++ > 0) return
        UIDevice.currentDevice.beginGeneratingDeviceOrientationNotifications()
        observer = NSNotificationCenter.defaultCenter.addObserverForName(
            UIDeviceOrientationDidChangeNotification, null, NSOperationQueue.mainQueue,
        ) {
            refresh()
            NSOperationQueue.mainQueue.addOperationWithBlock { refresh() }
        }
        refresh()
    }

    private fun stopped() {
        if (--followers > 0) return
        observer?.let {
            NSNotificationCenter.defaultCenter.removeObserver(it)
            UIDevice.currentDevice.endGeneratingDeviceOrientationNotifications()
        }
        observer = null
    }

    /** Reads the orientation of the app's active scene. On the main thread. */
    private fun refresh() {
        // Nil where no app runs, as in a test process, though UIKit declares it never is.
        val application: UIApplication? = UIApplication.sharedApplication
        val orientation = if (application == null) {
            null
        } else if (atLeastIos(13)) {
            val scenes = application.connectedScenes.filterIsInstance<UIWindowScene>()
            val scene = scenes.firstOrNull {
                it.activationState == UISceneActivationStateForegroundActive
            } ?: scenes.firstOrNull()
            scene?.interfaceOrientation
        } else {
            application.statusBarOrientation
        }
        if (orientation != null && orientation != UIInterfaceOrientationUnknown) {
            current.store(orientation)
        }
    }
}
