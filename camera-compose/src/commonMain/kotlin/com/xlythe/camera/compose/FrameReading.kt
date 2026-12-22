package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.atan2

/**
 * A frame's brightness as the scene reads: turned upright and, where the frame's pixels are a
 * mirror image of the scene, mirrored back. Every platform's detectors read this, a byte a pixel
 * with no padding, so each finds the same things in the same frame whatever way the camera was
 * held, and none needs to know how a platform turns its frames.
 *
 * A reader keeps its arrays from frame to frame, so each detector has its own.
 */
internal class UprightLuma {
    /** The brightness, [width] bytes a row, [height] rows. Valid until the next [read]. */
    var bytes: ByteArray = ByteArray(0)
        private set

    /** The upright frame's width. */
    var width: Int = 0
        private set

    /** The upright frame's height. */
    var height: Int = 0
        private set

    /** The frame's own pixels, copied out of its first plane. */
    private var plane = ByteArray(0)

    /** The frame's timestamp, or [Long.MIN_VALUE] where none has been read. */
    var timestampNanos: Long = Long.MIN_VALUE
        private set

    /** How far the frame's pixels turn clockwise to stand upright, as [CameraFrame.rotationDegrees]. */
    private var rotationDegrees = 0

    /** Whether the frame's pixels are a mirror image of the scene, as [CameraFrame.sensorMirrored]. */
    private var sensorMirrored = false

    /** How the frame was turned from the sensor's, as [CameraFrame.sensorTurn]. */
    private var sensorTurn = 0

    /** Reads [frame], which has to be inside its analyzer call. */
    fun read(frame: CameraFrame) {
        timestampNanos = frame.timestampNanos
        rotationDegrees = frame.rotationDegrees
        sensorMirrored = frame.sensorMirrored
        sensorTurn = frame.sensorTurn
        val turn = frame.rotationDegrees.mod(360)
        val sourceWidth = frame.width
        val sourceHeight = frame.height
        val first = frame.planes[0]
        if (plane.size < first.size) plane = ByteArray(first.size)
        first.copyTo(plane)
        val quarter = turn == 90 || turn == 270
        width = if (quarter) sourceHeight else sourceWidth
        height = if (quarter) sourceWidth else sourceHeight
        if (bytes.size < width * height) bytes = ByteArray(width * height)
        val out = bytes
        val source = plane
        val rowStride = first.rowStride
        val pixelStride = first.pixelStride
        val bgra = frame.format == FrameFormat.BGRA_8888
        // A platform that mirrored the sensor's pixels made a mirror image of the scene.
        val mirror = frame.sensorMirrored
        val outWidth = width
        for (y in 0 until sourceHeight) {
            val row = y * rowStride
            for (x in 0 until sourceWidth) {
                val at = row + x * pixelStride
                val value = if (bgra) {
                    // Full-range BT.601, as the frames' own conversions are, in 16-bit fixed point.
                    val b = source[at].toInt() and 0xFF
                    val g = source[at + 1].toInt() and 0xFF
                    val r = source[at + 2].toInt() and 0xFF
                    ((19595 * r + 38470 * g + 7471 * b + 32768) shr 16).toByte()
                } else {
                    source[at]
                }
                var ux: Int
                val uy: Int
                when (turn) {
                    90 -> { ux = sourceHeight - 1 - y; uy = x }
                    180 -> { ux = sourceWidth - 1 - x; uy = sourceHeight - 1 - y }
                    270 -> { ux = y; uy = sourceWidth - 1 - x }
                    else -> { ux = x; uy = y }
                }
                if (mirror) ux = outWidth - 1 - ux
                out[uy * outWidth + ux] = value
            }
        }
    }

    /**
     * Holds what [other] read, as a detector that reads behind the frames keeps the frame it's
     * reading and the one it last finished.
     */
    fun copyFrom(other: UprightLuma) {
        width = other.width
        height = other.height
        if (bytes.size < width * height) bytes = ByteArray(width * height)
        other.bytes.copyInto(bytes, 0, 0, width * height)
        timestampNanos = other.timestampNanos
        rotationDegrees = other.rotationDegrees
        sensorMirrored = other.sensorMirrored
        sensorTurn = other.sensorTurn
    }

    /** Where [point], a fraction of the upright scene, is in the frame's frame coordinates. */
    fun sceneToFrame(point: Offset): Offset = sceneToFrame(point, sensorMirrored, rotationDegrees, sensorTurn)

    /** [corners] of the upright scene in the frame's frame coordinates, as [sceneCornersToFrame]. */
    fun sceneCornersToFrame(corners: List<Offset>): List<Offset> =
        clockwiseFromTopLeft(corners).map { sceneToFrame(it) }

    companion object {
        /** No frame: what a detector that reads behind the frames found in before its first. */
        val UNREAD = UprightLuma()
    }
}

/**
 * Where a point of the upright scene a detector read, as fractions of [UprightLuma]'s width and
 * height, is in [frame]'s frame coordinates: from (0, 0) at the top left of the sensor's frame
 * to (1, 1) at its bottom right, before any turn, as a viewfinder's overlay places points.
 */
internal fun sceneToFrame(point: Offset, frame: CameraFrame): Offset =
    sceneToFrame(point, frame.sensorMirrored, frame.rotationDegrees, frame.sensorTurn)

