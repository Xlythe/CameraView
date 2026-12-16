package com.xlythe.camera.compose.media

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import java.lang.reflect.Proxy

/**
 * The functions of libgstreamer-1.0 that playback and thumbnails call, beyond the bridge's own in
 * [GstLibrary]. Bound to the library [MediaRuntime] already loaded, from the same file.
 */
internal interface GstPlaybackLibrary : Library {
    fun gst_element_seek_simple(element: Pointer, format: Int, flags: Int, position: Long): Boolean

    fun gst_element_query_position(element: Pointer, format: Int, position: LongByReference): Boolean

    fun gst_element_query_duration(element: Pointer, format: Int, duration: LongByReference): Boolean

    fun gst_element_get_state(
        element: Pointer,
        state: IntByReference?,
        pending: IntByReference?,
        timeout: Long,
    ): Int
}

/** The functions of libgstapp-1.0 that playback calls, beyond [GstAppLibrary]'s. */
internal interface GstAppPlaybackLibrary : Library {
    fun gst_app_sink_try_pull_preroll(sink: Pointer, timeout: Long): Pointer?

    /** Copies [callbacks]; the functions they point to must outlive the appsink's stream. */
    fun gst_app_sink_set_callbacks(
        sink: Pointer,
        callbacks: AppSinkCallbacks,
        userData: Pointer?,
        notify: Pointer?,
    )
}

/** One of an appsink's callbacks, called on the streaming thread; returns a GstFlowReturn. */
internal fun interface AppSinkCallback : Callback {
    fun invoke(sink: Pointer, userData: Pointer?): Int
}

/**
 * GstAppSinkCallbacks, as GStreamer 1.24 lays it out: what an appsink calls as data reaches it.
 * The members playback doesn't use stay null.
 */
@Structure.FieldOrder(
    "eos", "newPreroll", "newSample", "newEvent", "proposeAllocation", "reserved0", "reserved1",
)
internal class AppSinkCallbacks : Structure() {
    /** Called at the end of the stream; unused, as the bus says so. */
    @JvmField
    var eos: Pointer? = null

    /** Called once a frame is prerolled: the one a paused pipeline shows. */
    @JvmField
    var newPreroll: AppSinkCallback? = null

    /** Called once a frame is rendered: each one a playing pipeline shows. */
    @JvmField
    var newSample: AppSinkCallback? = null

    /** Called for a serialized event; unused. */
    @JvmField
    var newEvent: Pointer? = null

    /** Called for an allocation query; unused. */
    @JvmField
    var proposeAllocation: Pointer? = null

    /** GStreamer's reserved space, which stays null. */
    @JvmField
    var reserved0: Pointer? = null

    /** GStreamer's reserved space, which stays null. */
    @JvmField
    var reserved1: Pointer? = null
}

/** The playback bindings for one [MediaRuntime]. */
internal class PlaybackBindings private constructor(
    /** libgstreamer-1.0's playback functions. */
    val gst: GstPlaybackLibrary,
    /** libgstapp-1.0's playback functions. */
    val app: GstAppPlaybackLibrary,
) {
    companion object {
        /** Guards [bound]. */
        private val lock = Any()

        /** The bindings made for each runtime; in practice one, as there's one runtime a process. */
        private val bound = mutableMapOf<MediaRuntime, PlaybackBindings>()

        /** [runtime]'s playback bindings, made on first use. */
        fun of(runtime: MediaRuntime): PlaybackBindings = synchronized(lock) {
            bound.getOrPut(runtime) {
                PlaybackBindings(
                    Native.load(libraryOf(runtime.gst), GstPlaybackLibrary::class.java, OPTIONS),
                    Native.load(libraryOf(runtime.app), GstAppPlaybackLibrary::class.java, OPTIONS),
                )
            }
        }

        /** The file, or the name for the dynamic linker, that [binding] was loaded from. */
        private fun libraryOf(binding: Library): String {
            val library = (Proxy.getInvocationHandler(binding) as Library.Handler).nativeLibrary
            return library.file?.path ?: library.name
        }

        /** Strings as UTF-8, as [MediaRuntime] binds its own. */
        private val OPTIONS = mapOf(Library.OPTION_STRING_ENCODING to "UTF-8")
    }
}

/** This runtime's playback bindings. */
internal val MediaRuntime.playback: PlaybackBindings
    get() = PlaybackBindings.of(this)

/** GStreamer's values that playback passes, beyond [GstConstants]. */
internal object PlaybackConstants {
    /** GST_STATE_READY: stopped, with every element reset. */
    const val STATE_READY = 2

    /** GST_STATE_PAUSED: prerolled on a frame, with the clock stopped. */
    const val STATE_PAUSED = 3

    /** GST_STATE_CHANGE_SUCCESS. */
    const val STATE_CHANGE_SUCCESS = 1

    /** GST_STATE_CHANGE_NO_PREROLL: a live source, which this never plays. */
    const val STATE_CHANGE_NO_PREROLL = 3

    /** GST_FORMAT_TIME: nanoseconds. */
    const val FORMAT_TIME = 3

    /** GST_SEEK_FLAG_FLUSH: drops what's queued, so the new position shows at once. */
    const val SEEK_FLUSH = 1

