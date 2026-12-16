package com.xlythe.camera.compose.media

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One frame from a live camera pipeline, and the system clock time it was captured at. It holds a
 * reference to the frame's buffer, which [close] lets go of; [retain] takes another, without
 * copying a pixel.
 */
internal class CameraFrame(
    /** The runtime the frame came from. */
    val runtime: MediaRuntime,
    /** The frame and its caps. */
    val sample: MediaSample,
    /**
     * When the frame was captured, on the system clock every capture pipeline runs on (see
     * [useSystemClock]), so that it lines up with sound captured at the same moment.
     */
    val captureNanos: Long,
) : AutoCloseable {
    /** What the frame is, or null where its caps aren't raw video. */
    val format: VideoFormat? by lazy { VideoFormat.parse(sample.caps) }

    /** Another reference to this frame, which the caller closes. */
    fun retain(): CameraFrame = CameraFrame(runtime, runtime.retain(sample), captureNanos)

    /** Lets go of the frame. Closing again does nothing. */
    override fun close() = sample.close()
}

/** Where a recording takes the frames it records from: a live camera, or a motion photo's clip. */
internal interface FrameFeed {
    /**
     * The newest frame, waiting up to [timeoutMillis] for one where none has come yet, retained
     * for the caller to close. Null when none comes in time.
     */
    suspend fun awaitNewest(timeoutMillis: Long): CameraFrame?

    /**
     * Hands [consumer] every frame from now on, in the order captured, until the returned handle
     * is closed. A frame is the consumer's only while it runs: it retains one to keep it.
     */
    fun subscribe(consumer: (CameraFrame) -> Unit): AutoCloseable
}

/**
 * Where a live camera pipeline hands each frame it shows, and where captures take frames from: a
 * picture takes the newest, and a recording each one from its start to its end. The pipeline
 * calls [deliver] from its own thread, one frame at a time, and [clear] once its camera closes.
 *
 * The pipeline runs on the system clock ([useSystemClock]), so a frame's capture time is the
 * pipeline's base time plus the frame's timestamp, on the same time base as the microphone's.
 */
internal class FrameHub(
    /** The runtime the frames come from. */
    private val runtime: MediaRuntime,
) : FrameFeed {
    /** Guards [newest]. */
    private val lock = Any()

    /** A reference to the newest frame, which the next one or [clear] lets go of. */
    private var newest: CameraFrame? = null

    /** Whether the camera has closed, after which no frame is kept. Guarded by [lock]. */
    private var cleared = false

    /** What takes every frame: a recording, while it runs. */
    private val consumers = CopyOnWriteArrayList<(CameraFrame) -> Unit>()

    /** How many frames have come since the hub was made, for a capture that waits for one. */
    private val delivered = MutableStateFlow(0L)

    /** Hands the hub [sample], a frame [pipeline] just produced, which stays the caller's. */
    fun deliver(pipeline: MediaPipeline, sample: MediaSample) {
        val pts = runtime.ptsOf(sample)
        val capture = if (pts == GstConstants.CLOCK_TIME_NONE) {
            runtime.clockNanos()
        } else {
            runtime.baseTime(pipeline) + pts
        }
        deliver(sample, capture)
    }

    /** Hands the hub [sample], captured at [captureNanos], which stays the caller's. */
    fun deliver(sample: MediaSample, captureNanos: Long) {
        val frame = CameraFrame(runtime, runtime.retain(sample), captureNanos)
        try {
            val kept = frame.retain()
            // The camera closes its captures before its stream, whose frames go on coming for a
            // moment: one kept then would hold its buffer, and the buffer's pool, for good.
            synchronized(lock) { if (cleared) kept else newest.also { newest = kept } }?.close()
            consumers.forEach { it(frame) }
        } finally {
            frame.close()
        }
        delivered.value++
    }

    /** The newest frame, retained for the caller to close, or null when none has come. */
    fun newest(): CameraFrame? = synchronized(lock) { newest?.retain() }

    /**
     * The newest frame, waiting up to [timeoutMillis] for one where none has come yet, as just
     * after the camera opens. Null when none comes in time.
     */
    override suspend fun awaitNewest(timeoutMillis: Long): CameraFrame? = awaitNewer(Long.MIN_VALUE, timeoutMillis)

    /**
     * The newest frame if it was captured after [afterNanos], or else the next to come, waiting up
     * to [timeoutMillis]; so successive pictures, as a burst's, are each of a different frame.
     * Null when none comes in time.
     */
    suspend fun awaitNewer(afterNanos: Long, timeoutMillis: Long): CameraFrame? =
        withTimeoutOrNull(timeoutMillis) {
            var frame: CameraFrame? = null
            while (frame == null) {
                val seen = delivered.value
                frame = newer(afterNanos)
                if (frame == null) delivered.first { it > seen }
            }
            frame
        }

    /** The newest frame, retained for the caller to close, if it was captured after [afterNanos]. */
    private fun newer(afterNanos: Long): CameraFrame? = synchronized(lock) {
        newest?.takeIf { it.captureNanos > afterNanos }?.retain()
    }

    /**
     * Hands [consumer] every frame from now on, on the pipeline's thread, until the returned
     * handle is closed. A frame is the consumer's only while it runs: it retains one to keep it.
     */
    override fun subscribe(consumer: (CameraFrame) -> Unit): AutoCloseable {
        consumers += consumer
        return AutoCloseable { consumers -= consumer }
    }

    /**
     * Lets go of the newest frame, as the camera closes, so nothing captures a camera that's gone,
     * and keeps none of the frames that still come.
     */
    fun clear() {
        synchronized(lock) {
            cleared = true
            newest.also { newest = null }
        }?.close()
    }
}
