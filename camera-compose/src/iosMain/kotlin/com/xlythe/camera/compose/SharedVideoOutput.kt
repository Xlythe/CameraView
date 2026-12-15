@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreMedia.CMSampleBufferGetImageBuffer
import platform.CoreMedia.CMSampleBufferGetPresentationTimeStamp
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferRetain
import platform.Foundation.NSLock
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A capture session's video data output, in plain calls: [AvfVideoDataOutput] is AVFoundation's
 * AVCaptureVideoDataOutput, and the tests stand a fake in its place.
 */
internal interface VideoDataOutput {
    /**
     * Adds the output to the session, its frames in Core Video's [pixelFormat] or, where that's
     * null, in the camera's own, and hands each to [frames] on a queue of the output's own. The
     * frames come as the sensor reads them, unturned and unmirrored. Says whether the session
     * took the output.
     */
    fun add(pixelFormat: UInt?, frames: (CMSampleBufferRef) -> Unit): Boolean

    /**
     * Turns and mirrors the frames from now on as [orientation] says, or hands them over as the
     * sensor reads them again where it's null.
     */
    fun turn(orientation: CaptureOrientation?)

    /** Stops handing frames over, and takes the output out of the session. */
    fun remove()
}

/**
 * The one video data output a capture session has, shared by frame analysis and a recording, so
 * either can start while the other runs: a session may take only one, and AVAssetWriter records
 * from the same frames the analyzer reads.
 *
 * The output joins the session when the first of the two starts, in the analyzer's pixel format
 * where it's first and in the camera's own where the recording is, and leaves after the last
 * stops. The format never changes while the output is in the session, since a recording's writer
 * takes one format for the whole file; an analyzer that asked for another converts the frames.
 *
 * Each frame goes to the recording first, on the output's queue, and then to the analyzer on
 * [analysisQueue], where a frame that comes while the analyzer runs is dropped: a slow analyzer
 * never holds up the recording. While a recording has turned and mirrored the frames as its
 * preview shows them, each frame tells the analyzer so.
 */
internal class SharedVideoOutput(
    /** The session's output. */
    private val output: VideoDataOutput,
    /** Where the analyzer is handed each frame, one at a time. */
    private val analysisQueue: SerialQueue,
) : FrameOutput {
    /**
     * Serializes adding, turning and removing the output. Never held while a frame is handed
     * over, so a session waiting on its frames' queue as it changes can't wait on this.
     */
    private val changing = NSLock()

    /** Guards the fields below, which every frame reads. */
    private val lock = NSLock()

    /** Whether the output is in the session. */
    private var added = false

    /** Takes the frames for analysis, while an analysis runs. */
    private var analysis: FrameListener? = null

    /** Takes the frames for a recording, while one runs. */
    private var recording: ((MediaBuffer) -> Unit)? = null

    /** How the recording has turned and mirrored the frames, or null while they're unturned. */
    private var turnedTo: CaptureOrientation? = null

    /** Whether the analyzer has a frame now, so the next is dropped. */
    private val analyzing = AtomicBoolean(false)

    override fun start(pixelFormat: UInt, listener: FrameListener): Boolean = changes {
        if (!join(pixelFormat)) return@changes false
        locked { analysis = listener }
        true
    }

    override fun stop() = changes {
        locked { analysis = null }
        leaveIfUnused()
    }

    /**
     * Starts handing a recording each frame through [take], on the output's queue. Says whether
     * the session took the output.
     */
    fun startRecording(take: (MediaBuffer) -> Unit): Boolean = changes {
        if (!join(null)) return@changes false
        locked { recording = take }
        true
    }

    /** Turns and mirrors the frames as [orientation] says, for the rest of the recording. */
    fun lock(orientation: CaptureOrientation) = changes {
        if (!added) return@changes
        output.turn(orientation)
        locked { turnedTo = orientation }
    }

    /** Stops handing the recording frames, and gives the analyzer unturned frames again. */
    fun stopRecording() = changes {
        val turned = locked {
            recording = null
            turnedTo.also { turnedTo = null }
        }
        if (turned != null && added) output.turn(null)
        leaveIfUnused()
    }

    /** Takes the output out of the session, whatever still uses it, as the camera closes. */
    fun close() = changes {
        locked {
            analysis = null
            recording = null
            turnedTo = null
        }
        if (added) output.remove()
        added = false
    }

    /** Adds the output to the session, in [pixelFormat], unless it's there already. */
    private fun join(pixelFormat: UInt?): Boolean {
        if (added) return true
        added = output.add(pixelFormat, ::onFrame)
        return added
    }

    /** Takes the output out of the session once neither the analyzer nor a recording uses it. */
    private fun leaveIfUnused() {
        val unused = locked { analysis == null && recording == null }
        if (!unused || !added) return
        output.remove()
        added = false
    }

    /** Hands [sample] to the recording, and to the analyzer unless it's still busy. */
    private fun onFrame(sample: CMSampleBufferRef) {
        var take: ((MediaBuffer) -> Unit)? = null
        var listener: FrameListener? = null
        var turned: CaptureOrientation? = null
        locked {
            take = recording
            listener = analysis
            turned = turnedTo
        }
        take?.let { SampleBuffer.retain(sample).use(it) }
        val analyzer = listener ?: return
        if (!analyzing.compareAndSet(false, true)) return
        val pixels = CMSampleBufferGetImageBuffer(sample)
        if (pixels == null) {
            analyzing.store(false)
            return
        }
        val timestamp = nanosOf(CMSampleBufferGetPresentationTimeStamp(sample))
        CVPixelBufferRetain(pixels)
        analysisQueue.async {
            try {
                // Not to an analyzer that has stopped since: its stop has returned.
                if (locked { analysis } === analyzer) analyzer.onFrame(pixels, timestamp, turned)
            } finally {
                CVPixelBufferRelease(pixels)
                analyzing.store(false)
            }
        }
    }

    private inline fun <T> changes(block: () -> T): T {
        changing.lock()
        try {
            return block()
        } finally {
            changing.unlock()
        }
    }

    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }
}
