package com.xlythe.camera.compose.media

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import java.lang.reflect.Proxy

/**
 * The functions of libgstreamer-1.0 that capture and recording call, beyond the bridge's own in
 * [GstLibrary]. Bound to the library [MediaRuntime] already loaded, from the same file.
 */
internal interface GstCaptureLibrary : Library {
    fun gst_system_clock_obtain(): Pointer

    fun gst_pipeline_use_clock(pipeline: Pointer, clock: Pointer)

    fun gst_clock_get_time(clock: Pointer): Long

    fun gst_element_get_base_time(element: Pointer): Long

    fun gst_mini_object_ref(target: Pointer): Pointer

    fun gst_mini_object_copy(target: Pointer): Pointer?

    fun gst_element_get_static_pad(element: Pointer, name: String): Pointer?

    fun gst_pad_add_probe(
        pad: Pointer,
        mask: Int,
        callback: PadProbe,
        userData: Pointer?,
        destroy: Pointer?,
    ): NativeLong

    /** Returns a gsize, which is 64 bits on every desktop the runtime supports. */
    fun gst_buffer_get_size(buffer: Pointer): Long

    /** Takes references to [buffer] and [caps], copies [segment], and takes [info]'s. */
    fun gst_sample_new(buffer: Pointer?, caps: Pointer?, segment: Pointer?, info: Pointer?): Pointer?

    /** The sample's own segment, which stays the sample's. */
    fun gst_sample_get_segment(sample: Pointer): Pointer?
}

/** GStreamer's GstPadProbeCallback, which it calls on a streaming thread. */
internal fun interface PadProbe : Callback {
    /** Returns [PAD_PROBE_OK] to let the data through, or [PAD_PROBE_DROP] to drop it. */
    fun invoke(pad: Pointer, info: Pointer, userData: Pointer?): Int
}

/** GST_PAD_PROBE_TYPE_BUFFER: a probe on the buffers through a pad. */
internal const val PAD_PROBE_TYPE_BUFFER = 1 shl 4

/** GST_PAD_PROBE_DROP: drops the buffer, as if it had gone downstream. */
internal const val PAD_PROBE_DROP = 0

/** GST_PAD_PROBE_OK: lets the buffer through. */
internal const val PAD_PROBE_OK = 1

/**
 * Where a GstPadProbeInfo's data, the buffer, is: after its type, an enum, and its id, a gulong,
 * which is 64 bits on macOS and Linux but 32 on Windows.
 */
private val PROBE_INFO_DATA_OFFSET = 2L * Native.LONG_SIZE

/** The functions of libgstapp-1.0 that recording calls, beyond [GstAppLibrary]. */
internal interface GstAppCaptureLibrary : Library {
    /** Since GStreamer 1.20, below [MediaRuntime.MINIMUM_VERSION]. */
    fun gst_app_src_get_current_level_buffers(source: Pointer): Long

    /** Doesn't take the sample's reference. */
    fun gst_app_src_push_sample(source: Pointer, sample: Pointer): Int

    fun gst_app_sink_is_eos(sink: Pointer): Boolean
}

/**
 * The capture bindings for one [MediaRuntime], and the process's one system clock, which every
 * capture pipeline runs on so that their timestamps share a time base.
 */
internal class CaptureBindings private constructor(
    /** libgstreamer-1.0's capture functions. */
    val gst: GstCaptureLibrary,
    /** libgstapp-1.0's capture functions. */
    val app: GstAppCaptureLibrary,
) {
    /**
     * GStreamer's monotonic system clock. Obtained once and never released, as the runtime itself
     * lives as long as the process.
     */
    val systemClock: Pointer = gst.gst_system_clock_obtain()

    companion object {
        /** Guards [bound]. */
        private val lock = Any()

        /** The bindings made for each runtime; in practice one, as there's one runtime a process. */
        private val bound = mutableMapOf<MediaRuntime, CaptureBindings>()

        /** [runtime]'s capture bindings, made on first use. */
        fun of(runtime: MediaRuntime): CaptureBindings = synchronized(lock) {
            bound.getOrPut(runtime) {
                CaptureBindings(
                    Native.load(libraryOf(runtime.gst), GstCaptureLibrary::class.java, OPTIONS),
                    Native.load(libraryOf(runtime.app), GstAppCaptureLibrary::class.java, OPTIONS),
                )
            }
        }

        /**
         * The file, or the name for the dynamic linker, that [binding] was loaded from, so a second
         * interface binds the very library the first did.
         */
        private fun libraryOf(binding: Library): String {
            val library = (Proxy.getInvocationHandler(binding) as Library.Handler).nativeLibrary
            return library.file?.path ?: library.name
        }

        /** Strings as UTF-8, as [MediaRuntime] binds its own. */
        private val OPTIONS = mapOf(Library.OPTION_STRING_ENCODING to "UTF-8")
    }
}

/** This runtime's capture bindings. */
internal val MediaRuntime.capture: CaptureBindings
    get() = CaptureBindings.of(this)

/**
 * Runs [pipeline] on the process's system clock rather than one an element offers, such as a
 * sound card's. Every capture pipeline does, so that a frame's and a sound's capture times, each
 * the pipeline's base time plus the buffer's timestamp, are on one monotonic time base. Called
 * before the pipeline plays.
 */
internal fun MediaRuntime.useSystemClock(pipeline: MediaPipeline) {
    val bindings = capture
    bindings.gst.gst_pipeline_use_clock(pipeline.checkOpen(), bindings.systemClock)
}

