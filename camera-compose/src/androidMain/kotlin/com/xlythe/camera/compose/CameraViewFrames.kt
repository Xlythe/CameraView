package com.xlythe.camera.compose

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import androidx.annotation.MainThread
import androidx.annotation.WorkerThread
import androidx.core.content.ContextCompat
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.FrameStream
import com.xlythe.view.camera.MotionStream
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * The frames of [view]'s camera, through camera-view's own frame analysis, which every backend
 * streams: YUV planes on a thread of camera-view's, the newest when the analyzer is free, turned
 * and mirrored as the preview is. They're read through the frame's planes, which every frame has,
 * as the old camera API's below API 23 come without an image. They're handed over as they come
 * where they're as asked, and converted or scaled where they aren't.
 *
 * Each shows what the preview's frames show. A backend may stream analysis in another shape than
 * its preview, as Camera2 streams 4:3 under a phone's wider preview, and each of a camera's
 * streams is the middle of what its sensor reads in that stream's shape; so a frame of another
 * shape is cut to the middle of it in the preview's, and frame coordinates are the preview's.
 */
internal class CameraViewFrames(
    /** Where the camera permission is checked. */
    private val context: Context,
    /** The view whose camera streams the frames. */
    private val view: CameraView,
    /** The size of the preview's frames now, or null before they're known. From any thread. */
    private val previewBuffer: () -> Resolution?,
    /**
     * Told on the main thread as analysis takes the camera's frames, before it starts, and as it
     * gives them back, after it stops: camera-view hands them to one reader at a time.
     */
    private val onTaken: (Boolean) -> Unit,
) : FrameSource {
    /** The main thread, where camera-view is driven. */
    private val main = Handler(Looper.getMainLooper())

    /** The analysis running on [view], if any. Main thread only. */
    private var running: Analysis? = null

    override fun start(options: FrameOptions, sink: FrameSink): AutoCloseable {
        val analysis = Analysis(options, sink, previewBuffer)
        onMain { begin(analysis) }
        return AutoCloseable { onMain { end(analysis) } }
    }

    @MainThread
    private fun begin(analysis: Analysis) {
        if (analysis.ended) return
        running?.let { end(it) }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED || !view.isOpen) {
            return
        }
        // Given back by end, or straight away where camera-view won't start.
        onTaken(true)
        val params = FrameStream.Params().setImageFormat(ImageFormat.YUV_420_888)
        analysis.options.maxDimension?.let { params.setMaxSize(Size(it, it)) }
        val started = try {
            view.startFrameAnalysis(analysis, params)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "camera-view wouldn't analyze frames", e)
            false
        }
        if (started) {
            running = analysis
            if (analysis.options.motion) analysis.moving = startMotion(analysis)
        } else {
            Log.w(TAG, "This camera streams no frames to analyze now")
            onTaken(false)
        }
    }

    /**
     * Starts camera-view's motion stream into [analysis]'s sink, in the frames' axes and on their
     * clock, and says whether it started: not where the device has no gyroscope or
     * accelerometer, or the app runs a motion stream of its own on this view.
     */
    @MainThread
    private fun startMotion(analysis: Analysis): Boolean = try {
        view.startMotionStream { sample -> analysis.onMotion(sample) }
    } catch (e: IllegalStateException) {
        Log.w(TAG, "camera-view wouldn't stream the camera's motion", e)
        false
    }

    @MainThread
    private fun end(analysis: Analysis) {
        analysis.ended = true
        if (running !== analysis) return
        running = null
        if (analysis.moving) view.stopMotionStream()
        analysis.moving = false
        view.stopFrameAnalysis()
        onTaken(false)
    }

    /** Runs [action] on the main thread: now, from there, or posted, from elsewhere. */
    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post(action)
    }

    /** One start, from camera-view's frames to the sink. */
    private class Analysis(
        /** What the analyzer asked for. */
        val options: FrameOptions,
        /** Where frames go. */
        private val sink: FrameSink,
        /** The size of the preview's frames now, or null before they're known. */
        private val previewBuffer: () -> Resolution?,
    ) : FrameStream.Analyzer {
        /** Whether it was closed, after which it's never started. Main thread only. */
        var ended = false

        /** Whether it started camera-view's motion stream, to stop with it. Main thread only. */
        var moving = false

        /** Converts or scales frames that aren't as asked. camera-view's thread only. */
        private val reshaper = FrameReshaper(options)

        /** The planes' bytes, where a frame is converted. camera-view's thread only. */
        private var copies = arrayOf(ByteArray(0), ByteArray(0), ByteArray(0))

        @WorkerThread
        override fun onFrame(frame: FrameStream.Frame) {
            val window = previewWindow(frame.width, frame.height, previewBuffer())
            val planes = frame.planes.map { YuvPlane(it.buffer, it.rowStride, it.pixelStride) }
            val whole = window.width == frame.width && window.height == frame.height
            sink.onFrame(cameraFrameOf(
                frame.format, window.width, window.height, frame.timestamp,
                if (whole) planes else planes.inWindow(window), frame.rotationDegrees,
                frame.isMirrored, reshaper, detailsOf(frame)) { index, size ->
                if (copies[index].size < size) copies[index] = ByteArray(size)
                copies[index]
            })
        }

        /** Hands a reading of camera-view's motion stream, already in the sensor's axes, on. */
        @WorkerThread
        fun onMotion(sample: MotionStream.Sample) {
            motionSampleOf(sample)?.let(sink::onMotion)
        }
    }

    private companion object {
        /** The log's tag. */
        const val TAG = "CameraViewFrames"
    }
}

