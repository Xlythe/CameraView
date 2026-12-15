package com.xlythe.camera.compose.media

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.xlythe.camera.compose.MediaException
import com.xlythe.camera.compose.MediaFailure
import com.xlythe.camera.compose.VideoEvent
import com.xlythe.camera.compose.VideoPlayer
import com.xlythe.camera.compose.desktop.FrameConverter
import com.xlythe.camera.compose.desktop.FrameQueue
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A video file played by GStreamer's playbin: its sound to [audioSink], and its frames, turned as
 * the file says and converted to BGRA, into an appsink that hands each over as the clock reaches
 * it, to be drawn by Skia. It opens on a thread of its own, prerolls on its first frame, and then
 * says it's ready; commands that come before then wait for it.
 */
internal class DesktopVideoPlayer(
    /** The file. */
    private val path: String,
    /** Where the sound goes, in launch syntax. */
    private val audioSink: String,
    /** The runtime, loaded on first use. */
    private val runtime: () -> MediaRuntime,
    /** Hears what the video says of itself, from any thread. */
    private val events: (VideoEvent) -> Unit,
) : VideoPlayer {
    /** The frames, newest first, for the draw to take. */
    internal val frames = FrameQueue()

    /** Guards the fields below, which the main thread and the player's threads share. */
    private val lock = Any()

    /** The runtime, once it's loaded. Guarded by [lock]. */
    private var gst: MediaRuntime? = null

    /** The pipeline, once it has prerolled, until it's closed. Guarded by [lock]. */
    private var pipeline: MediaPipeline? = null

    /** Whether it's to play: set by the commands, and applied once it has prerolled. */
    @Volatile
    private var playing = false

    /** Where it's to show once it has prerolled, asked for before then, in nanoseconds. */
    @Volatile
    private var pendingSeekNanos: Long? = null

    /** Whether [close] has run, which every thread stops for. Guarded by [lock] for writes. */
    @Volatile
    private var closed = false

    /** The thread that watches the pipeline's bus for its end and its errors, once it's open. */
    @Volatile
    private var watcher: Thread? = null

    /** Where it last was, or was sent: what [position] reads before playback can say. */
    @Volatile
    private var lastPositionNanos = 0L

    /** Its length, once known. */
    @Volatile
    private var durationNanos: Long? = null

    /** Whether it plays again from the start at its end; read by the bus's thread. */
    @Volatile
    override var looping: Boolean = false

    /** How loud it plays, which playbin takes once it's open. */
    @Volatile
    override var volume: Float = 1f
        set(value) {
            field = value
            withPipeline { _, pipeline -> applyVolume(pipeline) }
        }

    /** The thread that opens the pipeline, then hands its frames to [frames]. Started last. */
    private val pump = thread(name = "video-frames", isDaemon = true) { run() }

    override fun play() {
        playing = true
        withPipeline { gst, pipeline ->
            gst.gst.gst_element_set_state(pipeline.checkOpen(), GstConstants.STATE_PLAYING)
        }
    }

    override fun pause() {
        playing = false
        withPipeline { gst, pipeline ->
            gst.gst.gst_element_set_state(pipeline.checkOpen(), PlaybackConstants.STATE_PAUSED)
        }
    }

    override fun seekTo(position: Duration) {
        val nanos = position.inWholeNanoseconds.coerceAtLeast(0)
        lastPositionNanos = nanos
        val ran = withPipeline { gst, pipeline -> gst.seek(pipeline, clampToLastFrame(nanos)) }
        if (ran == null) pendingSeekNanos = nanos
    }

    /** Where it is, as the pipeline says, else where it last was or was sent. */
    override val position: Duration
        get() {
            val nanos = withPipeline { gst, pipeline -> gst.positionNanos(pipeline) }
            if (nanos != null) lastPositionNanos = nanos
            return lastPositionNanos.nanoseconds
        }

    @Composable
    override fun Content(placement: IntRect?, modifier: Modifier) {
        Spacer(
            modifier.drawBehind {
                // Read, so that each new frame draws again.
                frames.version.intValue
                val place = placement ?: return@drawBehind
                val frame = frames.current() ?: return@drawBehind
                val image = frame.image
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawImageRect(
                        image,
                        Rect.makeWH(image.width.toFloat(), image.height.toFloat()),
                        Rect.makeXYWH(
                            place.left.toFloat(), place.top.toFloat(),
                            place.width.toFloat(), place.height.toFloat()),
                        SamplingMode.LINEAR,
                        null,
                        true,
                    )
                }
            },
        )
    }

    /**
     * Closes it on an I/O thread: stopping a pipeline waits for its threads, and a hardware
     * decoder's teardown can take a quarter of a second.
     */
    override suspend fun release() {
        withContext(Dispatchers.IO) { close() }
    }

    override fun close() {
        // Still opening, the pump closes what it opened once it sees this; open, the threads
        // stop within a pull, and the pipeline closes once they have.
        val open = synchronized(lock) {
            closed = true
            pipeline.also { pipeline = null }
        }
        if (open != null) {
            if (Thread.currentThread() !== pump) pump.join()
            watcher?.let { if (Thread.currentThread() !== it) it.join() }
            open.close()
        }
        frames.close()
    }

    /** Runs [block] on the pipeline once it has prerolled, or returns null before then or after. */
    private fun <T> withPipeline(block: (MediaRuntime, MediaPipeline) -> T): T? = synchronized(lock) {
        val gst = gst ?: return null
        val pipeline = pipeline?.takeUnless { closed || it.isClosed } ?: return null
        block(gst, pipeline)
    }

    /** Opens the pipeline, says it's ready, and then hands frames over until it's closed. */
    private fun run() {
        val opened = try {
            open()
        } catch (e: MediaException) {
            events(VideoEvent.Failed(e.failure))
            return
        } catch (e: Exception) {
            // A pipeline GStreamer couldn't build or read from.
            events(VideoEvent.Failed(MediaFailure.IoError))
            return
        } ?: return
        val (gst, ready) = opened
        events(ready)
        while (!closed) {
            val pipeline = synchronized(lock) { pipeline } ?: return
            try {
                // A preroll after a seek while paused, and frames as the clock reaches them.
                gst.prerollSample(pipeline, DesktopMedia.FRAMES_NAME, 0)?.let(::show)
                pipeline.appSink(DesktopMedia.FRAMES_NAME).pull(PULL_NANOS)?.let(::show)
            } catch (e: IllegalStateException) {
                // Closed while pulling.
                return
            }
        }
    }

    /** Hands [sample]'s frame to the draw, and releases the sample. */
    private fun show(sample: MediaSample) {
        sample.use { frames.offer(it.toImage()) }
    }

    /**
     * Builds the pipeline and prerolls it on its first frame, then applies what was asked
     * meanwhile. Returns the runtime and what to say once the first frame is up, or null where
     * it was closed first.
     */
    private fun open(): Pair<MediaRuntime, VideoEvent.Ready>? {
        if (!File(path).isFile) throw MediaException(MediaFailure.NotFound)
        val gst = try {
            runtime()
        } catch (e: MediaRuntimeException) {
            throw MediaException(MediaFailure.NotImplemented, e)
        }
        val sink = "videoflip video-direction=auto ! ${FrameConverter.best(gst).description} ! " +
            "appsink name=${DesktopMedia.FRAMES_NAME} max-buffers=2 enable-last-sample=false"
        val pipeline = gst.pipeline("playbin video-sink=\"$sink\" audio-sink=\"$audioSink\"")
        try {
            pipeline.setOwn("uri", File(path).toURI().toString())
            if (!gst.preroll(pipeline, OPEN_TIMEOUT_NANOS)) {
                val end = pipeline.awaitEnd(0)
                throw MediaException(if (end is PipelineEnd.Failed) failureOf(end) else MediaFailure.IoError)
            }
            val first = gst.prerollSample(pipeline, DesktopMedia.FRAMES_NAME, OPEN_TIMEOUT_NANOS)
                ?: throw MediaException(MediaFailure.IoError)
            val size = first.use {
                val frame = it.toImage()
                // Read first: the queue owns the frame once offered, and closes it at once if
                // the player was closed meanwhile.
                IntSize(frame.image.width, frame.image.height).also { frames.offer(frame) }
            }
            val duration = gst.durationNanos(pipeline) ?: 0L
            durationNanos = duration
            synchronized(lock) {
                if (closed) {
                    pipeline.close()
                    return null
                }
                this.gst = gst
                this.pipeline = pipeline
                applyVolume(pipeline)
                pendingSeekNanos?.let { gst.seek(pipeline, clampToLastFrame(it)) }
                pendingSeekNanos = null
                if (playing) gst.gst.gst_element_set_state(pipeline.checkOpen(), GstConstants.STATE_PLAYING)
            }
            watcher = thread(name = "video-bus", isDaemon = true) { watch(gst, pipeline) }
            return gst to VideoEvent.Ready(duration.nanoseconds, size)
        } catch (e: Throwable) {
            pipeline.close()
            throw e
        }
    }

    /** Watches [pipeline]'s bus: at its end, plays it again or says it ended; says it failed. */
    private fun watch(gst: MediaRuntime, pipeline: MediaPipeline) {
        while (!closed) {
            val end = try {
                pipeline.awaitEnd(PULL_NANOS)
            } catch (e: IllegalStateException) {
                return
            }
            when (end) {
                PipelineEnd.TimedOut -> Unit
                PipelineEnd.EndOfStream -> {
                    if (looping) {
                        withPipeline { _, open -> gst.seek(open, 0) }
                    } else {
                        // Paused on its last frame, so a seek from here shows a frame rather
                        // than playing on.
                        playing = false
                        withPipeline { _, open ->
                            gst.gst.gst_element_set_state(open.checkOpen(), PlaybackConstants.STATE_PAUSED)
                        }
                        durationNanos?.let { lastPositionNanos = it }
                        events(VideoEvent.Ended)
                    }
                }
                is PipelineEnd.Failed -> {
                    events(VideoEvent.Failed(failureOf(end)))
                    return
                }
            }
        }
    }

    /** Sets playbin's volume, which is linear, 1 as recorded. */
    private fun applyVolume(pipeline: MediaPipeline) {
        pipeline.setOwn("volume", String.format(Locale.ROOT, "%.4f", volume.coerceIn(0f, 1f)))
    }

    /** [nanos], moved back onto the last frame where it's at or past the end. */
    private fun clampToLastFrame(nanos: Long): Long {
        val duration = durationNanos ?: return nanos
        return minOf(nanos, maxOf(0, duration - LAST_FRAME_MARGIN_NANOS))
    }

    private companion object {
        /** How long a pull or a bus read waits before checking whether to stop. */
        const val PULL_NANOS = 20_000_000L

        /** How long opening may take. */
        const val OPEN_TIMEOUT_NANOS = 10_000_000_000L

        /** How far before the end a seek past it lands, to show the last frame. */
        const val LAST_FRAME_MARGIN_NANOS = 1_000_000L
    }
}
