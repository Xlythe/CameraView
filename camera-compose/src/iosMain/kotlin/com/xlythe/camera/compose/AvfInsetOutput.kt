@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import platform.AVFoundation.AVCaptureConnection
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceInput
import platform.AVFoundation.AVCaptureDevicePositionFront
import platform.AVFoundation.AVCaptureInputPort
import platform.AVFoundation.AVCaptureMultiCamSession
import platform.AVFoundation.AVCaptureOutput
import platform.AVFoundation.AVCaptureVideoDataOutput
import platform.AVFoundation.AVCaptureVideoDataOutputSampleBufferDelegateProtocol
import platform.AVFoundation.AVCaptureVideoOrientationPortrait
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.deviceType
import platform.AVFoundation.position
import platform.CoreFoundation.CFRetain
import platform.CoreMedia.CMSampleBufferGetImageBuffer
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.Foundation.CFBridgingRelease
import platform.Foundation.NSNumber
import platform.darwin.NSObject
import platform.darwin.dispatch_queue_create

/**
 * A second camera in a multi-camera session: its input and a video data output of its own,
 * joined by a connection made by hand, as such a session asks, so neither camera's frames reach
 * the other's outputs. Its frames come BGRA, turned as a portrait screen shows them and mirrored
 * for a front camera, as its own preview would show it.
 */
internal class AvfInsetOutput(
    /** The session both cameras stream in. */
    private val session: AVCaptureMultiCamSession,
    /** The second camera. */
    private val device: AVCaptureDevice,
) : InsetFrames {
    /** The second camera's output. */
    private val output = AVCaptureVideoDataOutput()

    /** Takes the output's frames: held here, as the output doesn't keep it alive. */
    private var delegate: InsetDelegate? = null

    /** Where the frames are handed over. */
    private val queue = dispatch_queue_create("camera.inset", null)

    /**
     * Adds the camera and its output to the session, inside the session's configuration; says
     * whether the session took both. Takes back what it added where it didn't.
     */
    fun add(): Boolean {
        val input = AVCaptureDeviceInput.deviceInputWithDevice(device, null) ?: return false
        session.beginConfiguration()
        try {
            if (!session.canAddInput(input)) return false
            session.addInputWithNoConnections(input)
            if (!session.canAddOutput(output)) {
                session.removeInput(input)
                return false
            }
            session.addOutputWithNoConnections(output)
            output.alwaysDiscardsLateVideoFrames = true
            output.videoSettings = mapOf<Any?, Any?>(pixelFormatKey to NSNumber(unsignedInt = BGRA))
            val port = input.portsWithMediaType(AVMediaTypeVideo, device.deviceType, device.position)
                .firstOrNull() as? AVCaptureInputPort
            val connection = port?.let { AVCaptureConnection(inputPorts = listOf(it), output = output) }
            if (connection == null || !session.canAddConnection(connection)) {
                session.removeOutput(output)
                session.removeInput(input)
                return false
            }
            session.addConnection(connection)
            if (connection.isVideoOrientationSupported()) {
                connection.videoOrientation = AVCaptureVideoOrientationPortrait
            }
            if (connection.isVideoMirroringSupported()) {
                connection.automaticallyAdjustsVideoMirroring = false
                connection.videoMirrored = device.position == AVCaptureDevicePositionFront
            }
            return true
        } finally {
            session.commitConfiguration()
        }
    }

    override fun start(listener: (CVPixelBufferRef) -> Unit) {
        val taking = InsetDelegate { sample -> CMSampleBufferGetImageBuffer(sample)?.let(listener) }
        delegate = taking
        output.setSampleBufferDelegate(taking, queue)
    }

    override fun stop() {
        output.setSampleBufferDelegate(null, null)
        delegate = null
    }

    /** Hands each frame to [frames]. */
    private class InsetDelegate(
        /** Takes the frames. */
        private val frames: (CMSampleBufferRef) -> Unit,
    ) : NSObject(), AVCaptureVideoDataOutputSampleBufferDelegateProtocol {
        @ObjCSignatureOverride
        override fun captureOutput(
            output: AVCaptureOutput,
            didOutputSampleBuffer: CMSampleBufferRef?,
            fromConnection: AVCaptureConnection,
        ) {
            didOutputSampleBuffer?.let(frames)
        }
    }

    private companion object {
        /** The video settings' key for the pixel format, as Foundation's string. */
        val pixelFormatKey: Any? = CFBridgingRelease(CFRetain(kCVPixelBufferPixelFormatTypeKey))

        /** Core Video's BGRA pixel format. */
        const val BGRA: UInt = 0x42475241u
    }
}
