@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.inputNumberOfChannels
import platform.AVFAudio.sampleRate
import platform.AVFoundation.AVCaptureAudioDataOutput
import platform.AVFoundation.AVCaptureAudioDataOutputSampleBufferDelegateProtocol
import platform.AVFoundation.AVCaptureConnection
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceInput
import platform.AVFoundation.AVCaptureOutput
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureVideoDataOutput
import platform.AVFoundation.AVCaptureVideoDataOutputSampleBufferDelegateProtocol
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMediaTypeVideo
import platform.CoreMedia.CMClockGetHostTimeClock
import platform.CoreMedia.CMClockGetTime
import platform.CoreMedia.CMSampleBufferRef
import platform.Foundation.NSLock
import platform.Foundation.NSNotificationCenter
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIBackgroundTaskInvalid
import platform.darwin.NSObject
import platform.darwin.NSObjectProtocol
import platform.darwin.dispatch_queue_create

/**
 * The host's clock, which a capture session stamps its frames and sound on, in nanoseconds.
 */
internal object HostClock : CaptureClock {
    override fun nowNanos(): Long = CMClockGetTime(CMClockGetHostTimeClock()).useContents {
        value / timescale * 1_000_000_000L + value % timescale * 1_000_000_000L / timescale
    }
}

/** UIKit's background tasks, which give an app time to finish a file once it leaves the screen. */
internal object UiKitBackgroundTasks : BackgroundTasks {
    override fun begin(name: String): AutoCloseable {
        val application = UIApplication.sharedApplication
        var task = UIBackgroundTaskInvalid
        val end = {
            if (task != UIBackgroundTaskInvalid) {
                application.endBackgroundTask(task)
                task = UIBackgroundTaskInvalid
            }
        }
        task = application.beginBackgroundTaskWithName(name) { end() }
        return AutoCloseable { end() }
    }
}

/**
 * Calls [block] each time the app leaves the screen, on the main thread, until the result is
 * closed: a recording ends then, as the camera stops for an app that can't be seen.
 */
internal fun onEnterBackground(block: () -> Unit): AutoCloseable {
    val token: NSObjectProtocol = NSNotificationCenter.defaultCenter.addObserverForName(
        UIApplicationDidEnterBackgroundNotification, null, null) { block() }
    return AutoCloseable { NSNotificationCenter.defaultCenter.removeObserver(token) }
}

/**
 * The data outputs a recording takes its frames and sound from, added to [session]: the
 * camera's frames, and with [withMicrophone] the default microphone's sound. Each hands its
 * buffers to the [sink] set now, on a queue of its own.
 */
internal class AvfRecordingOutputs(
    /** The capture session the camera streams into. */
    private val session: AVCaptureSession,
    /** Whether to add the microphone to the session. */
    withMicrophone: Boolean,
) : AutoCloseable {
    /** The camera's frames. */
    private val video = AVCaptureVideoDataOutput()

    /** The microphone's sound, or null without it. */
    private val audio: AVCaptureAudioDataOutput?

    /** The microphone's input, or null without it. */
    private val microphone: AVCaptureDeviceInput?

    /** Guards [sink]. */
    private val lock = NSLock()

    /** Where buffers go now, or nowhere where that's null. */
    private var sink: SampleSink? = null

    /** Hands the camera's frames to [sink]. */
    private val videoDelegate = VideoDelegate { buffer -> current()?.video(buffer) }

    /** Hands the microphone's sound to [sink]. */
    private val audioDelegate = AudioDelegate { buffer -> current()?.audio(buffer) }

    /** Whether the session took the camera's frames' output. */
    val isAdded: Boolean

    init {
        session.beginConfiguration()
        video.alwaysDiscardsLateVideoFrames = true
        video.setSampleBufferDelegate(
            videoDelegate, dispatch_queue_create("camera.recording.video", null))
        isAdded = session.canAddOutput(video)
        if (isAdded) session.addOutput(video)
        val device =
            if (withMicrophone) AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeAudio) else null
        microphone = device?.let { AVCaptureDeviceInput.deviceInputWithDevice(it, null) }
            ?.takeIf { session.canAddInput(it) }
            ?.also { session.addInput(it) }
        audio = microphone?.let { AVCaptureAudioDataOutput() }?.takeIf { session.canAddOutput(it) }
        audio?.setSampleBufferDelegate(
            audioDelegate, dispatch_queue_create("camera.recording.audio", null))
        audio?.let { session.addOutput(it) }
        session.commitConfiguration()
    }

    /** The microphone's sound as AAC is to record it, or null without a microphone. */
    val audioFormat: AudioTrackFormat?
        get() = audio?.let {
            val session = AVAudioSession.sharedInstance()
            AudioTrackFormat(
                session.sampleRate.toInt().takeIf { it > 0 } ?: 48_000,
                session.inputNumberOfChannels.toInt().coerceIn(1, 2))
        }

    /**
     * Turns and mirrors the frames as the preview shows them, for the length of a recording, so
     * its file plays upright with no orientation of its own.
     */
    fun lock(orientation: CaptureOrientation) {
        val connection = video.connectionWithMediaType(AVMediaTypeVideo) ?: return
        if (connection.isVideoOrientationSupported()) {
            connection.videoOrientation = orientation.videoOrientation
        }
        if (connection.isVideoMirroringSupported()) {
            connection.automaticallyAdjustsVideoMirroring = false
            connection.videoMirrored = orientation.mirrored
        }
    }

    /** Sends buffers to [sink] from now, or nowhere where it's null. */
    fun send(sink: SampleSink?) {
        lock.lock()
        this.sink = sink
        lock.unlock()
    }

    /** Where buffers go now. */
    private fun current(): SampleSink? {
        lock.lock()
        try {
            return sink
        } finally {
            lock.unlock()
        }
    }

    override fun close() {
        send(null)
        session.beginConfiguration()
        if (isAdded) session.removeOutput(video)
        audio?.let { session.removeOutput(it) }
        microphone?.let { session.removeInput(it) }
        session.commitConfiguration()
    }
}

/** Hands each frame to [take], which may keep it by retaining it. */
private class VideoDelegate(
    /** Takes each frame. */
    private val take: (MediaBuffer) -> Unit,
) : NSObject(), AVCaptureVideoDataOutputSampleBufferDelegateProtocol {
    override fun captureOutput(
        output: AVCaptureOutput,
        didOutputSampleBuffer: CMSampleBufferRef?,
        fromConnection: AVCaptureConnection,
    ) {
        didOutputSampleBuffer?.let { ref -> SampleBuffer.retain(ref).use(take) }
    }
}

/** Hands each run of sound to [take], which may keep it by retaining it. */
private class AudioDelegate(
    /** Takes each run of sound. */
    private val take: (MediaBuffer) -> Unit,
) : NSObject(), AVCaptureAudioDataOutputSampleBufferDelegateProtocol {
    override fun captureOutput(
        output: AVCaptureOutput,
        didOutputSampleBuffer: CMSampleBufferRef?,
        fromConnection: AVCaptureConnection,
    ) {
        didOutputSampleBuffer?.let { ref -> SampleBuffer.retain(ref).use(take) }
    }
}
