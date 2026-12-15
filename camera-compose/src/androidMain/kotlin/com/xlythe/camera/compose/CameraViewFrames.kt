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
import java.nio.ByteBuffer

/**
 * The frames of [view]'s camera, through camera-view's own frame analysis, which every backend
 * streams: YUV planes on a thread of camera-view's, the newest when the analyzer is free, turned
 * and mirrored as the preview is. They're read through the frame's planes, which every frame has,
 * as the old camera API's below API 23 come without an image. They're handed over as they come where they're as asked, and
 * converted or scaled where they aren't.
 */
internal class CameraViewFrames(
    /** Where the camera permission is checked. */
    private val context: Context,
    /** The view whose camera streams the frames. */
    private val view: CameraView,
) : FrameSource {
    /** The main thread, where camera-view is driven. */
    private val main = Handler(Looper.getMainLooper())

    /** The analysis running on [view], if any. Main thread only. */
    private var running: Analysis? = null

    override fun start(options: FrameOptions, sink: FrameSink): AutoCloseable {
        val analysis = Analysis(options, sink)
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
        } else {
            Log.w(TAG, "This camera streams no frames to analyze now")
        }
    }

    @MainThread
    private fun end(analysis: Analysis) {
        analysis.ended = true
        if (running !== analysis) return
        running = null
        view.stopFrameAnalysis()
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
    ) : FrameStream.Analyzer {
        /** Whether it was closed, after which it's never started. Main thread only. */
        var ended = false

        /** Converts or scales frames that aren't as asked. camera-view's thread only. */
        private val reshaper = FrameReshaper(options)

        /** The planes' bytes, where a frame is converted. camera-view's thread only. */
        private var copies = arrayOf(ByteArray(0), ByteArray(0), ByteArray(0))

        @WorkerThread
        override fun onFrame(frame: FrameStream.Frame) {
            sink.onFrame(cameraFrameOf(
                frame.format, frame.width, frame.height, frame.timestamp,
                frame.planes.map { YuvPlane(it.buffer, it.rowStride, it.pixelStride) },
                frame.rotationDegrees, frame.isMirrored, reshaper) { index, size ->
                if (copies[index].size < size) copies[index] = ByteArray(size)
                copies[index]
            })
        }
    }

    private companion object {
        /** The log's tag. */
        const val TAG = "CameraViewFrames"
    }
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
 * A camera frame of [format], [width] by [height], taken at [timestampNanos], as a frame turned
 * by [rotationDegrees] and [mirrored]: its own [planes] where it's as [reshaper] asks, or else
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
    copyArray: (index: Int, size: Int) -> ByteArray,
): CameraFrame {
    check(format == ImageFormat.YUV_420_888 && planes.size == 3) {
        "camera-view streamed format $format"
    }
    if (!reshaper.needsWork(FrameFormat.YUV_420, width, height)) {
        return CameraFrame(
            width, height, FrameFormat.YUV_420,
            planes.map { FramePlane(it.rowStride, it.pixelStride, BufferPlaneData(it.buffer)) },
            rotationDegrees, mirrored, timestampNanos)
    }
    val source = planes.mapIndexed { index, plane ->
        val buffer = plane.buffer.duplicate()
        val bytes = copyArray(index, buffer.remaining())
        buffer.get(bytes, 0, buffer.remaining())
        PlaneBytes(bytes, 0, plane.rowStride, plane.pixelStride)
    }
    return reshaper.reshape(
        FrameFormat.YUV_420, source, width, height, rotationDegrees, mirrored, timestampNanos)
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
