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
 * it, or as a paused seek lands, to be drawn by Skia. It opens on a thread of its own, prerolls on
 * its first frame, and then says it's ready; commands that come before then wait for it.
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

    /** The paused seek whose frame hasn't come yet; cleared by the next frame or by [play]. */
    @Volatile
    private var landing: Landing? = null

    /** Whether the pipeline is starting over, so that the frame it prerolls on isn't shown. */
    @Volatile
    private var restarting = false

    /** Whether [close] has run, which every thread stops for. Guarded by [lock] for writes. */
    @Volatile
    private var closed = false

    /** The thread that watches the pipeline's bus for its end and its errors, once it's open. */
    @Volatile
    private var watcher: Thread? = null

    /** The appsink's callbacks, which hand its frames to [frames]; held until the pipeline closes. */
    @Volatile
    private var callbacks: AppSinkCallbacks? = null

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

    /** The thread that opens the pipeline and says it's ready. Started last. */
    private val pump = thread(name = "video-open", isDaemon = true) { run() }

    override fun play() {
        playing = true
        landing = null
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
        val ran = withPipeline { gst, pipeline -> seek(gst, pipeline, nanos, attempt = 0) }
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
            // Stopped, the pipeline calls back no more.
            open.close()
            callbacks = null
        }
        frames.close()
    }

    /** Runs [block] on the pipeline once it has prerolled, or returns null before then or after. */
    private fun <T> withPipeline(block: (MediaRuntime, MediaPipeline) -> T): T? = synchronized(lock) {
        val gst = gst ?: return null
        val pipeline = pipeline?.takeUnless { closed || it.isClosed } ?: return null
        block(gst, pipeline)
    }

    /** Opens the pipeline and says it's ready; the appsink hands its frames over from then on. */
    private fun run() {
        val ready = try {
            open()
        } catch (e: MediaException) {
            events(VideoEvent.Failed(e.failure))
            return
        } catch (e: Exception) {
            // A pipeline GStreamer couldn't build or read from.
            events(VideoEvent.Failed(MediaFailure.IoError))
            return
        } ?: return
        events(ready)
    }

    /** Hands [sample]'s frame to the draw, unless it's the one a restart prerolls on. */
    private fun show(sample: MediaSample) {
        if (restarting) return
        landing = null
        frames.offer(sample.toImage())
    }

    /**
     * Seeks [pipeline] to [nanos], or to the last frame where that's past the end, and, paused,
     * waits for its frame. [attempt] counts the tries [recoverPausedSeek] made before this one.
     */
    private fun seek(gst: MediaRuntime, pipeline: MediaPipeline, nanos: Long, attempt: Int): Boolean {
        val target = clampToLastFrame(nanos)
        landing = if (playing) null else Landing(target, attempt, System.nanoTime())
        return gst.seek(pipeline, target)
    }

    /**
     * Recovers a paused seek that GStreamer's VideoToolbox decoder left without its frame (#785).
     * As that decoder drains at the end of a stream, it can stop its output with the seek's
     * frames still queued. Where the sink then prerolled on the end of the stream, the pipeline
     * settles with the old frame up, and seeking again brings the frame. Where the decoder failed
     * the stream instead, which leaves the pipeline's state failed, seeking again can bring the
     * wrong frame, so the pipeline starts over from READY, with a new decoder, and then seeks.
     * [failed] says the decoder's error was read off the bus. A seek gets [MAX_RECOVERIES] tries,
     * and none after a restart that didn't preroll. Returns whether it tried.
     */
    private fun recoverPausedSeek(gst: MediaRuntime, failed: Boolean): Boolean {
        val pending = landing?.takeIf { it.attempt < MAX_RECOVERIES } ?: return false
        if (!failed && System.nanoTime() - pending.madeAt < SETTLE_NANOS) return false
        return withPipeline { _, open ->
            val state = if (failed) GstConstants.STATE_CHANGE_FAILURE else gst.stateChange(open)
            // Read after the state, as a frame lands before its preroll completes.
            if (landing !== pending) return@withPipeline false
            when (state) {
                PlaybackConstants.STATE_CHANGE_SUCCESS, PlaybackConstants.STATE_CHANGE_NO_PREROLL -> {
                    seek(gst, open, pending.nanos, pending.attempt + 1)
                    true
                }
                GstConstants.STATE_CHANGE_FAILURE -> {
                    // Whatever the failed stream left on the bus belongs to it, not to the restart.
                    while (open.awaitEnd(0) !is PipelineEnd.TimedOut) Unit
                    restarting = true
                    val restarted = try {
                        gst.restart(open, OPEN_TIMEOUT_NANOS)
                    } finally {
                        restarting = false
                    }
                    if (restarted) {
                        seek(gst, open, pending.nanos, pending.attempt + 1)
                    } else {
                        // Left as it stands; an error the restart posted, the watcher reports.
                        landing = null
                    }
                    restarted
                }
                else -> false
            }
        } == true
    }

    /**
     * Builds the pipeline and prerolls it on its first frame, then applies what was asked
     * meanwhile. Returns what to say once the first frame is up, or null where it was closed
     * first.
     */
    private fun open(): VideoEvent.Ready? {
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
            // Each frame after the first, a seek's preroll as much as playback's, from here on.
            callbacks = gst.handFrames(pipeline.element(DesktopMedia.FRAMES_NAME), ::show)
            synchronized(lock) {
                if (closed) {
                    pipeline.close()
                    callbacks = null
                    return null
                }
                this.gst = gst
                this.pipeline = pipeline
                applyVolume(pipeline)
                pendingSeekNanos?.let { seek(gst, pipeline, it, attempt = 0) }
                pendingSeekNanos = null
                if (playing) gst.gst.gst_element_set_state(pipeline.checkOpen(), GstConstants.STATE_PLAYING)
            }
            watcher = thread(name = "video-bus", isDaemon = true) { watch(gst, pipeline) }
            return VideoEvent.Ready(duration.nanoseconds, size)
        } catch (e: Throwable) {
            pipeline.close()
            callbacks = null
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
                PipelineEnd.TimedOut -> recoverPausedSeek(gst, failed = false)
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
                    if (NO_FRAMES_DECODED in end.message && recoverPausedSeek(gst, failed = true)) continue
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

    /** A paused seek to [nanos], made at [madeAt], waiting for its frame. */
    private class Landing(
        /** Where the seek went, in nanoseconds. */
        val nanos: Long,
        /** How many times [recoverPausedSeek] tried this seek before. */
        val attempt: Int,
        /** When the seek was made, on [System.nanoTime]'s clock. */
        val madeAt: Long,
    )

    private companion object {
        /** How long a bus read waits before checking whether to stop. */
        const val PULL_NANOS = 20_000_000L

        /**
         * How long a paused seek has before a pipeline settled without its frame counts, so that
         * the state read is the seek's own and not the one from before it.
         */
        const val SETTLE_NANOS = 100_000_000L

        /** How many times a paused seek left without its frame is tried again. */
        const val MAX_RECOVERIES = 2

        /** What GStreamer's video decoders fail a stream with when it ends before any frame. */
        const val NO_FRAMES_DECODED = "No valid frames decoded before end of stream"

        /** How long opening may take. */
        const val OPEN_TIMEOUT_NANOS = 10_000_000_000L

        /** How far before the end a seek past it lands, to show the last frame. */
        const val LAST_FRAME_MARGIN_NANOS = 1_000_000L
    }
}