/**
 * [sample], one of camera-view's motion readings, in the sensor's axes and on the frames' clock,
 * for [FrameSink.onMotion], or null for a kind the analyzer isn't given: lens shifts.
 */
internal fun motionSampleOf(sample: MotionStream.Sample): MotionSample? {
    val type = when (sample.type) {
        MotionStream.Sample.TYPE_GYROSCOPE -> MotionType.ROTATION_RATE
        MotionStream.Sample.TYPE_ACCELEROMETER -> MotionType.ACCELERATION
        else -> return null
    }
    val values = sample.values
    if (values.size < 3) return null
    return MotionSample(
        type, sample.getTimestamp(TimeUnit.NANOSECONDS), values[0], values[1], values[2])
}

/**
 * What camera-view's camera noted of [frame] as it captured it: the exposure, ISO and focus its
 * capture result gave, where the backend's camera reports each frame's, and the frame's place
 * among all it captured, where the backend counts them. Waits a few frames' time at most for a
 * result that comes after its frame.
 */
@WorkerThread
internal fun detailsOf(frame: FrameStream.Frame): FrameDetails {
    val readings = frame.readingsForLibrary
    return FrameDetails(
        exposureTimeNanos = readings?.getExposureTime(TimeUnit.NANOSECONDS)?.takeIf { it > 0 },
        iso = readings?.iso?.takeIf { it > 0 },
        focusDistanceDiopters = readings?.focusDistance?.takeIf { !it.isNaN() },
        sequence = frame.sequenceForLibrary,
    )
}

/** A part of a frame, in its pixels: [width] by [height] from [left], [top]. */
internal data class FrameWindow(
    /** Its left edge. */
    val left: Int,
    /** Its top edge. */
    val top: Int,
    /** Its width. */
    val width: Int,
    /** Its height. */
    val height: Int,
)

/**
 * The part of a [width] by [height] analysis frame that the preview's frames, [preview] in size,
 * show: all of it where the two are one shape, and the middle of it in the preview's shape
 * otherwise, its edges on even pixels, where 4:2:0's colour samples start. Shapes two hundredths
 * or less apart are one: a frame scaled from the preview's own rounds its sides.
 */