    /** GST_SEEK_FLAG_ACCURATE: lands on the exact time, decoding from the key frame before it. */
    const val SEEK_ACCURATE = 2

    /** GST_FLOW_OK: the stream goes on. */
    const val FLOW_OK = 0
}

/**
 * Pauses [pipeline] and waits up to [timeoutNanos] for it to preroll on its first frame. False
 * where an element refused or it didn't preroll in time, which the bus then explains.
 */
internal fun MediaRuntime.preroll(pipeline: MediaPipeline, timeoutNanos: Long): Boolean {
    val element = pipeline.checkOpen()
    if (gst.gst_element_set_state(element, PlaybackConstants.STATE_PAUSED) ==
        GstConstants.STATE_CHANGE_FAILURE
    ) {
        return false
    }
    return awaitState(pipeline, timeoutNanos)
}

/**
 * Waits up to [timeoutNanos] for [pipeline]'s state change, or the preroll after a flushing seek,
 * to finish. False where it failed or took longer.
 */
internal fun MediaRuntime.awaitState(pipeline: MediaPipeline, timeoutNanos: Long): Boolean {
    val result = playback.gst.gst_element_get_state(pipeline.checkOpen(), null, null, timeoutNanos)
    return result == PlaybackConstants.STATE_CHANGE_SUCCESS ||
        result == PlaybackConstants.STATE_CHANGE_NO_PREROLL
}

/** How [pipeline]'s last state change stands, without waiting: a GST_STATE_CHANGE_ value. */
internal fun MediaRuntime.stateChange(pipeline: MediaPipeline): Int =
    playback.gst.gst_element_get_state(pipeline.checkOpen(), null, null, 0)

/**
 * Takes [pipeline] down to READY, which resets every element, and prerolls it again from the
 * start, waiting up to [timeoutNanos]. False where it didn't preroll in time.
 */
internal fun MediaRuntime.restart(pipeline: MediaPipeline, timeoutNanos: Long): Boolean {
    gst.gst_element_set_state(pipeline.checkOpen(), PlaybackConstants.STATE_READY)
    return preroll(pipeline, timeoutNanos)
}

/** Moves [pipeline] to [nanos], landing on that exact frame. False where it refused. */
internal fun MediaRuntime.seek(pipeline: MediaPipeline, nanos: Long): Boolean =
    playback.gst.gst_element_seek_simple(
        pipeline.checkOpen(), PlaybackConstants.FORMAT_TIME,
        PlaybackConstants.SEEK_FLUSH or PlaybackConstants.SEEK_ACCURATE, nanos)

/** Where [pipeline] is, in nanoseconds, or null where it can't say yet. */
internal fun MediaRuntime.positionNanos(pipeline: MediaPipeline): Long? {
    val position = LongByReference()
    val known = playback.gst.gst_element_query_position(
        pipeline.checkOpen(), PlaybackConstants.FORMAT_TIME, position)
    return position.value.takeIf { known && it >= 0 }
}

/** How long [pipeline]'s media runs, in nanoseconds, or null where it can't say. */
internal fun MediaRuntime.durationNanos(pipeline: MediaPipeline): Long? {
    val duration = LongByReference()
    val known = playback.gst.gst_element_query_duration(
        pipeline.checkOpen(), PlaybackConstants.FORMAT_TIME, duration)
    return duration.value.takeIf { known && it >= 0 }
}

/**
 * The frame the appsink [name] of [pipeline] prerolled on, waiting up to [timeoutNanos], or null
 * where none came. Each preroll is handed out once. The caller closes the sample.
 */
internal fun MediaRuntime.prerollSample(pipeline: MediaPipeline, name: String, timeoutNanos: Long): MediaSample? {
    val sample = playback.app.gst_app_sink_try_pull_preroll(pipeline.element(name), timeoutNanos)
        ?: return null
    return MediaSample(this, sample)
}

/**
 * Hands each frame the appsink [sink] prerolls on or renders to [frame], on the streaming thread
 * that brings it, as soon as it's there. The caller holds the callbacks this returns until the
 * pipeline is closed, as GStreamer keeps only the functions' addresses.
 *
 * Pulling frames from another thread instead loses a paused seek's frame now and then: pulling a
 * sample drops the preroll waiting beside it, so a preroll that comes between a pull of the
 * preroll and a pull of a sample is never seen. Here each is pulled by the thread that brought
 * it, before any other can come.
 */
internal fun MediaRuntime.handFrames(sink: Pointer, frame: (MediaSample) -> Unit): AppSinkCallbacks {
    fun hand(sample: Pointer?): Int {
        try {
            sample?.let { MediaSample(this, it) }?.use(frame)
        } catch (e: RuntimeException) {
            // A frame that couldn't be copied is skipped; the stream goes on.
        }
        return PlaybackConstants.FLOW_OK
    }
    val callbacks = AppSinkCallbacks().apply {
        newPreroll = AppSinkCallback { appsink, _ ->
            hand(playback.app.gst_app_sink_try_pull_preroll(appsink, 0))
        }
        newSample = AppSinkCallback { appsink, _ -> hand(app.gst_app_sink_try_pull_sample(appsink, 0)) }
    }
    playback.app.gst_app_sink_set_callbacks(sink, callbacks, null, null)
    return callbacks
}
