package com.xlythe.camera.compose.media

import com.sun.jna.Library
import com.sun.jna.Native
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

}

/**
 * The capture bindings for one [MediaRuntime], and the process's one system clock, which every
 * capture pipeline runs on so that their timestamps share a time base.
 */
internal class CaptureBindings private constructor(
    /** libgstreamer-1.0's capture functions. */
    val gst: GstCaptureLibrary,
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

/** The duration of [sample]'s buffer, or [GstConstants.CLOCK_TIME_NONE]. */
internal fun MediaRuntime.durationOf(sample: MediaSample): Long {
    val buffer = gst.gst_sample_get_buffer(sample.checkOpen()) ?: return GstConstants.CLOCK_TIME_NONE
    return buffer.getLong(GstConstants.BUFFER_DURATION_OFFSET)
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
