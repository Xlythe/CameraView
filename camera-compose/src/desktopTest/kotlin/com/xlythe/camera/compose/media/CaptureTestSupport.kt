package com.xlythe.camera.compose.media

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.lang.reflect.Proxy
import kotlin.concurrent.thread

/** Nanoseconds in a second, GStreamer's clock unit. */
internal const val NANOS_PER_SECOND = 1_000_000_000L

/** Nanoseconds in a millisecond. */
internal const val NANOS_PER_MILLI = 1_000_000L

/**
 * A camera made of `videotestsrc`, live on the system clock, handing each frame to [hub] from a
 * thread of its own, as the desktop camera's pipeline does. No device is opened.
 */
internal class SyntheticCamera(
    /** The media runtime. */
    private val runtime: MediaRuntime,
    /** Where the frames go. */
    private val hub: FrameHub,
    /** The frame width. */
    width: Int = 640,
    /** The frame height. */
    height: Int = 360,
    /** Frames a second. */
    fps: Int = 30,
    /** videotestsrc's pattern. */
    pattern: String = "smpte",
    /** The pixel format. */
    format: String = "BGRA",
    /** Sees each frame and its capture time before the hub does, on the camera's thread. */
    private val observer: (MediaSample, Long) -> Unit = { _, _ -> },
) : AutoCloseable {
    /** The camera's pipeline. */
    val pipeline: MediaPipeline = runtime.pipeline(
        "videotestsrc name=src is-live=true pattern=$pattern ! " +
            "video/x-raw,format=$format,width=$width,height=$height,framerate=$fps/1 ! " +
            "appsink name=frames sync=false max-buffers=2 drop=true",
    )

    /** Whether frames go on to the hub; false stands in for a camera that's been unplugged. */
    @Volatile
    var delivering = true

    /** Whether the pump runs. */
    @Volatile
    private var running = true

    /** Frames handed to the hub. */
    @Volatile
    var delivered = 0
        private set

    /** Pulls frames and hands them on. */
    private val pump: Thread

    init {
        runtime.useSystemClock(pipeline)
        check(pipeline.play()) { "The synthetic camera didn't start" }
        val sink = pipeline.appSink("frames")
        pump = thread(name = "synthetic-camera") {
            while (running) {
                val sample = sink.pull(NANOS_PER_SECOND / 20) ?: continue
                sample.use {
                    val capture = runtime.baseTime(pipeline) + runtime.ptsOf(it)
                    observer(it, capture)
                    if (delivering) {
                        hub.deliver(pipeline, it)
                        delivered++
                    }
                }
            }
        }
    }

    /** Sets a property of the videotestsrc, such as its pattern. */
    fun set(property: String, value: String) = pipeline.set("src", property, value)

    override fun close() {
        running = false
        pump.join()
        pipeline.close()
        hub.clear()
    }
}

/**
 * Makes camera frames from pixels made in the JVM: [pixels] go through an appsrc and come out of
 * an appsink as GStreamer's own buffer, as a camera's do.
 */
internal fun syntheticFrame(
    runtime: MediaRuntime,
    width: Int,
    height: Int,
    format: String,
    pixels: ByteArray,
): CameraFrame {
    runtime.pipeline(
        "appsrc name=in format=time caps=video/x-raw,format=$format,width=$width,height=$height," +
            "framerate=30/1 ! appsink name=out sync=false",
    ).use { pipeline ->
        val source = pipeline.appSource("in")
        check(pipeline.play())
        source.push(pixels.size.toLong(), 0, NANOS_PER_SECOND / 30) { it.write(0, pixels, 0, pixels.size) }
        val sample = pipeline.appSink("out").pull(5 * NANOS_PER_SECOND)
            ?: throw IllegalStateException("No frame came out")
        // Retained past the pipeline, as the hub retains a camera's frames past their pull.
        val frame = CameraFrame(runtime, runtime.retain(sample), runtime.clockNanos())
        sample.close()
        return frame
    }
}

/**
 * BGRA pixels with a different colour in each quadrant and a white mark near the top-left corner,
 * so any turn or mirror of them is told from any other.
 */
internal fun quadrants(width: Int, height: Int): ByteArray {
    val pixels = ByteArray(width * height * 4)
    for (y in 0 until height) {
        for (x in 0 until width) {
            val (r, g, b) = quadrantColour(x, y, width, height)
            val offset = (y * width + x) * 4
            pixels[offset] = b.toByte()
            pixels[offset + 1] = g.toByte()
            pixels[offset + 2] = r.toByte()
            pixels[offset + 3] = 255.toByte()
        }
    }
    return pixels
}

/** The RGB of [quadrants]' pixel (x, y). */
internal fun quadrantColour(x: Int, y: Int, width: Int, height: Int): Triple<Int, Int, Int> {
    if (x in width / 16 until width / 4 && y in height / 16 until height / 4) return Triple(255, 255, 255)
    val right = x >= width / 2
    val bottom = y >= height / 2
    return when {
        !right && !bottom -> Triple(220, 30, 30)
        right && !bottom -> Triple(30, 200, 40)
        !right && bottom -> Triple(30, 40, 220)
        else -> Triple(230, 210, 20)
    }
}

/**
 * Where the pixel shown at (x, y) of a [width] x [height] upright picture comes from in a frame
 * that [geometry] turns and mirrors, after its crop: the inverse of rotating clockwise and then
 * mirroring left to right.
 */
internal fun sourceOf(x: Int, y: Int, width: Int, height: Int, geometry: CaptureGeometry): Pair<Int, Int> {
    // Undo the mirror, which happens after the turn.
    val ux = if (geometry.mirrored) width - 1 - x else x
    // Undo a clockwise turn of the crop, whose upright size is width x height.
    return when (geometry.rotationDegrees) {
        0 -> ux to y
        90 -> y to (width - 1 - ux)
        180 -> (width - 1 - ux) to (height - 1 - y)
        else -> (height - 1 - y) to ux
    }
}

/** The GStreamer functions the tests read decoded timestamps with. */
internal interface GstTestLibrary : Library {
    fun gst_sample_get_segment(sample: Pointer): Pointer?

    fun gst_segment_to_running_time(segment: Pointer, format: Int, position: Long): Long
}

/** [runtime]'s test bindings, from the very library it loaded. */
internal fun testBindings(runtime: MediaRuntime): GstTestLibrary {
    val library = (Proxy.getInvocationHandler(runtime.gst) as Library.Handler).nativeLibrary
    return Native.load(library.file?.path ?: library.name, GstTestLibrary::class.java)
}

/** GST_FORMAT_TIME. */
internal const val FORMAT_TIME = 3

/** [sample]'s running time: where it plays in the file, edit lists applied. */
internal fun runningTime(runtime: MediaRuntime, bindings: GstTestLibrary, sample: MediaSample): Long {
    val segment = bindings.gst_sample_get_segment(sample.checkOpen())
        ?: throw IllegalStateException("A sample with no segment")
    return bindings.gst_segment_to_running_time(segment, FORMAT_TIME, runtime.ptsOf(sample))
}
