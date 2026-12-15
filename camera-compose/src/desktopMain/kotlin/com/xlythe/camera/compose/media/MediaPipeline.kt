package com.xlythe.camera.compose.media

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference

/** How a pipeline's run ended. */
internal sealed interface PipelineEnd {
    /** Every element drained its data: a file being written is complete. */
    data object EndOfStream : PipelineEnd

    /** An element failed. */
    data class Failed(
        /** GStreamer's message. */
        val message: String,
        /** The element's details, for logs. */
        val details: String?,
    ) : PipelineEnd

    /** Neither happened in time. */
    data object TimedOut : PipelineEnd
}

/**
 * A GStreamer pipeline, owned by whoever built it with [MediaRuntime.pipeline]. [close] stops it
 * and releases it and every element taken from it; nothing is left for the garbage collector.
 *
 * Its methods, and those of the [AppSource]s and [AppSink]s taken from it, may be called from any
 * thread, but not while [close] runs: the owner stops using them first. After [close] they throw
 * [IllegalStateException].
 */
internal class MediaPipeline internal constructor(
    /** The runtime that built it. */
    private val runtime: MediaRuntime,
    /** The pipeline; null once closed. */
    private var handle: Pointer?,
) : AutoCloseable {
    /** The elements taken by name, each holding a reference that [close] releases. */
    private val elements = mutableMapOf<String, Pointer>()

    /** Whether [close] has run. */
    val isClosed: Boolean
        get() = synchronized(this) { handle == null }

    /** Sets [property] of the element [name] from its string form, as launch syntax would. */
    fun set(name: String, property: String, value: String) {
        runtime.gst.gst_util_set_object_arg(element(name), property, value)
    }

    /**
     * Sets [property] of the pipeline itself from its string form, for a pipeline that is one
     * element, such as playbin.
     */
    fun setOwn(property: String, value: String) {
        runtime.gst.gst_util_set_object_arg(checkOpen(), property, value)
    }

    /** The appsrc named [name], for pushing buffers in. */
    fun appSource(name: String): AppSource = AppSource(this, runtime, element(name))

    /** The appsink named [name], for pulling samples out. */
    fun appSink(name: String): AppSink = AppSink(this, runtime, element(name))

    /** Starts the data flowing. False means an element refused, which [awaitEnd] then explains. */
    fun play(): Boolean {
        val result = runtime.gst.gst_element_set_state(checkOpen(), GstConstants.STATE_PLAYING)
        return result != GstConstants.STATE_CHANGE_FAILURE
    }

    /**
     * Waits up to [timeoutNanos] for the pipeline to finish or fail. A muxer writes its file's
     * index only once the end of stream reaches it, so a recording is complete only after
     * [PipelineEnd.EndOfStream].
     */
    fun awaitEnd(timeoutNanos: Long): PipelineEnd {
        val gst = runtime.gst
        val bus = gst.gst_element_get_bus(checkOpen()) ?: return PipelineEnd.TimedOut
        try {
            val message = gst.gst_bus_timed_pop_filtered(
                bus,
                timeoutNanos,
                GstConstants.MESSAGE_EOS or GstConstants.MESSAGE_ERROR,
            ) ?: return PipelineEnd.TimedOut
            try {
                if (message.getInt(GstConstants.MESSAGE_TYPE_OFFSET) == GstConstants.MESSAGE_EOS) {
                    return PipelineEnd.EndOfStream
                }
                val error = PointerByReference()
                val debug = PointerByReference()
                gst.gst_message_parse_error(message, error, debug)
                return PipelineEnd.Failed(
                    error.value?.let(runtime::takeError).orEmpty(),
                    runtime.takeString(debug.value),
                )
            } finally {
                gst.gst_mini_object_unref(message)
            }
        } finally {
            gst.gst_object_unref(bus)
        }
    }

    /** Stops the pipeline and releases it and its elements. Closing again does nothing. */
    override fun close() {
        val pipeline: Pointer
        val taken: List<Pointer>
        synchronized(this) {
            pipeline = handle ?: return
            handle = null
            taken = elements.values.toList()
            elements.clear()
        }
        val gst = runtime.gst
        gst.gst_element_set_state(pipeline, GstConstants.STATE_NULL)
        taken.forEach(gst::gst_object_unref)
        gst.gst_object_unref(pipeline)
    }

    /** The element [name], looked up once and held until [close]. */
    internal fun element(name: String): Pointer = synchronized(this) {
        val pipeline = checkOpen()
        elements.getOrPut(name) {
            runtime.gst.gst_bin_get_by_name(pipeline, name)
                ?: throw IllegalArgumentException("The pipeline has no element named $name")
        }
    }

    /** The pipeline, or an [IllegalStateException] once it's closed. */
    internal fun checkOpen(): Pointer = synchronized(this) {
        handle ?: throw IllegalStateException("The pipeline is closed")
    }
}

