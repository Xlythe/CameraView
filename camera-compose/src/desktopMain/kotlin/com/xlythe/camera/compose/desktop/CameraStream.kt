package com.xlythe.camera.compose.desktop

import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.xlythe.camera.compose.Affine
import com.xlythe.camera.compose.CameraOverlay
import com.xlythe.camera.compose.FrameMattes
import com.xlythe.camera.compose.smallArgbOfBgra
import com.xlythe.camera.compose.media.AppSink
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.FrameGrader
import com.xlythe.camera.compose.media.GstConstants
import com.xlythe.camera.compose.media.GstDeviceConstants
import com.xlythe.camera.compose.media.MediaPipeline
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.MediaSample
import com.xlythe.camera.compose.media.PipelineEnd
import com.xlythe.camera.compose.media.devices
import com.xlythe.camera.compose.media.graded
import com.xlythe.camera.compose.media.offsetOf
import com.xlythe.camera.compose.media.ptsOf
import com.xlythe.camera.compose.media.useSystemClock
import com.xlythe.camera.compose.overlayPlacement
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** An error a camera pipeline reported: GStreamer's GError, with the element's details. */
internal data class StreamError(
    /** The error's domain, such as `gst-resource-error-quark`. */
    val domain: String,
    /** The code within [domain], such as GST_RESOURCE_ERROR_BUSY. */
    val code: Int,
    /** GStreamer's message. */
    val message: String,
    /** The element's details, which carry the OS's own error where it gave one. */
    val debug: String?,
) {
    companion object {
        /** GStreamer's resource errors: a device that can't be opened, read or found. */
        const val RESOURCE = "gst-resource-error-quark"

        /** GStreamer's stream errors: data that can't be negotiated, decoded or converted. */
        const val STREAM = "gst-stream-error-quark"

        /**
         * The stream's own failures taking frames from its sink, such as Skia's native library
         * not loading, which no OS error explains. Its message is the exception's.
         */
        const val FRAMES = "cameraview-frame-error"

        /** GST_RESOURCE_ERROR_FAILED: the source's catch-all. */
        const val RESOURCE_FAILED = 1

        /** GST_RESOURCE_ERROR_NOT_FOUND. */
        const val RESOURCE_NOT_FOUND = 3

        /** GST_RESOURCE_ERROR_BUSY. */
        const val RESOURCE_BUSY = 4

        /** GST_RESOURCE_ERROR_OPEN_READ. */
        const val RESOURCE_OPEN_READ = 5

        /** GST_RESOURCE_ERROR_OPEN_READ_WRITE. */
        const val RESOURCE_OPEN_READ_WRITE = 7

        /** GST_RESOURCE_ERROR_READ. */
        const val RESOURCE_READ = 9

        /** GST_RESOURCE_ERROR_SETTINGS. */
        const val RESOURCE_SETTINGS = 13

        /** GST_RESOURCE_ERROR_NOT_AUTHORIZED. */
        const val RESOURCE_NOT_AUTHORIZED = 15
    }
}

/** What a running camera stream reports after it has started. Called on the stream's threads. */
internal interface StreamEvents {
    /** The stream stopped with [error]. */
    fun onFailed(error: StreamError)

    /** The source ended its stream, as a camera does when it goes away. */
    fun onEnded()
}

/** A camera stream that has started; closing it stops it and releases everything it holds. */
internal fun interface CameraStream : AutoCloseable {
    override fun close()
}

/** How a stream's start went. */
internal sealed interface StreamStart {
    /** Frames are flowing, [width] by [height]. */
    data class Streaming(
        /** The stream, which the caller closes. */
        val stream: CameraStream,
        /** The frames' width. */
        val width: Int,
        /** The frames' height. */
        val height: Int,
    ) : StreamStart

    /** It didn't start, for [error]; everything it made is released. */
    data class Failed(
        /** Why. */
        val error: StreamError,
    ) : StreamStart

    /** The caller gave up while it started; everything it made is released. */
    data object Cancelled : StreamStart
}

/** Starts camera streams. The default is GStreamer's; tests stand in their own. */
internal fun interface StreamFactory {
    /**
     * Starts streaming [source] as [choice] into [preview], and blocks until the first frame
     * arrives, the stream fails, or [cancelled] says the caller has given up. [events] hears what
     * happens after it has started.
     */
    fun start(
        source: DeviceRecord,
        choice: StreamChoice,
        preview: DesktopPreview,
        events: StreamEvents,
        cancelled: () -> Boolean,
    ): StreamStart
}

