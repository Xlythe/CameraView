@file:OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreFoundation.CFRetain
import platform.CoreFoundation.CFStringRef
import platform.CoreMedia.CMGetAttachment
import platform.CoreMedia.CMSampleBufferGetImageBuffer
import platform.CoreMedia.CMSampleBufferGetPresentationTimeStamp
import platform.CoreMedia.CMSampleBufferRef
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferRetain
import platform.Foundation.CFBridgingRelease
import platform.Foundation.NSLock
import platform.Foundation.NSNumber
import platform.ImageIO.kCGImagePropertyExifDictionary
import platform.ImageIO.kCGImagePropertyExifExposureTime
import platform.ImageIO.kCGImagePropertyExifISOSpeedRatings
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.roundToLong

/**
 * A capture session's video data output, in plain calls: [AvfVideoDataOutput] is AVFoundation's
 * AVCaptureVideoDataOutput, and the tests stand a fake in its place.
 */
internal interface VideoDataOutput {
    /**
     * Adds the output to the session, its frames in Core Video's [pixelFormat] or, where that's
     * null, in the camera's own, and hands each to [frames] on a queue of the output's own. The
     * frames come as the sensor reads them, unturned and unmirrored. Tells [dropped] of each
     * frame the output drops as late, from the same queue. Says whether the session took the
     * output.
     */
    fun add(pixelFormat: UInt?, frames: (CMSampleBufferRef) -> Unit, dropped: () -> Unit): Boolean

    /**
     * Turns and mirrors the frames from now on as [orientation] says, or hands them over as the
     * sensor reads them again where it's null.
     */
    fun turn(orientation: CaptureOrientation?)

    /** Stops handing frames over, and takes the output out of the session. */
    fun remove()
}

/** Where a camera's frames come out for the preview a look draws. */
internal interface EffectFrames {
    /**
     * Starts handing [listener] the camera's frames, in the camera's own pixel format, on a queue
     * of the output's own, one at a time: a frame that comes while [listener] runs is dropped.
     * Says whether the session took the output.
     */
    fun startEffects(listener: FrameListener): Boolean

    /** Stops handing frames over, and takes the output out of the session unless it's in use. */
    fun stopEffects()
}

/**
 * The one video data output a capture session has, shared by frame analysis, a recording and the
 * preview a look draws, so each can start while the others run: a session may take only one,
 * and AVAssetWriter records from the same frames the analyzer reads and the look grades.
 *
 * The output joins the session when the first of them starts, in the analyzer's pixel format
 * where it's first and in the camera's own where the recording or the look is, and leaves after
 * the last stops. The format never changes while the output is in the session, since a recording's writer
 * takes one format for the whole file; an analyzer that asked for another converts the frames.
 *
 * Each frame goes to the recording first, on the output's queue, and then to the analyzer on
 * [analysisQueue] and the look on [effectsQueue], where a frame that comes while either is still at
 * the last is dropped for it: neither holds up the recording or the other. While a recording has
 * turned and mirrored the frames as its preview shows them, each frame tells them so.
 */
