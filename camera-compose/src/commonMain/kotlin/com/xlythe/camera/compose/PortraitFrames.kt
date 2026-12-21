package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.xlythe.camera.compose.photo.ArgbPicture
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A frame's colour, turned upright and scaled so its longer side is at most [maxSide]: what every
 * platform's face, hand and person detectors read, so each sees the same picture however the
 * camera was held. Pixels are ARGB, alpha opaque, row by row with no padding. It's read into
 * again for each frame, so a detector keeps one.
 */
internal class UprightImage(
    /** The most pixels on the picture's longer side. */
    private val maxSide: Int = MAX_SIDE,
) {
    /** The picture's width in pixels. */
    var width: Int = 0
        private set

    /** The picture's height in pixels. */
    var height: Int = 0
        private set

    /** The pixels, ARGB, [width] by [height], and more where an earlier frame was bigger. */
    var pixels: IntArray = IntArray(0)
        private set

    /** The clockwise turn the last frame read needed, which [toFrame] undoes. */
    var turn = 0
        private set

    /** The [CameraFrame.timestampNanos] of the last frame read, or 0 for a picture. */
    var timestampNanos = 0L
        private set

    /** Each plane's bytes, copied out of the frame. */
    private var planeBytes: Array<ByteArray> = Array(3) { ByteArray(0) }

    /** The scaled frame as BGRA, before it's turned. */
    private var bgra = ByteArray(0)

    /** Reads [frame] in, upright. */
    fun read(frame: CameraFrame) {
        val planes = frame.planes
        val sources = planes.mapIndexed { index, plane ->
            if (planeBytes[index].size < plane.size) planeBytes[index] = ByteArray(plane.size)
            plane.copyTo(planeBytes[index])
            PlaneBytes(planeBytes[index], 0, plane.rowStride, plane.pixelStride)
        }
        val (scaledWidth, scaledHeight) =
            FramePixels.fitted(frame.width, frame.height, maxSide)
        if (bgra.size < scaledWidth * scaledHeight * 4) {
            bgra = ByteArray(scaledWidth * scaledHeight * 4)
        }
        FramePixels.toBgra(
            frame.format, sources, frame.width, frame.height, scaledWidth, scaledHeight, bgra)
        turn = ((frame.rotationDegrees % 360) + 360) % 360
        timestampNanos = frame.timestampNanos
        val quarter = turn == 90 || turn == 270
        width = if (quarter) scaledHeight else scaledWidth
        height = if (quarter) scaledWidth else scaledHeight
        if (pixels.size < width * height) pixels = IntArray(width * height)
        val out = pixels
        val source = bgra
        for (y in 0 until scaledHeight) {
            for (x in 0 until scaledWidth) {
                val at = (y * scaledWidth + x) * 4
                val argb = (0xFF shl 24) or
                    ((source[at + 2].toInt() and 0xFF) shl 16) or
                    ((source[at + 1].toInt() and 0xFF) shl 8) or
                    (source[at].toInt() and 0xFF)
                // Where turning the frame clockwise by the turn takes this pixel.
                val index = when (turn) {
                    90 -> x * width + (scaledHeight - 1 - y)
                    180 -> (scaledHeight - 1 - y) * width + (scaledWidth - 1 - x)
                    270 -> (scaledWidth - 1 - x) * width + y
                    else -> y * width + x
                }
                out[index] = argb
            }
        }
    }

    /**
     * Reads in [upright], a picture already upright, such as a photo mode's copy of a picture
     * it processes: each pixel the nearest of [upright]'s where it's longer than [maxSide].
     */
    fun read(upright: ArgbPicture) {
        val (scaledWidth, scaledHeight) =
            FramePixels.fitted(upright.width, upright.height, maxSide)
        turn = 0
        timestampNanos = 0L
        width = scaledWidth
        height = scaledHeight
        if (pixels.size < width * height) pixels = IntArray(width * height)
        for (y in 0 until height) {
            val row = (y * upright.height / height) * upright.width
            for (x in 0 until width) {
                pixels[y * width + x] =
                    (0xFF shl 24) or upright.pixels[row + x * upright.width / width]
            }
        }
    }

    /**
     * Takes on [other]'s picture, turn and time, as a detector that reads behind the frames
     * keeps the one it's reading while the next comes in.
     */
    fun copyFrom(other: UprightImage) {
        width = other.width
        height = other.height
        turn = other.turn
        timestampNanos = other.timestampNanos
        if (pixels.size < width * height) pixels = IntArray(width * height)
        other.pixels.copyInto(pixels, 0, 0, width * height)
    }

    /**
     * The point of the frame last read at [x] and [y], fractions of the upright picture, in
     * frame coordinates: fractions of the frame's buffer as the camera gave it.
     */
    fun toFrame(x: Float, y: Float): Offset = when (turn) {
        90 -> Offset(y, 1f - x)
        180 -> Offset(1f - x, 1f - y)
        270 -> Offset(1f - y, x)
        else -> Offset(x, y)
    }

    /** The bounds in frame coordinates of the upright box [left], [top], [right], [bottom]. */
    fun toFrame(left: Float, top: Float, right: Float, bottom: Float): Rect {
        val a = toFrame(left, top)
        val b = toFrame(right, bottom)
        return Rect(minOf(a.x, b.x), minOf(a.y, b.y), maxOf(a.x, b.x), maxOf(a.y, b.y))
    }

    internal companion object {
        /** The longer side detectors read at: enough for a face a tenth of the frame across. */
        const val MAX_SIDE = 640

        /**
         * No picture, at a time no frame has: what a detector that reads behind the frames has
         * found in before its first read is done.
         */
        val UNREAD: UprightImage = UprightImage().also { it.timestampNanos = Long.MIN_VALUE }
    }
}

