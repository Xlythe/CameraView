package com.xlythe.camera.compose.media

import com.sun.jna.Library
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference

/**
 * The functions of libgstreamer-1.0 the desktop camera calls. GStreamer keeps its C ABI stable
 * across 1.x, so this binding serves every runtime from [MediaRuntime.MINIMUM_VERSION] up. Sizes
 * are 64-bit, the only desktops the runtime ships for.
 */
internal interface GstLibrary : Library {
    fun gst_init_check(argc: Pointer?, argv: Pointer?, error: PointerByReference?): Boolean

    fun gst_segtrap_set_enabled(enabled: Boolean)

    fun gst_segtrap_is_enabled(): Boolean

    fun gst_version(
        major: IntByReference,
        minor: IntByReference,
        micro: IntByReference,
        nano: IntByReference,
    )

    fun gst_parse_launch(description: String, error: PointerByReference): Pointer?

    fun gst_bin_get_by_name(bin: Pointer, name: String): Pointer?

    fun gst_util_set_object_arg(target: Pointer, name: String, value: String)

    fun gst_element_set_state(element: Pointer, state: Int): Int

    fun gst_element_get_bus(element: Pointer): Pointer?

    fun gst_bus_timed_pop_filtered(bus: Pointer, timeout: Long, types: Int): Pointer?

    fun gst_message_parse_error(
        message: Pointer,
        error: PointerByReference,
        debug: PointerByReference,
    )

    fun gst_element_factory_find(name: String): Pointer?

    fun gst_object_unref(target: Pointer)

    fun gst_mini_object_unref(target: Pointer)

    fun gst_buffer_new_allocate(allocator: Pointer?, size: Long, params: Pointer?): Pointer?

    fun gst_buffer_map(buffer: Pointer, info: Pointer, flags: Int): Boolean

    fun gst_buffer_unmap(buffer: Pointer, info: Pointer)

    fun gst_sample_get_buffer(sample: Pointer): Pointer?

    fun gst_sample_get_caps(sample: Pointer): Pointer?

    fun gst_caps_to_string(caps: Pointer): Pointer?
}

/** libgstapp-1.0, which moves buffers between the JVM and a pipeline. */
internal interface GstAppLibrary : Library {
    fun gst_app_src_push_buffer(source: Pointer, buffer: Pointer): Int

    fun gst_app_src_end_of_stream(source: Pointer): Int

    fun gst_app_sink_try_pull_sample(sink: Pointer, timeout: Long): Pointer?
}

/** libglib-2.0, which owns the strings and errors GStreamer hands back. */
internal interface GLibLibrary : Library {
    fun g_free(memory: Pointer?)

    fun g_error_free(error: Pointer)
}

/** kernel32, for where Windows looks for the runtime's DLLs. Null restores the default search. */
internal interface Kernel32Library : Library {
    fun SetDllDirectoryW(directory: WString?): Boolean
}

/** The C values and struct offsets the bridge uses, from GStreamer's 1.x headers. */
internal object GstConstants {
    /** GST_STATE_NULL: everything released. */
    const val STATE_NULL = 1

    /** GST_STATE_PLAYING: data flows. */
    const val STATE_PLAYING = 4

    /** GST_STATE_CHANGE_FAILURE: gst_element_set_state couldn't reach the state. */
    const val STATE_CHANGE_FAILURE = 0

    /** GST_MESSAGE_EOS. */
    const val MESSAGE_EOS = 1

    /** GST_MESSAGE_ERROR. */
    const val MESSAGE_ERROR = 2

    /** GST_MAP_READ. */
    const val MAP_READ = 1

    /** GST_MAP_WRITE. */
    const val MAP_WRITE = 2

    /** GST_FLOW_OK. */
    const val FLOW_OK = 0

    /** GST_CLOCK_TIME_NONE, an unset timestamp. */
    const val CLOCK_TIME_NONE = -1L

    /** sizeof(GstMiniObject), which starts every buffer and message. */
    private const val MINI_OBJECT_SIZE = 64L

    /** GstMessage.type, after the mini object. */
    const val MESSAGE_TYPE_OFFSET = MINI_OBJECT_SIZE

    /** GstBuffer.pts, after the mini object and the pool pointer. */
    const val BUFFER_PTS_OFFSET = MINI_OBJECT_SIZE + 8

    /** GstBuffer.dts. */
    const val BUFFER_DTS_OFFSET = BUFFER_PTS_OFFSET + 8

    /** GstBuffer.duration. */
    const val BUFFER_DURATION_OFFSET = BUFFER_DTS_OFFSET + 8

    /** GstBuffer.offset: for a camera's frames, the frame's number where its source counts. */
    const val BUFFER_OFFSET_OFFSET = BUFFER_DURATION_OFFSET + 8

    /** GST_BUFFER_OFFSET_NONE, an unset offset. */
    const val BUFFER_OFFSET_NONE = -1L

    /** sizeof(GstMapInfo): memory, flags, data, size, maxsize, and eight pointers of padding. */
    const val MAP_INFO_SIZE = 104L

    /** GstMapInfo.data. */
    const val MAP_INFO_DATA_OFFSET = 16L

    /** GstMapInfo.size. */
    const val MAP_INFO_SIZE_OFFSET = 24L

    /** GError.message, after its domain and code. */
    const val ERROR_MESSAGE_OFFSET = 8L
}