internal fun previewWindow(width: Int, height: Int, preview: Resolution?): FrameWindow {
    val whole = FrameWindow(0, 0, width, height)
    if (preview == null || width <= 0 || height <= 0) return whole
    // The preview's shape as the frame lies, which is the sensor's way round for both.
    val long = maxOf(preview.width, preview.height).toFloat()
    val short = minOf(preview.width, preview.height).toFloat()
    val shape = if (width >= height) long / short else short / long
    val frameShape = width.toFloat() / height
    if (abs(frameShape / shape - 1f) <= SAME_SHAPE) return whole
    return if (frameShape > shape) {
        val cut = (height * shape).toInt() and 1.inv()
        FrameWindow(((width - cut) / 2) and 1.inv(), 0, cut, height)
    } else {
        val cut = (width / shape).toInt() and 1.inv()
        FrameWindow(0, ((height - cut) / 2) and 1.inv(), width, cut)
    }
}

/** How far apart two shapes may be, as a share, and be one. */
private const val SAME_SHAPE = 0.02f

/** These three 4:2:0 planes as [window] of their frame: each plane's part of it. */
internal fun List<YuvPlane>.inWindow(window: FrameWindow): List<YuvPlane> {
    return mapIndexed { index, plane ->
        // The colour planes have a sample for each two pixels each way.
        val step = if (index == 0) 1 else 2
        plane.window(
            window.left / step, window.top / step,
            (window.width + step - 1) / step, (window.height + step - 1) / step)
    }
}

/** This plane's samples [width] by [height] from [left], [top], in its own samples. */
private fun YuvPlane.window(left: Int, top: Int, width: Int, height: Int): YuvPlane {
    val first = top * rowStride + left * pixelStride
    val end = (top + height - 1) * rowStride + (width - 1 + left) * pixelStride + 1
    val start = buffer.position()
    val part = buffer.duplicate()
    part.limit(start + end)
    part.position(start + first)
    return YuvPlane(part.slice(), rowStride, pixelStride)
}

/** One plane of a camera frame, laid out as an `Image.Plane` is. */
internal class YuvPlane(
    /** The plane's bytes, from its first sample to its last. */
    val buffer: ByteBuffer,
    /** The bytes from one row's first sample to the next row's. */
    val rowStride: Int,
    /** The bytes from one sample to the next within a row. */
    val pixelStride: Int,
)

/**
 * A camera frame of [format], [width] by [height], taken at [timestampNanos] and captured as
 * [details] says, as a frame turned by [rotationDegrees] and [mirrored]: its own [planes] where it's as [reshaper] asks, or else
 * converted through arrays [copyArray] lends, by plane index and the size it needs.
 */
@WorkerThread
internal fun cameraFrameOf(
    format: Int,
    width: Int,
    height: Int,
    timestampNanos: Long,
    planes: List<YuvPlane>,
    rotationDegrees: Int,
    mirrored: Boolean,
    reshaper: FrameReshaper,
    details: FrameDetails = FrameDetails.NONE,
    copyArray: (index: Int, size: Int) -> ByteArray,
): CameraFrame {
    check(format == ImageFormat.YUV_420_888 && planes.size == 3) {
        "camera-view streamed format $format"
    }
    if (!reshaper.needsWork(FrameFormat.YUV_420, width, height)) {
        return CameraFrame(
            width, height, FrameFormat.YUV_420,
            planes.map { FramePlane(it.rowStride, it.pixelStride, BufferPlaneData(it.buffer)) },
            rotationDegrees, mirrored, timestampNanos, details = details)
    }
    val source = planes.mapIndexed { index, plane ->
        val buffer = plane.buffer.duplicate()
        val bytes = copyArray(index, buffer.remaining())
        buffer.get(bytes, 0, buffer.remaining())
        PlaneBytes(bytes, 0, plane.rowStride, plane.pixelStride)
    }
    return reshaper.reshape(
        FrameFormat.YUV_420, source, width, height, rotationDegrees, mirrored, timestampNanos,
        details = details)
}

/** A plane's bytes in the camera's own buffer. */
internal class BufferPlaneData(
    /** The plane's buffer, from its first byte to its last. */
    private val buffer: ByteBuffer,
) : PlaneData {
    override val size: Int = buffer.remaining()

    override fun copyTo(destination: ByteArray, offset: Int) {
        buffer.duplicate().get(destination, offset, size)
    }
}