/**
 * Camera streams through GStreamer: the device's own source element, held to the chosen caps,
 * then a one-frame queue that drops the oldest, decoding where the camera sends JPEG, conversion
 * to BGRA, and an appsink that keeps only the newest frame. The camera's thread never waits on
 * conversion or on the screen, and memory stays bounded however slow either is: one frame in the
 * queue, one converting, one in the sink, one being copied, and the preview's two.
 */
internal class GstStreamFactory(
    /** The runtime the pipelines run on. */
    private val runtime: MediaRuntime,
    /** Where each device's source element comes from. */
    private val devices: DeviceSource,
    /** How long a stream may take to deliver its first frame. */
    private val startTimeoutMillis: Long = START_TIMEOUT_MILLIS,
    /** How frames that aren't BGRA already become BGRA on this machine. */
    private val converter: () -> FrameConverter = { FrameConverter.best(runtime) },
    /**
     * Copies a BGRA frame at an address, with its stride, width and height, into the preview's
     * own: Skia's copy. Tests stand in one that fails, as Skia does where its library won't load.
     */
    private val copyFrame: (Long, Int, Int, Int) -> PreviewFrame = PreviewFrame::copyOf,
) : StreamFactory {
    override fun start(
        source: DeviceRecord,
        choice: StreamChoice,
        preview: DesktopPreview,
        events: StreamEvents,
        cancelled: () -> Boolean,
    ): StreamStart {
        val pipeline = try {
            runtime.pipeline(description(choice, converter()))
        } catch (e: IllegalArgumentException) {
            return StreamStart.Failed(
                StreamError(StreamError.STREAM, 0, e.message.orEmpty(), null))
        }
        val element = devices.createSource(source)
        if (element == null) {
            pipeline.close()
            return StreamStart.Failed(
                StreamError(StreamError.RESOURCE, StreamError.RESOURCE_NOT_FOUND,
                    "The device has gone", null))
        }
        val gst = runtime.devices.gst
        val bin = pipeline.checkOpen()
        if (!gst.gst_bin_add(bin, element) || !gst.gst_element_link(element, pipeline.element(WANT))) {
            pipeline.close()
            return StreamStart.Failed(
                StreamError(StreamError.STREAM, 0, "Can't link ${source.displayName}", null))
        }
        pipeline.set(WANT, "caps", choice.caps)
        // On the system clock, as the microphone's pipeline is, so a frame's capture time and a
        // sound's are on one time base for a recording.
        runtime.useSystemClock(pipeline)
        return Running(pipeline, preview, events).start(startTimeoutMillis, cancelled)
    }

    /** One stream's pipeline and its two threads: one takes frames, one reads the bus. */
    private inner class Running(
        /** The pipeline, which [close] releases. */
        private val pipeline: MediaPipeline,
        /** Where frames go. */
        private val preview: DesktopPreview,
        /** Who hears of failures once it has started. */
        private val events: StreamEvents,
    ) : CameraStream {
        /** The frames' appsink. */
        private val sink: AppSink = pipeline.appSink(FRAMES)

        /** Counts down when the first frame has arrived, or the stream failed first. */
        private val firstFrame = CountDownLatch(1)

        /** The first frame's size. */
        private val size = AtomicReference<Pair<Int, Int>?>()

        /** A failure before the first frame. */
        private val earlyFailure = AtomicReference<StreamError?>()

        /** Whether the caller has the stream, so failures go to [events]. */
        @Volatile
        private var started = false

        /** Whether the threads are to stop. */
        @Volatile
        private var stopping = false

        /** Takes frames. */
        private val pump = Thread(::pumpFrames, "camera-frames").apply { isDaemon = true }

        /** Reads the bus. */
        private val watcher = Thread(::watchBus, "camera-bus").apply { isDaemon = true }

        /** Bakes the preview's look for [pumpFrames]. */
        private val grader = FrameGrader()

        /** Finds the people for the preview's background while it has one. Pump only. */
        private var mattes: FrameMattes? = null

        /** The caps string last read and the size it gave, so each frame isn't parsed again. */
        private var lastCaps: Pair<String, Pair<Int, Int>>? = null

        /** The last frame's place among the camera's frames, counting from 0. Pump only. */
        private var frameNumber = -1L

        /** The last frame's buffer offset, or none. Pump only. */
        private var lastOffset = GstConstants.BUFFER_OFFSET_NONE

        fun start(timeoutMillis: Long, cancelled: () -> Boolean): StreamStart {
            pump.start()
            watcher.start()
            // A refusal here is explained by the error the bus carries.
            pipeline.play()
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            while (!firstFrame.await(POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                if (cancelled()) {
                    close()
                    return StreamStart.Cancelled
                }
                if (System.nanoTime() > deadline) {
                    close()
                    return StreamStart.Failed(
                        StreamError(StreamError.RESOURCE, StreamError.RESOURCE_READ,
                            "No frame came within $timeoutMillis ms", null))
                }
            }
            earlyFailure.get()?.let {
                close()
                return StreamStart.Failed(it)
            }
            if (cancelled()) {
                close()
                return StreamStart.Cancelled
            }
            val (width, height) = size.get()!!
            started = true
            // A failure between the first frame and now is told now.
            earlyFailure.get()?.let { events.onFailed(it) }
            return StreamStart.Streaming(this, width, height)
        }

        override fun close() {
            stopping = true
            if (Thread.currentThread() !== pump) pump.join()
            if (Thread.currentThread() !== watcher) watcher.join()
            // The pump has stopped, so its segmenter is this thread's to let go of.
            mattes?.close()
            mattes = null
            pipeline.close()
        }

        /**
         * Takes frames until [close], or until one can't be taken, which ends the stream as a
         * pipeline error does: told at once, rather than as a first frame that never comes.
         */
        private fun pumpFrames() {
            try {
                takeFrames()
            } catch (e: Throwable) {
                // One thrown as the stream closes, as its pipeline goes, is no failure to tell.
                if (!stopping) {
                    failed(StreamError(StreamError.FRAMES, 0, e.toString(), e.stackTraceToString()))
                }
            }
        }

        /** Takes each frame from the sink into the preview, captures and analysis. Pump only. */
        private fun takeFrames() {
            while (!stopping) {
                val sample = sink.pull(PULL_TIMEOUT_NANOS) ?: continue
                // Whether analysis took the sample, and closes it once it has read it.
                var handed = false
                // The frame graded by the look, which the preview and the captures take.
                var graded: MediaSample? = null
                try {
                    val (width, height) = sizeOf(sample.caps) ?: continue
                    // Graded and overlaid once, for the preview and the captures alike, so a
                    // capture is what the preview shows; analysis reads the camera's own frame.
                    val grading = System.nanoTime()
                    val grade = grader.gradeFor(preview.look)
                    // The inset goes under the overlays, over the look.
                    val visible = preview.visibleFrame
                    val inset = preview.inset?.overlay(
                        (visible?.width ?: 1f) * width, (visible?.height ?: 1f) * height)
                    val overlays = (listOfNotNull(inset) + preview.overlays).map { prepared ->
                        prepared to placed(prepared.overlay, width, height)
                    }
                    val behind = backgroundFor(sample, width, height)
                    if (grade != null || overlays.isNotEmpty() || behind != null) {
                        graded = runtime.graded(sample, grade, overlays, width, height, behind)
                        preview.frames.stats.graded(System.nanoTime() - grading)
                    }
                    val shown = graded ?: sample
                    val began = System.nanoTime()
                    var stride = 0
                    val frame = shown.read { data, length ->
                        stride = (length / height).toInt()
                        check(stride >= width * PreviewFrame.BYTES_PER_PIXEL) {
                            "A ${width}x$height frame of $length bytes"
                        }
                        copyFrame(Pointer.nativeValue(data), stride, width, height)
                    }
                    preview.frames.stats.copied(System.nanoTime() - began)
                    preview.sized(width, height)
                    preview.insetOf?.offer(frame.image)
                    preview.frames.offer(frame)
                    // Captures take their own reference first, as analysis may close the sample.
                    preview.captures?.deliver(pipeline, shown)
                    val sequence = numbered(runtime.offsetOf(sample))
                    handed = preview.analysis.offer(
                        sample.forAnalysis(), width, height, stride, sequence)
                    if (size.compareAndSet(null, width to height)) firstFrame.countDown()
                } finally {
                    graded?.close()
                    if (!handed) sample.close()
                }
            }
        }

        /**
         * What draws the preview's background behind the people in [sample], a [width] x
         * [height] frame, with the newest matte, having offered the frame to the segmenter; or
         * null where there's no background, which lets the segmenter go. Pump only.
         */
        private fun backgroundFor(
            sample: MediaSample,
            width: Int,
            height: Int,
        ): ((ByteBuffer, ByteBuffer, Int) -> Unit)? {
            val background = preview.background
            if (background == null) {
                mattes?.close()
                mattes = null
                return null
            }
            val finding = mattes ?: FrameMattes(preview.mattes).also { mattes = it }
            val timestamp = runtime.ptsOf(sample)
            if (finding.wantsFrame) {
                sample.read { data, length ->
                    val bytes = data.getByteBuffer(0, length)
                    // Desktop frames are upright as they come.
                    finding.offer(
                        smallArgbOfBgra(width, height, (length / height).toInt(), SEGMENTED_SIDE, bytes::get),
                        0, timestamp, width, height)
                }
            }
            val matte = finding.latestFor(width, height)
            val visible = preview.visibleFrame
            return { source, target, stride ->
                background.draw(source, target, stride, width, height, matte, visible, preview.mirrored)
            }
        }

        /**
         * The place among the camera's frames of the one whose buffer offset is [offset]: the
         * next after the last, or further on where the source numbers its frames, as V4L2 and
         * the test source do, and its numbers say frames were lost before the pump, as the
         * leaky queue and the sink lose them while it's busy. Pump only.
         */
        private fun numbered(offset: Long): Long {
            val last = lastOffset
            lastOffset = offset
            val step = offset - last
            frameNumber += if (offset >= 0 && last >= 0 && step in 1..MAX_OFFSET_STEP) step else 1
            return frameNumber
        }

        /**
         * Where [overlay] lands on a [width] x [height] frame, in its pixels: on the part the
         * viewfinder shows, which captures keep to, mirrored as the preview is.
         */
        private fun placed(overlay: CameraOverlay, width: Int, height: Int): Affine =
            overlayPlacement(overlay.bounds, preview.visibleFrame, 0, preview.mirrored)
                .then(Affine(width.toDouble(), 0.0, 0.0, height.toDouble(), 0.0, 0.0))

        /** The size a BGRA frame's [caps] give, or null for caps of another kind. */
        private fun sizeOf(caps: String): Pair<Int, Int>? {
            lastCaps?.let { (text, size) -> if (text == caps) return size }
            val structure = CapsParser.parse(caps).firstOrNull() ?: return null
            val width = (structure.fields["width"] as? CapsValue.Scalar)?.text?.toIntOrNull()
            val height = (structure.fields["height"] as? CapsValue.Scalar)?.text?.toIntOrNull()
            val format = (structure.fields["format"] as? CapsValue.Scalar)?.text
            if (width == null || height == null || format != "BGRA") return null
            return (width to height).also { lastCaps = caps to it }
        }

        private fun watchBus() {
            val gst = runtime.gst
            val bus = gst.gst_element_get_bus(pipeline.checkOpen()) ?: return
            try {
                while (!stopping) {
                    val message = gst.gst_bus_timed_pop_filtered(
                        bus, PULL_TIMEOUT_NANOS, GstConstants.MESSAGE_EOS or GstConstants.MESSAGE_ERROR)
                        ?: continue
                    try {
                        if (message.getInt(GstConstants.MESSAGE_TYPE_OFFSET) == GstConstants.MESSAGE_EOS) {
                            ended()
                        } else {
                            failed(parseError(message))
                        }
                    } finally {
                        gst.gst_mini_object_unref(message)
                    }
                }
            } finally {
                gst.gst_object_unref(bus)
            }
        }

        private fun failed(error: StreamError) {
            if (started) {
                events.onFailed(error)
                stopping = true
            } else if (earlyFailure.compareAndSet(null, error)) {
                firstFrame.countDown()
            }
        }

        private fun ended() {
            if (started) {
                events.onEnded()
                stopping = true
            } else if (earlyFailure.compareAndSet(
                    null,
                    StreamError(StreamError.RESOURCE, StreamError.RESOURCE_READ,
                        "The source ended its stream", null))) {
                firstFrame.countDown()
            }
        }

        /** The error an error message carries. */
        private fun parseError(message: Pointer): StreamError {
            val error = PointerByReference()
            val debug = PointerByReference()
            runtime.gst.gst_message_parse_error(message, error, debug)
            val details = runtime.takeString(debug.value)
            val gError = error.value ?: return StreamError("", 0, "", details)
            val domain = runtime.devices.glib.g_quark_to_string(
                gError.getInt(GstDeviceConstants.ERROR_DOMAIN_OFFSET)).orEmpty()
            val code = gError.getInt(GstDeviceConstants.ERROR_CODE_OFFSET)
            return StreamError(domain, code, runtime.takeError(gError), details)
        }
    }

    companion object {
        /** The capsfilter the source links to. */
        private const val WANT = "want"

        /** The appsink frames come out of. */
        private const val FRAMES = "frames"

        /**
         * The most frames a source's numbers may skip between two frames and still be taken as
         * its frame count: ten seconds at 30 a second, more than any stall the stream survives.
         * A source that numbers its buffers some other way skips more, and is counted by the pump.
         */
        private const val MAX_OFFSET_STEP = 300L

        /** How long a frame pull or bus read waits before checking whether to stop. */
        private const val PULL_TIMEOUT_NANOS = 100_000_000L

        /** The longer side a frame is copied at for the background's segmenter: more than it reads. */
        private const val SEGMENTED_SIDE = 320

        /** How often a start checks whether its caller has given up. */
        private const val POLL_MILLIS = 50L

        /**
         * How long a camera has to deliver its first frame: long enough for a USB camera's
         * exposure to settle.
         */
        const val START_TIMEOUT_MILLIS = 10_000L

        /** The pipeline after the source element, for [choice], converting with [converter]. */
        fun description(choice: StreamChoice, converter: FrameConverter): String = buildString {
            append("capsfilter name=$WANT ! ")
            append("queue max-size-buffers=1 max-size-bytes=0 max-size-time=0 leaky=downstream ! ")
            if (choice.option.media == DeviceFormats.JPEG) append("jpegdec ! ")
            // Frames already BGRA, or BGRx, need at most a copy, which the CPU does best.
            val bgr = choice.option.format in setOf("BGRA", "BGRx")
            append(if (bgr) FrameConverter.CPU.description else converter.description)
            append(" ! appsink name=$FRAMES max-buffers=1 drop=true sync=false enable-last-sample=false")
        }
    }
}

/**
 * How a stream turns the camera's frames into BGRA. The CPU's conversion is fast where GStreamer
 * has SIMD code for the processor, but Windows on ARM has none, and converts 1080p there at
 * 26 ms a frame across every core; Direct3D 11 converts it in 2.
 */
internal enum class FrameConverter(
    /** The elements, in launch syntax, ending in BGRA in system memory. */
    val description: String,
) {
    /** GStreamer's own conversion, across every core. */
    CPU("videoconvert n-threads=0 ! video/x-raw,format=BGRA"),

    /** Direct3D 11's, on the GPU, on Windows. */
    D3D11(
        "d3d11upload ! d3d11convert ! video/x-raw(memory:D3D11Memory),format=BGRA ! " +
            "d3d11download ! video/x-raw,format=BGRA"),
    ;

    companion object {
        /** The converter each runtime has, found once. */
        private val found = ConcurrentHashMap<MediaRuntime, FrameConverter>()

        /** How long the trial conversion may take. */
        private const val TRIAL_NANOS = 3_000_000_000L

        /**
         * The best converter [runtime] has: Direct3D 11 on Windows where its elements are
         * installed and a trial frame converts, as a machine without a GPU driver won't, and
         * otherwise the CPU.
         */
        fun best(runtime: MediaRuntime): FrameConverter = found.getOrPut(runtime) {
            val d3d11 = runtime.platform.os == DesktopOs.WINDOWS &&
                listOf("d3d11upload", "d3d11convert", "d3d11download").all(runtime::hasElement) &&
                converts(runtime, D3D11)
            if (d3d11) D3D11 else CPU
        }

        /** Whether [converter] converts a frame on [runtime]. */
        private fun converts(runtime: MediaRuntime, converter: FrameConverter): Boolean = try {
            runtime.pipeline(
                "videotestsrc num-buffers=1 ! video/x-raw,format=NV12,width=64,height=64 ! " +
                    "${converter.description} ! fakesink",
            ).use { trial ->
                trial.play() && trial.awaitEnd(TRIAL_NANOS) == PipelineEnd.EndOfStream
            }
        } catch (e: IllegalArgumentException) {
            false
        }
    }
}
