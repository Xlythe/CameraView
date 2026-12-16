package com.xlythe.camera.compose.media

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Motion photos' clips from a live camera. While it's on, it keeps the frames of the last
 * [PRE_ROLL_NANOS] the camera showed, at no more than [MAX_FPS] a second, each converted out of
 * the camera's buffer, so the camera's own pool is never held, into I420 no more than [MAX_LINES]
 * along its shorter side, which a clip never exceeds. A picture's clip is those and the frames of
 * the [POST_ROLL_NANOS] after it, recorded by [recorder] as a recording of them would be: the
 * same encoders and fallbacks, at their own capture times, with no sound.
 *
 * The frames before the shutter go to the encoder as fast as it takes them, and the rest as they
 * come, so a clip is done about [POST_ROLL_NANOS] after its picture's frame. Kept frames cost
 * memory: 12 bits a pixel, so a 1080p frame takes 3.1 MB, and the 23 kept about 71 MB, which a
 * larger camera's shrunk frames never exceed.
 */
internal class MotionClips(
    /** The media runtime. */
    private val runtime: MediaRuntime,
    /** The live camera's frames. */
    private val hub: FrameHub,
    /** Records the clips. */
    private val recorder: VideoRecorder,
) : AutoCloseable {
    /** Guards everything below, which the camera's thread and the pictures' share. */
    private val lock = Any()

    /** The camera's frames, from when it's turned on until it's off. */
    private var subscription: AutoCloseable? = null

    /** Copies of the frames kept from before now, oldest first. */
    private val kept = ArrayDeque<CameraFrame>()

    /** When the last frame kept was captured. */
    private var lastNanos = Long.MIN_VALUE

    /** How much wider and taller the frames kept are than the camera's, at most 1. */
    private var scale = 1.0 to 1.0

    /** Converts the frames kept. Only the camera's thread converts. */
    private val shrinker = FrameShrinker(runtime)

    /** The clips taking frames as they come, until each has its last. */
    private val clips = mutableListOf<ClipFeed>()

    /** Whether it keeps the camera's frames for motion photos. */
    val isOn: Boolean
        get() = synchronized(lock) { subscription != null }

    /** Keeps the camera's frames from now on, or with false lets every kept frame go. */
    fun setEnabled(enabled: Boolean) {
        synchronized(lock) {
            if (enabled == (subscription != null)) return
            if (enabled) {
                subscription = hub.subscribe(::onFrame)
                return
            }
            subscription?.close()
            subscription = null
            kept.forEach { it.close() }
            kept.clear()
            lastNanos = Long.MIN_VALUE
        }
        shrinker.close()
    }

    /**
     * Records the clip of a picture whose frame was captured at [stillNanos] into a new file at
     * [path], shaped as [geometry], in the camera's pixels, says, in [scope]: the frames kept from
     * before it and those of [POST_ROLL_NANOS] after. Returns where in the clip the still is, in
     * microseconds. Nothing is left at [path] where it fails or is cancelled.
     *
     * @throws IllegalStateException where motion photos are off, or the camera gives no frame
     */
    suspend fun record(path: String, stillNanos: Long, geometry: CaptureGeometry, scope: CoroutineScope): Long {
        val until = stillNanos + POST_ROLL_NANOS
        val (feed, shrunk) = synchronized(lock) {
            check(subscription != null) { "Motion photos are off" }
            ClipFeed(kept.map { it.retain() }, until).also { clips += it } to scale
        }
        try {
            val request = RecordingRequest(
                // The crop in the kept frames' pixels.
                geometry = geometry.copy(crop = geometry.crop?.scaled(shrunk.first, shrunk.second)),
                maxQueuedFrames = MAX_QUEUED_FRAMES,
                fromNanos = feed.firstNanos ?: stillNanos,
                untilNanos = until,
            )
            val recording = recorder.record(path, request, scope, feed)
            val result = try {
                recording.await()
            } catch (e: CancellationException) {
                recording.cancel()
                throw e
            }
            result.media.close()
            return ((stillNanos - result.startedAtNanos) / NANOS_PER_MICRO).coerceAtLeast(0)
        } catch (e: Throwable) {
            File(path).delete()
            throw e
        } finally {
            synchronized(lock) { clips -= feed }
            feed.close()
        }
    }

    /** Lets every kept frame go, as the camera closes. */
    override fun close() = setEnabled(false)

    /**
     * Keeps a smaller copy of [frame], and hands it to the clips still taking frames. A frame
     * GStreamer fails to convert is skipped. Camera's thread.
     */
    private fun onFrame(frame: CameraFrame) {
        synchronized(lock) {
            if (subscription == null || frame.captureNanos < lastNanos + MIN_GAP_NANOS) return
            lastNanos = frame.captureNanos
        }
        // Converted outside the lock, which a picture waits on to start its clip.
        val format = frame.format ?: return
        val (width, height) = keptSize(format.width, format.height)
        val sample = shrinker.shrink(frame.sample, format.width, format.height) ?: return
        val copy = CameraFrame(runtime, sample, frame.captureNanos)
        synchronized(lock) {
            if (subscription == null) {
                copy.close()
                return
            }
            scale = width.toDouble() / format.width to height.toDouble() / format.height
            for (clip in clips) clip.offer(copy.retain())
            kept.addLast(copy)
            while (kept.first().captureNanos < frame.captureNanos - PRE_ROLL_NANOS) kept.removeFirst().close()
        }
    }

    /**
     * One clip's frames, for its recording: those kept before its picture, handed on as soon as
     * the recording takes them, then each that comes until one captured at [untilNanos] or after,
     * which ends it.
     */
    private class ClipFeed(
        /** The frames kept before the picture, oldest first, which the feed now owns. */
        backlog: List<CameraFrame>,
        /** When the clip ends, on the capture clock. */
        private val untilNanos: Long,
    ) : FrameFeed, AutoCloseable {
        /** Guards everything below. */
        private val lock = Any()

        /** Frames not yet handed to the recording, oldest first. */
        private val pending = ArrayDeque(backlog)

        /** The recording, once it takes frames. */
        private var consumer: ((CameraFrame) -> Unit)? = null

        /** Whether the clip has its last frame, or is closed: it takes no more. */
        private var ended = false

        /** How many frames have come, for a recording waiting for its first. */
        private val arrived = MutableStateFlow(0L)

        /** When the clip's first frame was captured, or null before it has one. */
        @Volatile
        var firstNanos: Long? = backlog.firstOrNull()?.captureNanos
            private set

        /** Takes [frame], which it then owns. */
        fun offer(frame: CameraFrame) {
            synchronized(lock) {
                if (ended) {
                    frame.close()
                    return
                }
                // The first frame after the end goes too, so the recording knows it has them all.
                if (frame.captureNanos >= untilNanos) ended = true
                if (firstNanos == null) firstNanos = frame.captureNanos
                val to = consumer
                if (to == null) pending.addLast(frame) else frame.use(to)
            }
            arrived.value++
        }

        override suspend fun awaitNewest(timeoutMillis: Long): CameraFrame? = withTimeoutOrNull(timeoutMillis) {
            var frame: CameraFrame? = null
            while (frame == null) {
                val seen = arrived.value
                frame = synchronized(lock) { pending.firstOrNull()?.retain() }
                if (frame == null) arrived.first { it > seen }
            }
            frame
        }

        override fun subscribe(consumer: (CameraFrame) -> Unit): AutoCloseable {
            synchronized(lock) {
                while (pending.isNotEmpty()) pending.removeFirst().use(consumer)
                this.consumer = consumer
            }
            return AutoCloseable { synchronized(lock) { this.consumer = null } }
        }

        override fun close() {
            synchronized(lock) {
                ended = true
                consumer = null
                pending.forEach { it.close() }
                pending.clear()
            }
        }
    }

    internal companion object {
        /** How much of what the camera showed before a picture its clip holds. */
        const val PRE_ROLL_NANOS = 1_500_000_000L

        /** How much after it. */
        const val POST_ROLL_NANOS = 1_500_000_000L

        /** The most frames a second a clip holds, as Android's motion photos do. */
        const val MAX_FPS = 15

        /**
         * The least time between two frames kept: a fifteenth of a second, less a little for a
         * camera's uneven timing, so a 30 fps camera's every other frame is kept.
         */
        private const val MIN_GAP_NANOS = 1_000_000_000L / MAX_FPS - 5_000_000L

        /** The most frames waiting for a clip's encoder: all of a clip, with room to spare. */
        private const val MAX_QUEUED_FRAMES = 64

        /**
         * The most lines the frames kept have along their shorter side: as many as a clip keeps,
         * so shrinking a larger camera's frames loses nothing a clip of all of it would show.
         */
        const val MAX_LINES = 1080

        /** Nanoseconds in a microsecond. */
        private const val NANOS_PER_MICRO = 1_000L
    }
}

