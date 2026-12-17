package com.xlythe.camera.compose

import com.xlythe.camera.compose.photo.ArgbPicture
import com.xlythe.camera.compose.photo.PhotoModeProcessor
import com.xlythe.camera.compose.photo.toUpright
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext

/**
 * Finds the people in a stream's frames for its background, one frame at a time, off the stream's
 * thread: the newest frame offered while it's free, so the stream never waits on it. The stream
 * draws each frame with the newest matte, which trails a quick movement by a frame or two, as a
 * video call's background does. The segmenter is made on the first frame, and closed with this.
 */
internal class FrameMattes(
    /** Makes the segmenter, or null where there's none. */
    private val engines: () -> MatteEngine?,
    /** Where the segmenter runs. */
    context: CoroutineContext = Dispatchers.Default,
) : AutoCloseable {
    /** The newest matte, in its frame's coordinates, or null before the first. */
    val latest: FrameMatte?
        get() = found?.matte

    /** The newest matte and the size of the frame it was found on, or null before the first. */
    @Volatile
    private var found: Found? = null

    /** Whether the segmenter is free for a frame, so a frame is worth copying for it. */
    @Volatile
    var wantsFrame: Boolean = true
        private set

    /** The newest frame offered and not yet taken. */
    private val frames = Channel<Offered>(Channel.CONFLATED)

    /** Runs the segmenter. */
    private val scope = CoroutineScope(context + SupervisorJob())

    /** The segmenter, once made. */
    @Volatile
    private var engine: MatteEngine? = null

    init {
        scope.launch {
            val image = UprightImage()
            try {
                for (offered in frames) {
                    try {
                        val segmenter = engine ?: engines()?.also { engine = it } ?: continue
                        image.read(offered.upright)
                        FrameMatte.unturned(offered.timestampNanos, segmenter.segment(image), offered.rotationDegrees)
                            ?.let { found = Found(it, offered.frameWidth, offered.frameHeight) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: RuntimeException) {
                        // A frame the segmenter fails on keeps the matte before it, rather than
                        // drawing the whole frame as background.
                    } finally {
                        wantsFrame = true
                    }
                }
            } finally {
                engine?.close()
                engine = null
            }
        }
    }

    /**
     * The newest matte where it was found on a frame of [width] x [height] pixels as stored, or
     * null: a frame turned another way, as a recording that starts turns the camera's, isn't
     * drawn with a matte of the frames before, which would put the background on the person.
     */
    fun latestFor(width: Int, height: Int): FrameMatte? =
        found?.takeIf { it.frameWidth == width && it.frameHeight == height }?.matte

    /**
     * Offers [upright], a copy of a [frameWidth] x [frameHeight] frame turned upright, which
     * turns [rotationDegrees] clockwise from the frame's own pixels, taken at [timestampNanos].
     * Any thread.
     */
    fun offer(upright: ArgbPicture, rotationDegrees: Int, timestampNanos: Long, frameWidth: Int, frameHeight: Int) {
        if (!wantsFrame) return
        wantsFrame = false
        val offered = Offered(upright, rotationDegrees, timestampNanos, frameWidth, frameHeight)
        if (frames.trySend(offered).isFailure) wantsFrame = true
    }

    /** Stops segmenting, and closes the segmenter once a frame under way is done. */
    override fun close() {
        wantsFrame = false
        frames.close()
        engine?.cancel()
        scope.cancel()
    }

    /** A frame offered. */
    private class Offered(
        /** The frame, upright. */
        val upright: ArgbPicture,
        /** How far it was turned clockwise to be upright. */
        val rotationDegrees: Int,
        /** When it was taken. */
        val timestampNanos: Long,
        /** The frame's width as stored. */
        val frameWidth: Int,
        /** The frame's height as stored. */
        val frameHeight: Int,
    )

    /** A matte, and the size of the frame it was found on. */
    private class Found(
        /** The matte. */
        val matte: FrameMatte,
        /** The frame's width as stored. */
        val frameWidth: Int,
        /** The frame's height as stored. */
        val frameHeight: Int,
    )
}

/**
 * The matte of [picture], a picture as it's stored, which [orientation] turns to be seen, found by
 * [engine] on a small upright copy of it: in the stored picture's coordinates, as its renderer
 * draws it. Null where the segmenter finds nothing to say.
 */
internal fun stillMatte(engine: MatteEngine, picture: ArgbPicture, orientation: MediaOrientation): FrameMatte? {
    val upright = PhotoModeProcessor.uprightCopy(picture, orientation)
    val image = UprightImage()
    image.read(upright)
    val found = engine.segment(image)
    if (found.width <= 0 || found.height <= 0) return null
    // The stored picture's cells, each the found cell its middle lands on once turned.
    val swaps = orientation.rotationDegrees % 180 != 0
    val width = if (swaps) found.height else found.width
    val height = if (swaps) found.width else found.height
    val values = FloatArray(width * height)
    for (row in 0 until height) {
        for (column in 0 until width) {
            val shown = orientation.toUpright((column + 0.5f) / width, (row + 0.5f) / height)
            val x = (shown.x * found.width).toInt().coerceIn(0, found.width - 1)
            val y = (shown.y * found.height).toInt().coerceIn(0, found.height - 1)
            values[row * width + column] = found.values[y * found.width + x].coerceIn(0f, 1f)
        }
    }
    return FrameMatte(0, width, height, values)
}

/**
 * A small copy of a [width] x [height] frame of BGRA bytes, [stride] apart, read by [byteAt], no
 * more than [side] on its longer side, each pixel the nearest of the frame's: what a segmenter
 * reads, which is smaller still.
 */
internal fun smallArgbOfBgra(width: Int, height: Int, stride: Int, side: Int, byteAt: (Int) -> Byte): ArgbPicture {
    val scale = minOf(1f, side / maxOf(width, height).toFloat())
    val smallWidth = maxOf(1, (width * scale).toInt())
    val smallHeight = maxOf(1, (height * scale).toInt())
    val pixels = IntArray(smallWidth * smallHeight)
    for (y in 0 until smallHeight) {
        val row = (y * height / smallHeight) * stride
        for (x in 0 until smallWidth) {
            val at = row + (x * width / smallWidth) * 4
            val b = byteAt(at).toInt() and 0xFF
            val g = byteAt(at + 1).toInt() and 0xFF
            val r = byteAt(at + 2).toInt() and 0xFF
            pixels[y * smallWidth + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
    return ArgbPicture(smallWidth, smallHeight, pixels)
}
