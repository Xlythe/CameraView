package com.xlythe.camera.compose.desktop

import com.sun.jna.Pointer
import com.xlythe.camera.compose.CameraFrame
import com.xlythe.camera.compose.FrameDetails
import com.xlythe.camera.compose.FrameFormat
import com.xlythe.camera.compose.FrameOptions
import com.xlythe.camera.compose.FramePlane
import com.xlythe.camera.compose.FrameReshaper
import com.xlythe.camera.compose.FrameSink
import com.xlythe.camera.compose.FrameSource
import com.xlythe.camera.compose.PlaneBytes
import com.xlythe.camera.compose.PlaneData
import com.xlythe.camera.compose.media.MediaSample
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * A desktop camera's frames for analysis: the stream's own BGRA samples, which the stream hands
 * here beside the preview's copy while an analysis runs. Analysis takes them on a thread of its
 * own, so a slow analyzer never holds up the stream or the preview: a sample that comes while the
 * analyzer is busy replaces any that's waiting, and is released unread when it's replaced.
 *
 * The frames come upright, as a desktop camera turns with nothing, and mirrored as the preview is.
 * Their timestamp is when the stream took them out of the pipeline, on [System.nanoTime]'s clock:
 * GStreamer's sources don't all carry the camera's own capture time through. Each knows its place
 * among the camera's frames, so it can say how many the analyzer missed; GStreamer's sources say
 * nothing of a frame's exposure.
 */
internal class DesktopFrames(
    /** Whether the preview shows the frames mirrored. */
    private val mirrored: Boolean,
) : FrameSource {
    /** The analysis running, or null while none is. */
    private val running = AtomicReference<Analysis?>()

    /** Samples handed to analysis, for measurements. */
    val handed = AtomicLong()

    /** Whether an analysis wants samples now. */
    val wanted: Boolean
        get() = running.get() != null

    /**
     * Hands [sample], a [width] by [height] BGRA frame whose rows are [stride] bytes apart and
     * the camera's [sequence]th, to the running analysis, which closes it; or says there's none,
     * and the caller keeps it.
     */
    fun offer(sample: Sample, width: Int, height: Int, stride: Int, sequence: Long): Boolean {
        val analysis = running.get() ?: return false
        handed.incrementAndGet()
        analysis.offer(Pending(sample, width, height, stride, System.nanoTime(), sequence))
        return true
    }

    override fun start(options: FrameOptions, sink: FrameSink): AutoCloseable {
        val analysis = Analysis(options, sink)
        running.getAndSet(analysis)?.stop()
        analysis.thread.start()
        return AutoCloseable {
            running.compareAndSet(analysis, null)
            analysis.stop()
        }
    }

    /** One stream sample as the stream hands it over: closed once it's read or replaced. */
    internal interface Sample : AutoCloseable {
        /** Hands [block] the frame's address, valid only inside [block]. */
        fun <T> read(block: (Pointer) -> T): T
    }

    /** A sample waiting for analysis, and what the stream knew of it. */
    private class Pending(
        val sample: Sample,
        val width: Int,
        val height: Int,
        val stride: Int,
        val arrivedNanos: Long,
        val sequence: Long,
    )

    /** One start: a thread that takes the newest sample whenever the analyzer is free. */
    private inner class Analysis(
        /** What the analyzer asked for. */
        options: FrameOptions,
        /** Where frames go. */
        private val sink: FrameSink,
    ) {
        /** The newest sample not yet analyzed. */
        private val newest = AtomicReference<Pending?>()

        /** Whether it's to stop. */
        @Volatile
        private var stopping = false

        /** Converts or scales frames that aren't as asked. [thread] only. */
        private val reshaper = FrameReshaper(options)

        /** A frame's bytes, where it's converted. [thread] only. */
        private var copy = ByteArray(0)

        /** Takes samples. */
        val thread = Thread(::run, "camera-analysis").apply { isDaemon = true }

        fun offer(pending: Pending) {
            newest.getAndSet(pending)?.sample?.close()
            if (stopping) newest.getAndSet(null)?.sample?.close()
            LockSupport.unpark(thread)
        }

        fun stop() {
            stopping = true
            LockSupport.unpark(thread)
            if (Thread.currentThread() !== thread && thread.isAlive) thread.join()
            newest.getAndSet(null)?.sample?.close()
        }

        private fun run() {
            while (!stopping) {
                val pending = newest.getAndSet(null)
                if (pending == null) {
                    LockSupport.parkNanos(WAIT_NANOS)
                    continue
                }
                pending.sample.use { analyze(pending) }
            }
        }

        private fun analyze(pending: Pending) = pending.sample.read { address ->
            val width = pending.width
            val height = pending.height
            val size = pending.stride * (height - 1) + width * BYTES_PER_PIXEL
            val frame = if (!reshaper.needsWork(FrameFormat.BGRA_8888, width, height)) {
                CameraFrame(
                    width, height, FrameFormat.BGRA_8888,
                    listOf(FramePlane(
                        pending.stride, BYTES_PER_PIXEL, NativePlaneData(address, size))),
                    0, mirrored, pending.arrivedNanos,
                    details = FrameDetails(sequence = pending.sequence))
            } else {
                if (copy.size < size) copy = ByteArray(size)
                address.read(0, copy, 0, size)
                reshaper.reshape(
                    FrameFormat.BGRA_8888,
                    listOf(PlaneBytes(copy, 0, pending.stride, BYTES_PER_PIXEL)),
                    width, height, 0, mirrored, pending.arrivedNanos,
                    details = FrameDetails(sequence = pending.sequence))
            }
            sink.onFrame(frame)
        }
    }

    private companion object {
        /** BGRA's bytes a pixel. */
        const val BYTES_PER_PIXEL = 4

        /** How long the analysis thread sleeps between looks when nothing came. */
        const val WAIT_NANOS = 20_000_000L
    }
}

/** A plane's bytes where GStreamer mapped them. */
private class NativePlaneData(
    /** The plane's first byte. */
    private val address: Pointer,
    override val size: Int,
) : PlaneData {
    override fun copyTo(destination: ByteArray, offset: Int) {
        address.read(0, destination, offset, size)
    }
}

/** This sample, for [DesktopFrames]: its mapped bytes, and closing it. */
internal fun MediaSample.forAnalysis(): DesktopFrames.Sample = object : DesktopFrames.Sample {
    override fun <T> read(block: (Pointer) -> T): T = this@forAnalysis.read { data, _ -> block(data) }

    override fun close() = this@forAnalysis.close()
}