internal class SharedVideoOutput(
    /** The session's output. */
    private val output: VideoDataOutput,
    /** Where the analyzer is handed each frame, one at a time. */
    private val analysisQueue: SerialQueue,
    /** Where the look is handed each frame, one at a time. */
    private val effectsQueue: SerialQueue = dispatchQueue("camera.effects"),
) : FrameOutput, EffectFrames {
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

    /** Takes the frames for the preview a look draws, while one does. */
    private var look: FrameListener? = null

    /** How the recording has turned and mirrored the frames, or null while they're unturned. */
    private var turnedTo: CaptureOrientation? = null

    /** Whether the analyzer has a frame now, so the next is dropped. */
    private val analyzing = AtomicBoolean(false)

    /**
     * How many frames the camera has captured since the output joined the session, the ones it
     * dropped as late included, which numbers the next.
     */
    private val captured = AtomicLong(0)

    /** Whether the look has a frame now, so the next is dropped. */
    private val grading = AtomicBoolean(false)

    override fun start(pixelFormat: UInt, listener: FrameListener): Boolean = changes {
        if (!join(pixelFormat)) return@changes false
        locked { analysis = listener }
        true
    }

    override fun stop() = changes {
        locked { analysis = null }
        leaveIfUnused()
    }

    override fun startEffects(listener: FrameListener): Boolean = changes {
        if (!join(null)) return@changes false
        locked { look = listener }
        true
    }

    override fun stopEffects() = changes {
        locked { look = null }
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
            look = null
            turnedTo = null
        }
        if (added) output.remove()
        added = false
    }

    /** Adds the output to the session, in [pixelFormat], unless it's there already. */
    private fun join(pixelFormat: UInt?): Boolean {
        if (added) return true
        added = output.add(pixelFormat, ::onFrame) { captured.addAndFetch(1) }
        return added
    }

    /** Takes the output out of the session once no analyzer, recording or look uses it. */
    private fun leaveIfUnused() {
        val unused = locked { analysis == null && recording == null && look == null }
        if (!unused || !added) return
        output.remove()
        added = false
    }

    /** Hands [sample] to the recording, and to the analyzer and the look unless they're busy. */
    private fun onFrame(sample: CMSampleBufferRef) {
        val sequence = captured.fetchAndAdd(1)
        var take: ((MediaBuffer) -> Unit)? = null
        var analyzer: FrameListener? = null
        var grader: FrameListener? = null
        var turned: CaptureOrientation? = null
        locked {
            take = recording
            analyzer = analysis
            grader = look
            turned = turnedTo
        }
        take?.let { SampleBuffer.retain(sample).use(it) }
        analyzer?.let {
            hand(sample, it, turned, analyzing, analysisQueue, sequence, details = true) {
                analysis
            }
        }
        grader?.let { hand(sample, it, turned, grading, effectsQueue, sequence) { look } }
    }

    /**
     * Hands [sample]'s pixels to [listener] on [queue], unless [busy] says it still has the last,
     * and only while [current] still names it: not to one that has stopped since, whose stop has
     * returned. The frame is the camera's [sequence]th, and with [details], says what the
     * sample's Exif says of its exposure.
     */
    private fun hand(
        sample: CMSampleBufferRef,
        listener: FrameListener,
        turned: CaptureOrientation?,
        busy: AtomicBoolean,
        queue: SerialQueue,
        sequence: Long,
        details: Boolean = false,
        current: () -> FrameListener?,
    ) {
        if (!busy.compareAndSet(false, true)) return
        val pixels = CMSampleBufferGetImageBuffer(sample)
        if (pixels == null) {
            busy.store(false)
            return
        }
        val timestamp = nanosOf(CMSampleBufferGetPresentationTimeStamp(sample))
        val noted =
            if (details) frameDetailsOf(sample, sequence) else FrameDetails(sequence = sequence)
        CVPixelBufferRetain(pixels)
        queue.async {
            try {
                if (locked(current) === listener) {
                    listener.onFrame(pixels, timestamp, turned, noted)
                }
            } finally {
                CVPixelBufferRelease(pixels)
                busy.store(false)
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

/**
 * What [sample]'s Exif attachment says of how it was exposed, as AVFoundation attaches one to
 * each camera frame, for the camera's [sequence]th frame. iOS gives its lens position in no unit,
 * so no focus distance.
 */
internal fun frameDetailsOf(sample: CMSampleBufferRef, sequence: Long): FrameDetails {
    val attached = CMGetAttachment(sample, kCGImagePropertyExifDictionary, null)
    val exif = attached?.let { CFBridgingRelease(CFRetain(it)) } as? Map<*, *>
    val seconds = (exif?.get(keyOf(kCGImagePropertyExifExposureTime)) as? NSNumber)?.doubleValue
    val iso = (exif?.get(keyOf(kCGImagePropertyExifISOSpeedRatings)) as? List<*>)
        ?.firstOrNull() as? NSNumber
    return FrameDetails(
        exposureTimeNanos = seconds?.takeIf { it > 0 }?.let { (it * 1e9).roundToLong() },
        iso = iso?.intValue?.takeIf { it > 0 },
        sequence = sequence,
    )
}

/** An Image I/O property key as the bridged dictionary's keys are: a Foundation string. */
private fun keyOf(key: CFStringRef?): Any? = key?.let { CFBridgingRelease(CFRetain(it)) }