/** The system clock's time now, in nanoseconds, on the time base capture times use. */
internal fun MediaRuntime.clockNanos(): Long = capture.let { it.gst.gst_clock_get_time(it.systemClock) }

/**
 * The clock time at which [pipeline]'s running time is zero. Read for each buffer, as a live
 * pipeline that pauses and plays again moves it.
 */
internal fun MediaRuntime.baseTime(pipeline: MediaPipeline): Long =
    capture.gst.gst_element_get_base_time(pipeline.checkOpen())

/** The presentation timestamp of [sample]'s buffer, or [GstConstants.CLOCK_TIME_NONE]. */
internal fun MediaRuntime.ptsOf(sample: MediaSample): Long {
    val buffer = gst.gst_sample_get_buffer(sample.checkOpen()) ?: return GstConstants.CLOCK_TIME_NONE
    return buffer.getLong(GstConstants.BUFFER_PTS_OFFSET)
}

/**
 * The offset of [sample]'s buffer, or [GstConstants.BUFFER_OFFSET_NONE]: the frame's number for
 * a camera source that counts its frames, as V4L2's and the test source do.
 */
internal fun MediaRuntime.offsetOf(sample: MediaSample): Long {
    val buffer = gst.gst_sample_get_buffer(sample.checkOpen()) ?: return GstConstants.BUFFER_OFFSET_NONE
    return buffer.getLong(GstConstants.BUFFER_OFFSET_OFFSET)
}

/** The duration of [sample]'s buffer, or [GstConstants.CLOCK_TIME_NONE]. */
internal fun MediaRuntime.durationOf(sample: MediaSample): Long {
    val buffer = gst.gst_sample_get_buffer(sample.checkOpen()) ?: return GstConstants.CLOCK_TIME_NONE
    return buffer.getLong(GstConstants.BUFFER_DURATION_OFFSET)
}

/** The size of [sample]'s buffer, in bytes. */
internal fun MediaRuntime.bytesOf(sample: MediaSample): Long {
    val buffer = gst.gst_sample_get_buffer(sample.checkOpen()) ?: return 0
    return capture.gst.gst_buffer_get_size(buffer)
}

/** Another reference to [sample], which the caller closes; the pixels aren't copied. */
internal fun MediaRuntime.retain(sample: MediaSample): MediaSample =
    MediaSample(this, capture.gst.gst_mini_object_ref(sample.checkOpen()))

/**
 * Pushes [sample]'s buffer into the appsrc [source] of [pipeline], restamped to [ptsNanos] and
 * [durationNanos]. The buffer pushed is a new one that shares the sample's memory, so no pixel or
 * sound is copied and the sample, which others may hold, keeps its own timestamps.
 *
 * @return GStreamer's flow result: [GstConstants.FLOW_OK] when the buffer was taken
 */
internal fun MediaRuntime.pushRestamped(
    pipeline: MediaPipeline,
    source: String,
    sample: MediaSample,
    ptsNanos: Long,
    durationNanos: Long,
): Int {
    val original = gst.gst_sample_get_buffer(sample.checkOpen())
        ?: throw IllegalStateException("The sample has no buffer")
    val buffer = capture.gst.gst_mini_object_copy(original)
        ?: throw OutOfMemoryError("GStreamer couldn't copy a buffer")
    buffer.setLong(GstConstants.BUFFER_PTS_OFFSET, ptsNanos)
    buffer.setLong(GstConstants.BUFFER_DTS_OFFSET, GstConstants.CLOCK_TIME_NONE)
    buffer.setLong(GstConstants.BUFFER_DURATION_OFFSET, durationNanos)
    // The source takes the buffer's reference, whatever it returns.
    return app.gst_app_src_push_buffer(pipeline.element(source), buffer)
}

/**
 * Asks [keep] about each buffer that leaves [element]'s src pad in [pipeline], with its size in
 * bytes, on the streaming thread: true lets it through, false drops it. The probe lasts as long as
 * the pipeline. GStreamer holds only the callback's address, so the caller keeps the returned
 * callback reachable until the pipeline is closed.
 */
internal fun MediaRuntime.probeBuffers(
    pipeline: MediaPipeline,
    element: String,
    keep: (bytes: Long) -> Boolean,
): PadProbe {
    val bindings = capture.gst
    val pad = bindings.gst_element_get_static_pad(pipeline.element(element), "src")
        ?: throw IllegalArgumentException("$element has no src pad")
    val probe = PadProbe { _, info, _ ->
        val buffer = info.getPointer(PROBE_INFO_DATA_OFFSET)
        if (keep(bindings.gst_buffer_get_size(buffer))) PAD_PROBE_OK else PAD_PROBE_DROP
    }
    try {
        bindings.gst_pad_add_probe(pad, PAD_PROBE_TYPE_BUFFER, probe, null, null)
    } finally {
        gst.gst_object_unref(pad)
    }
    return probe
}

/** Whether the appsink [sink] of [pipeline] has had its end of stream, and holds nothing more. */
internal fun MediaRuntime.isEndOfStream(pipeline: MediaPipeline, sink: String): Boolean =
    capture.app.gst_app_sink_is_eos(pipeline.element(sink))

/** How many buffers the appsrc [source] of [pipeline] holds that haven't gone downstream yet. */
internal fun MediaRuntime.queuedBuffers(pipeline: MediaPipeline, source: String): Long =
    capture.app.gst_app_src_get_current_level_buffers(pipeline.element(source))
