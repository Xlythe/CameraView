package com.xlythe.camera.compose.media

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import java.lang.reflect.Proxy

/** The functions of libgstreamer-1.0 that video editing calls, beyond [GstLibrary]. */
internal interface GstEditLibrary : Library {
    fun gst_element_seek(
        element: Pointer,
        rate: Double,
        format: Int,
        flags: Int,
        startType: Int,
        start: Long,
        stopType: Int,
        stop: Long,
    ): Boolean

    fun gst_element_set_state(element: Pointer, state: Int): Int

    fun gst_element_get_state(element: Pointer, state: IntByReference?, pending: IntByReference?, timeout: Long): Int

    fun gst_sample_get_segment(sample: Pointer): Pointer?

    fun gst_segment_to_running_time(segment: Pointer, format: Int, position: Long): Long
}

/** The C values video editing uses, from GStreamer's 1.x headers. */
internal object GstEditConstants {
    /** GST_STATE_PAUSED: prerolled, ready to seek. */
    const val STATE_PAUSED = 3

    /** GST_STATE_CHANGE_SUCCESS. */
    const val STATE_CHANGE_SUCCESS = 1

    /** GST_STATE_CHANGE_NO_PREROLL: a live source, which editing never has. */
    const val STATE_CHANGE_NO_PREROLL = 3

    /** GST_FORMAT_TIME. */
    const val FORMAT_TIME = 3

    /** GST_SEEK_FLAG_FLUSH. */
    const val SEEK_FLAG_FLUSH = 1

    /** GST_SEEK_FLAG_ACCURATE: decoding from the key frame before, to start on the exact frame. */
    const val SEEK_FLAG_ACCURATE = 2

    /** GST_SEEK_TYPE_NONE: the position stays as it is. */
    const val SEEK_TYPE_NONE = 0

    /** GST_SEEK_TYPE_SET: the position is the one given. */
    const val SEEK_TYPE_SET = 1
}

/** The editing bindings for one [MediaRuntime], loaded from the very library it loaded. */
internal class EditBindings private constructor(
    /** libgstreamer-1.0's editing functions. */
    val gst: GstEditLibrary,
) {
    companion object {
        /** Guards [bound]. */
        private val lock = Any()

        /** The bindings made for each runtime; in practice one, as there's one runtime a process. */
        private val bound = mutableMapOf<MediaRuntime, EditBindings>()

        /** [runtime]'s editing bindings, made on first use. */
        fun of(runtime: MediaRuntime): EditBindings = synchronized(lock) {
            bound.getOrPut(runtime) {
                val handler = Proxy.getInvocationHandler(runtime.gst) as Library.Handler
                val library = handler.nativeLibrary.file?.path ?: handler.nativeLibrary.name
                EditBindings(Native.load(library, GstEditLibrary::class.java, MediaRuntime.LIBRARY_OPTIONS))
            }
        }
    }
}

/** This runtime's editing bindings. */
internal val MediaRuntime.edit: EditBindings
    get() = EditBindings.of(this)

/**
 * Prerolls [pipeline] and seeks it to [startNanos], playing at [rate] until [stopNanos], or to its
 * end where that's null. Every element after the seek sees a segment at that rate, so each
 * buffer's running time is its place in the edited video, and scaletempo stretches the sound to
 * it without changing its pitch.
 *
 * @return false where the pipeline wouldn't preroll in [timeoutNanos] or refused the seek
 */
internal fun MediaRuntime.seek(pipeline: MediaPipeline, rate: Double, startNanos: Long, stopNanos: Long?, timeoutNanos: Long): Boolean {
    val bindings = edit.gst
    val element = pipeline.checkOpen()
    if (bindings.gst_element_set_state(element, GstEditConstants.STATE_PAUSED) == GstConstants.STATE_CHANGE_FAILURE) return false
    val prerolled = bindings.gst_element_get_state(element, null, null, timeoutNanos)
    if (prerolled != GstEditConstants.STATE_CHANGE_SUCCESS && prerolled != GstEditConstants.STATE_CHANGE_NO_PREROLL) return false
    return bindings.gst_element_seek(
        element,
        rate,
        GstEditConstants.FORMAT_TIME,
        GstEditConstants.SEEK_FLAG_FLUSH or GstEditConstants.SEEK_FLAG_ACCURATE,
        GstEditConstants.SEEK_TYPE_SET,
        startNanos,
        if (stopNanos == null) GstEditConstants.SEEK_TYPE_NONE else GstEditConstants.SEEK_TYPE_SET,
        stopNanos ?: GstConstants.CLOCK_TIME_NONE,
    )
}

/**
 * Where [sample] plays in its pipeline's run, in nanoseconds from the seek: its timestamp in its
 * segment's terms, which a rate other than 1 scales. [GstConstants.CLOCK_TIME_NONE] where it
 * falls outside the segment.
 */
internal fun MediaRuntime.runningTimeOf(sample: MediaSample): Long {
    val segment = edit.gst.gst_sample_get_segment(sample.checkOpen()) ?: return GstConstants.CLOCK_TIME_NONE
    val pts = ptsOf(sample)
    if (pts == GstConstants.CLOCK_TIME_NONE) return GstConstants.CLOCK_TIME_NONE
    return edit.gst.gst_segment_to_running_time(segment, GstEditConstants.FORMAT_TIME, pts)
}