/**
 * The size, [width] x [height] or smaller in the same shape, the frames kept from a camera
 * streaming [width] x [height] have: no more than [MotionClips.MAX_LINES] along the shorter side.
 */
internal fun keptSize(width: Int, height: Int): Pair<Int, Int> {
    val shorter = minOf(width, height)
    if (shorter <= MotionClips.MAX_LINES) return width to height
    val scale = MotionClips.MAX_LINES.toDouble() / shorter
    // Even, as I420's chroma halves each side.
    fun even(side: Double) = maxOf(2, (side / 2).roundToInt() * 2)
    return even(width * scale) to even(height * scale)
}

/**
 * This region of a frame in a copy of the frame [sx] times as wide and [sy] times as tall, grown
 * out to whole pixels.
 */
internal fun CropRect.scaled(sx: Double, sy: Double): CropRect {
    if (sx == 1.0 && sy == 1.0) return this
    val newLeft = floor(left * sx).toInt()
    val newTop = floor(top * sy).toInt()
    val right = ceil((left + width) * sx).toInt()
    val bottom = ceil((top + height) * sy).toInt()
    return CropRect(newLeft, newTop, maxOf(1, right - newLeft), maxOf(1, bottom - newTop))
}

/**
 * Converts camera frames into the ones [MotionClips] keeps: I420, 12 bits a pixel to BGRA's 32,
 * at [keptSize], through a pipeline of its own, kept for frames of the same caps.
 */