/**
 * Where [point] of the upright scene is in the coordinates of a frame [mirrored] or not, that
 * turns [rotationDegrees] to stand upright and was turned [sensorTurn] from the sensor's.
 */
private fun sceneToFrame(point: Offset, mirrored: Boolean, rotationDegrees: Int, sensorTurn: Int): Offset {
    var x = point.x
    var y = point.y
    // The scene is the frame turned upright, mirrored back where its pixels are a mirror image.
    if (mirrored) x = 1f - x
    val inFrame = unturn(x, y, rotationDegrees)
    x = inFrame.x
    y = inFrame.y
    // The frame is the sensor's turned and then mirrored, where a platform made it so.
    if (mirrored) x = 1f - x
    return unturn(x, y, sensorTurn)
}

/**
 * The point that turning a picture clockwise by [degrees], a multiple of 90, takes to ([x], [y]),
 * each as a fraction of its picture's width and height.
 */
private fun unturn(x: Float, y: Float, degrees: Int): Offset = when (degrees.mod(360)) {
    90 -> Offset(y, 1f - x)
    180 -> Offset(1f - x, 1f - y)
    270 -> Offset(1f - y, x)
    else -> Offset(x, y)
}

/**
 * [corners] in the scene, as fractions of it, put in order clockwise as the scene reads from the
 * one nearest its top left, so every platform's detector gives them in the same order; then
 * mapped into [frame]'s frame coordinates.
 */
internal fun sceneCornersToFrame(corners: List<Offset>, frame: CameraFrame): List<Offset> =
    clockwiseFromTopLeft(corners).map { sceneToFrame(it, frame) }

/** [points] clockwise round their middle, as the screen draws, from the one nearest the top left. */
internal fun clockwiseFromTopLeft(points: List<Offset>): List<Offset> {
    if (points.size < 2) return points
    val middleX = points.sumOf { it.x.toDouble() } / points.size
    val middleY = points.sumOf { it.y.toDouble() } / points.size
    // Y grows downwards, so increasing angles run clockwise as the screen draws.
    val sorted = points.sortedBy { atan2(it.y - middleY, it.x - middleX) }
    val first = sorted.indices.minBy { sorted[it].x + sorted[it].y }
    return List(sorted.size) { sorted[(first + it) % sorted.size] }
}

/** The smallest rectangle that holds [points]. */
internal fun boundsOf(points: List<Offset>): Rect = if (points.isEmpty()) {
    Rect.Zero
} else {
    Rect(
        points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x }, points.maxOf { it.y })
}

/** A platform's detector, which reads one [UprightLuma] at a time on the caller's thread. */
internal interface FrameEngine : AutoCloseable {
    /**
     * The frame what the last read returned was found in, where that's another than the one it
     * was handed, as in a browser, whose detectors read behind the frames; null where each read
     * returns what's in its own frame.
     */
    val foundIn: UprightLuma?
        get() = null

    /**
     * Asks a read under way on another thread to end early, from any thread. The read may still
     * finish; it then returns what it found, or nothing.
     */
    fun cancel() {}
}

/**
 * Lets an analyzer's thread read frames with a detector, one frame at a time, until it's closed:
 * the detector is made on the first read, off the thread that made its owner, and closed once
 * no read is running. A read that comes once it's closed finds nothing, so a frame handed over
 * as an app disposes of its detector reads nothing rather than failing.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class EngineGate<E : FrameEngine>(
    /** Makes the detector, or returns null where the platform can't. */
    private val open: () -> E?,
) {
    /** [IDLE], [BUSY], [CLOSING] or [CLOSED]. */
    private val state = AtomicInt(IDLE)

    /** The detector, once made; read from any thread to cancel it. */
    private val engine = AtomicReference<E?>(null)

    /** Whether [open] was tried, so a platform without the detector isn't asked again. */
    private var tried = false

    /**
     * Reads with the detector: [block]'s result, [unavailable]'s where the platform has no
     * detector, or [closed] once this is closed.
     *
     * @throws IllegalStateException where another read is running.
     */
    fun <R> read(closed: R, unavailable: () -> R, block: (E) -> R): R {
        if (!state.compareAndSet(IDLE, BUSY)) {
            check(state.load() != BUSY) { "A detector reads one frame at a time" }
            return closed
        }
        try {
            var current = engine.load()
            if (current == null && !tried) {
                tried = true
                current = open()
                engine.store(current)
            }
            return if (current == null) unavailable() else block(current)
        } finally {
            if (!state.compareAndSet(BUSY, IDLE)) {
                // Closed while reading: the read that was running closes the detector.
                engine.exchange(null)?.close()
                state.store(CLOSED)
            }
        }
    }

    /**
     * Closes the detector, at once where no read is running, or else as the read under way
     * returns, which is asked to end early. Returns without waiting for it.
     */
    fun close() {
        while (true) {
            when (state.load()) {
                IDLE -> if (state.compareAndSet(IDLE, CLOSED)) {
                    engine.exchange(null)?.close()
                    return
                }
                BUSY -> if (state.compareAndSet(BUSY, CLOSING)) {
                    engine.load()?.cancel()
                    return
                }
                else -> return
            }
        }
    }

    private companion object {
        /** No read is running. */
        const val IDLE = 0

        /** A read is running. */
        const val BUSY = 1

        /** A read is running, and once it returns, the detector closes. */
        const val CLOSING = 2

        /** Closed. */
        const val CLOSED = 3
    }
}
