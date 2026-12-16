package com.xlythe.camera.compose.media

import com.sun.jna.Memory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Motion photos' clips from a live camera. While it's on, it keeps the frames of the last
 * [PRE_ROLL_NANOS] the camera showed, at no more than [MAX_FPS] a second, each copied out of the
 * camera's buffer so the camera's own pool is never held. A picture's clip is those and the
 * frames of the [POST_ROLL_NANOS] after it, recorded by [recorder] as a recording of them would
 * be: the same encoders and fallbacks, at their own capture times, with no sound.
 *
 * The frames before the shutter go to the encoder as fast as it takes them, and the rest as they
 * come, so a clip is done about [POST_ROLL_NANOS] after its picture's frame. Kept frames cost
 * memory: a 1080p camera's BGRA frames take about 8 MB each, so about 200 MB.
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
    }

    /**
     * Records the clip of a picture whose frame was captured at [stillNanos] into a new file at
     * [path], shaped as [geometry] says, in [scope]: the frames kept from before it and those of
     * [POST_ROLL_NANOS] after. Returns where in the clip the still is, in microseconds. Nothing is
     * left at [path] where it fails or is cancelled.
     *
     * @throws IllegalStateException where motion photos are off, or the camera gives no frame
     */
    suspend fun record(path: String, stillNanos: Long, geometry: CaptureGeometry, scope: CoroutineScope): Long {
        val until = stillNanos + POST_ROLL_NANOS
        val feed = synchronized(lock) {
            check(subscription != null) { "Motion photos are off" }
            ClipFeed(kept.map { it.retain() }, until).also { clips += it }
        }
        try {
            val request = RecordingRequest(
                geometry = geometry,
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

    /** Keeps a copy of [frame], and hands it to the clips still taking frames. Camera's thread. */
    private fun onFrame(frame: CameraFrame) {
        synchronized(lock) {
            if (subscription == null || frame.captureNanos < lastNanos + MIN_GAP_NANOS) return
            lastNanos = frame.captureNanos
            val copy = CameraFrame(runtime, runtime.copied(frame.sample), frame.captureNanos)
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

        /** Nanoseconds in a microsecond. */
        private const val NANOS_PER_MICRO = 1_000L
    }
}

/**
 * A new sample of [sample]'s frame in a buffer of its own, with its caps, segment and timestamps,
 * which the caller closes; [sample] stays the caller's.
 */
internal fun MediaRuntime.copied(sample: MediaSample): MediaSample =
    sample.read { data, length ->
        val original = gst.gst_sample_get_buffer(sample.checkOpen())
            ?: throw IllegalStateException("The sample has no buffer")
        val buffer = gst.gst_buffer_new_allocate(null, length, null)
            ?: throw OutOfMemoryError("GStreamer couldn't allocate $length bytes")
        try {
            val info = Memory(GstConstants.MAP_INFO_SIZE)
            check(gst.gst_buffer_map(buffer, info, GstConstants.MAP_WRITE)) { "GStreamer couldn't map a new buffer" }
            try {
                info.getPointer(GstConstants.MAP_INFO_DATA_OFFSET).getByteBuffer(0, length)
                    .put(data.getByteBuffer(0, length))
            } finally {
                gst.gst_buffer_unmap(buffer, info)
            }
            for (offset in listOf(
                GstConstants.BUFFER_PTS_OFFSET, GstConstants.BUFFER_DTS_OFFSET, GstConstants.BUFFER_DURATION_OFFSET,
            )) {
                buffer.setLong(offset, original.getLong(offset))
            }
            val made = capture.gst.gst_sample_new(
                buffer, gst.gst_sample_get_caps(sample.checkOpen()),
                capture.gst.gst_sample_get_segment(sample.checkOpen()), null)
                ?: throw OutOfMemoryError("GStreamer couldn't make a sample")
            MediaSample(this, made)
        } finally {
            // The new sample holds its own reference.
            gst.gst_mini_object_unref(buffer)
        }
    }