internal class FrameShrinker(
    /** The media runtime. */
    private val runtime: MediaRuntime,
) : AutoCloseable {
    /** The pipeline for frames of [caps], once a frame has come. */
    private var pipeline: MediaPipeline? = null

    /** The caps of the frames [pipeline] takes. */
    private var caps: String? = null

    /** How many frames have gone into [pipeline], which their timestamps count. */
    private var pushed = 0L

    /**
     * [sample], a [width] x [height] frame, as a new I420 sample at [keptSize], which the caller
     * closes; [sample] stays the caller's. Null where GStreamer refused it or made nothing, after
     * which the next frame starts a new pipeline.
     */
    @Synchronized
    fun shrink(sample: MediaSample, width: Int, height: Int): MediaSample? {
        val pipeline = pipelineFor(sample.caps, width, height) ?: return null
        val flow = runtime.pushRestamped(pipeline, "in", sample, pushed++ * FRAME_NANOS, FRAME_NANOS)
        val shrunk = if (flow == GstConstants.FLOW_OK) pipeline.appSink("out").pull(TIMEOUT_NANOS) else null
        if (shrunk == null) close()
        return shrunk
    }

    /** The kept pipeline if it takes frames of [caps], else a new one; null where none starts. */
    private fun pipelineFor(caps: String, width: Int, height: Int): MediaPipeline? {
        pipeline?.let { if (caps == this.caps) return it }
        close()
        val (keptWidth, keptHeight) = keptSize(width, height)
        val made = runtime.pipeline(
            "appsrc name=in format=time ! videoconvert ! videoscale ! " +
                "video/x-raw,format=I420,width=$keptWidth,height=$keptHeight,pixel-aspect-ratio=1/1 ! " +
                "appsink name=out sync=false")
        made.set("in", "caps", caps)
        if (!made.play()) {
            made.close()
            return null
        }
        pipeline = made
        this.caps = caps
        pushed = 0
        return made
    }

    /** Lets the pipeline go; the next frame starts another. */
    @Synchronized
    override fun close() {
        pipeline?.close()
        pipeline = null
        caps = null
    }

    private companion object {
        /** How long a frame may take to convert. */
        const val TIMEOUT_NANOS = 5_000_000_000L

        /** The time each frame converted is stamped as lasting. */
        const val FRAME_NANOS = 33_333_333L
    }
}