/** An appsrc: buffers made in the JVM go into the pipeline here. */
internal class AppSource internal constructor(
    /** The pipeline it belongs to, which owns its reference. */
    private val pipeline: MediaPipeline,
    /** The runtime. */
    private val runtime: MediaRuntime,
    /** The element. */
    private val element: Pointer,
) {
    /**
     * Pushes a buffer of [size] bytes, timestamped [ptsNanos] and lasting [durationNanos]. [fill]
     * writes the bytes straight into the buffer's native memory, so they're copied once, there.
     *
     * @return GStreamer's flow result: 0 when the buffer was accepted, negative once the pipeline
     *   is flushing, at its end, or failed
     */
    fun push(size: Long, ptsNanos: Long, durationNanos: Long, fill: (Pointer) -> Unit): Int {
        pipeline.checkOpen()
        val gst = runtime.gst
        val buffer = gst.gst_buffer_new_allocate(null, size, null)
            ?: throw OutOfMemoryError("GStreamer couldn't allocate $size bytes")
        val info = Memory(GstConstants.MAP_INFO_SIZE)
        if (!gst.gst_buffer_map(buffer, info, GstConstants.MAP_WRITE)) {
            gst.gst_mini_object_unref(buffer)
            throw IllegalStateException("GStreamer couldn't map a new buffer")
        }
        try {
            fill(info.getPointer(GstConstants.MAP_INFO_DATA_OFFSET))
        } catch (e: Throwable) {
            gst.gst_buffer_unmap(buffer, info)
            gst.gst_mini_object_unref(buffer)
            throw e
        }
        gst.gst_buffer_unmap(buffer, info)
        buffer.setLong(GstConstants.BUFFER_PTS_OFFSET, ptsNanos)
        buffer.setLong(GstConstants.BUFFER_DTS_OFFSET, GstConstants.CLOCK_TIME_NONE)
        buffer.setLong(GstConstants.BUFFER_DURATION_OFFSET, durationNanos)
        // The source takes the buffer's reference, whatever it returns.
        return runtime.app.gst_app_src_push_buffer(element, buffer)
    }

    /**
     * Pushes [sample] as it is: its buffer, with its timestamps and flags, its caps, and, where
     * the appsrc was made with `handle-segment-change=true`, its segment. The sample stays the
     * caller's.
     *
     * @return GStreamer's flow result, as [push] gives it
     */
    fun push(sample: MediaSample): Int {
        pipeline.checkOpen()
        return runtime.capture.app.gst_app_src_push_sample(element, sample.checkOpen())
    }

    /** Says no more buffers follow, so the elements after it can drain and finish. */
    fun endOfStream(): Int {
        pipeline.checkOpen()
        return runtime.app.gst_app_src_end_of_stream(element)
    }
}

/** An appsink: the pipeline's buffers come out to the JVM here. */
internal class AppSink internal constructor(
    /** The pipeline it belongs to, which owns its reference. */
    private val pipeline: MediaPipeline,
    /** The runtime. */
    private val runtime: MediaRuntime,
    /** The element. */
    private val element: Pointer,
) {
    /**
     * The next sample, waiting up to [timeoutNanos] for it, or null when none came in time or the
     * stream ended. The caller closes the sample.
     */
    fun pull(timeoutNanos: Long): MediaSample? {
        pipeline.checkOpen()
        val sample = runtime.app.gst_app_sink_try_pull_sample(element, timeoutNanos) ?: return null
        return MediaSample(runtime, sample)
    }
}

/**
 * A sample from an [AppSink]: a buffer and the caps that describe it. [read] gives its bytes where
 * GStreamer keeps them, without copying them into the JVM. [close] releases it.
 */
internal class MediaSample internal constructor(
    /** The runtime. */
    private val runtime: MediaRuntime,
    /** The sample; null once closed. */
    private var handle: Pointer?,
) : AutoCloseable {
    /** The caps, in GStreamer's string form, such as `video/x-raw, format=(string)BGRA, ...`. */
    val caps: String by lazy {
        val gst = runtime.gst
        val caps = gst.gst_sample_get_caps(checkOpen())
        caps?.let { runtime.takeString(gst.gst_caps_to_string(it)) }.orEmpty()
    }

    /**
     * Maps the buffer for reading and hands [block] its address and size. The address is valid
     * only inside [block].
     */
    fun <T> read(block: (data: Pointer, size: Long) -> T): T {
        val gst = runtime.gst
        val buffer = gst.gst_sample_get_buffer(checkOpen())
            ?: throw IllegalStateException("The sample has no buffer")
        val info = Memory(GstConstants.MAP_INFO_SIZE)
        check(gst.gst_buffer_map(buffer, info, GstConstants.MAP_READ)) {
            "GStreamer couldn't map the buffer"
        }
        try {
            return block(
                info.getPointer(GstConstants.MAP_INFO_DATA_OFFSET),
                info.getLong(GstConstants.MAP_INFO_SIZE_OFFSET),
            )
        } finally {
            gst.gst_buffer_unmap(buffer, info)
        }
    }

    /** Releases the sample. Closing again does nothing. */
    override fun close() {
        val sample = synchronized(this) {
            handle.also { handle = null }
        } ?: return
        runtime.gst.gst_mini_object_unref(sample)
    }

    /** The sample, or an [IllegalStateException] once it's closed. */
    internal fun checkOpen(): Pointer = synchronized(this) {
        handle ?: throw IllegalStateException("The sample is closed")
    }
}