/** A platform's detector, which a [PortraitGate] makes, cancels and closes. */
internal interface PortraitEngine : AutoCloseable {
    /**
     * The picture the last read's finds are of, where they're of an earlier frame than the one
     * just handed over, as a browser's are: its runtime can't answer while the page's one thread
     * waits, so each read hands the frame over and returns what an earlier one found, or nothing
     * in [UprightImage.UNREAD] before the first is done. Null where they're of the picture just
     * handed over.
     */
    val foundIn: UprightImage?
        get() = null

    /** Asks a read running on another thread to end early, where the platform can. */
    fun cancel() {}
}

/** A face detector's find: upright fractions, landmarks in [FaceLandmark] order, x then y. */
internal class FoundFace(
    /** Left, top, right and bottom. */
    val bounds: FloatArray,
    /** Each [FaceLandmark]'s x and y, in its order. */
    val landmarks: FloatArray,
)

/** Finds faces, the person's own left and right. */
internal interface FaceEngine : PortraitEngine {
    /** The faces in [image]. */
    fun detect(image: UprightImage): List<FoundFace>

    /** The faces in [image] itself, waiting for them where the platform answers later. */
    suspend fun find(image: UprightImage): List<FoundFace> = detect(image)
}

/** A hand detector's find: upright fractions, joints in [HandJoint] order, x then y. */
internal class FoundHand(
    /** Each [HandJoint]'s x and y, in its order. */
    val joints: FloatArray,
    /** Which of the person's hands it is, where the platform tells. */
    val side: HandSide?,
)

/** Finds hands, the person's own left and right, up to as many as it was made for. */
internal interface HandEngine : PortraitEngine {
    /** The hands in [image]. */
    fun detect(image: UprightImage): List<FoundHand>

    /** The hands in [image] itself, waiting for them where the platform answers later. */
    suspend fun find(image: UprightImage): List<FoundHand> = detect(image)
}

/** A person matte's values over the upright picture, row by row. */
internal class FoundMatte(
    /** Columns. */
    val width: Int,
    /** Rows. */
    val height: Int,
    /** From 0, background, to 1, a person. */
    val values: FloatArray,
)

/** Tells people from what's behind them. */
internal interface MatteEngine : PortraitEngine {
    /** How sure it is of a person at each point of [image]. */
    fun segment(image: UprightImage): FoundMatte

    /** The matte of [image] itself, waiting for it where the platform answers later. */
    suspend fun find(image: UprightImage): FoundMatte = segment(image)
}

/** This platform's face detector, or null where it has none. */
internal expect fun platformFaceEngine(): FaceEngine?

/** Whether [platformFaceEngine] has a detector to give. */
internal expect fun platformFaceAvailability(): Capability<Unit>

/** This platform's detector of up to [maxHands] hands, or null where it has none. */
internal expect fun platformHandEngine(maxHands: Int): HandEngine?

/** Whether [platformHandEngine] has a detector to give. */
internal expect fun platformHandAvailability(): Capability<Unit>

/** This platform's person matte, or null where it has none. */
internal expect fun platformMatteEngine(): MatteEngine?

/** Whether [platformMatteEngine] has a matte to give. */
internal expect fun platformMatteAvailability(): Capability<Unit>

/**
 * Lets one read at a time at a platform's detector, which it makes on the first read and closes
 * once no read is running. A read once it's closed finds nothing, so a frame handed over as an
 * app disposes of its detector reads nothing rather than failing.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class PortraitGate<E : PortraitEngine>(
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
     * [block]'s result with the detector, [closed] once this is closed.
     *
     * @throws IllegalStateException where another read is running, or where the platform has no
     *     detector, with [missing] as the message.
     */
    fun <R> read(closed: R, missing: () -> String, block: (E) -> R): R {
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
            checkNotNull(current) { missing() }
            return block(current)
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
