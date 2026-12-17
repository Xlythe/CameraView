package com.xlythe.camera.compose.desktop

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import com.xlythe.camera.compose.Affine
import com.xlythe.camera.compose.CameraPreview
import com.xlythe.camera.compose.Look
import com.xlythe.camera.compose.MatteEngine
import com.xlythe.camera.compose.PreviewGeometry
import com.xlythe.camera.compose.PreviewTransform
import com.xlythe.camera.compose.Resolution
import com.xlythe.camera.compose.media.FrameHub
import com.xlythe.camera.compose.media.PreparedBackground
import com.xlythe.camera.compose.media.PreparedOverlay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Matrix33
import org.jetbrains.skia.Pixmap
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * One camera frame, ready to draw: its pixels in a Skia image of their own, BGRA, opaque. Skia
 * counts the image's references, so a frame closed here stays whole for as long as a recorded
 * drawing still uses it, and its memory goes once nothing does.
 */
internal class PreviewFrame(
    /** The pixels. */
    val image: Image,
) : AutoCloseable {
    override fun close() {
        image.close()
    }

    companion object {
        /**
         * Copies a BGRA frame of [width] by [height] at [address], whose rows are [stride] bytes
         * apart, into a frame of its own: the one copy between the camera pipeline and the screen.
         */
        fun copyOf(address: Long, stride: Int, width: Int, height: Int): PreviewFrame {
            val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
            val rowBytes = width * BYTES_PER_PIXEL
            val pixels = Data.makeUninitialized(rowBytes * height)
            try {
                val source = Pixmap.make(info, address, stride)
                try {
                    check(source.readPixels(info, pixels.writableData(), rowBytes)) {
                        "Skia couldn't copy a ${width}x$height frame"
                    }
                } finally {
                    source.close()
                }
                return PreviewFrame(Image.makeRaster(info, pixels, rowBytes))
            } finally {
                // The image holds its own reference to the pixels.
                pixels.close()
            }
        }

        /** BGRA's bytes per pixel. */
        const val BYTES_PER_PIXEL = 4
    }
}

/**
 * How a preview has run, for tests and measurements: counters any thread may read while frames
 * flow.
 */
internal class PreviewStats {
    /** Frames that came out of the pipeline into the JVM. */
    val received = AtomicLong()

    /** Frames replaced by a newer one before they were drawn. */
    val dropped = AtomicLong()

    /** Frames drawn for the first time. */
    val drawn = AtomicLong()

    /** Nanoseconds spent copying frames out of the pipeline, all told. */
    val copyNanos = AtomicLong()

    /** The longest single copy, in nanoseconds. */
    val copyMaxNanos = AtomicLong()

    /** Nanoseconds spent in the preview's draw calls, all told. */
    val drawNanos = AtomicLong()

    /** Draw calls. */
    val draws = AtomicLong()

    /** Frames graded by a look. */
    val graded = AtomicLong()

    /** Nanoseconds spent grading frames, all told. */
    val gradeNanos = AtomicLong()

    /** The longest single grade, in nanoseconds. */
    val gradeMaxNanos = AtomicLong()

    /** Adds one copy that took [nanos]. */
    fun copied(nanos: Long) {
        copyNanos.addAndGet(nanos)
        copyMaxNanos.accumulateAndGet(nanos, ::maxOf)
    }

    /** Adds one frame graded in [nanos]. */
    fun graded(nanos: Long) {
        graded.incrementAndGet()
        gradeNanos.addAndGet(nanos)
        gradeMaxNanos.accumulateAndGet(nanos, ::maxOf)
    }
}

/**
 * The newest frame and the one on screen: a camera thread offers frames, and the preview's draw
 * takes the newest. A frame that's replaced before it's drawn is dropped there and then, so a
 * slow screen never queues frames: at most one waits, and one is shown.
 */
internal class FrameQueue(
    /** Where the counts go. */
    val stats: PreviewStats = PreviewStats(),
) {
    /** The newest frame not drawn yet. */
    private val ready = AtomicReference<PreviewFrame?>()

    /** The frame on screen. Guarded by this queue. */
    private var shown: PreviewFrame? = null

    /** Whether [close] has run, after which offered frames are released at once. */
    @Volatile
    private var closed = false

    /** Bumped for each frame offered, which a draw reads so it runs again for the next one. */
    val version = mutableIntStateOf(0)

    /** Offers [frame], from any thread; the queue owns it from now on. */
    fun offer(frame: PreviewFrame) {
        if (closed) {
            frame.close()
            return
        }
        stats.received.incrementAndGet()
        ready.getAndSet(frame)?.let {
            it.close()
            stats.dropped.incrementAndGet()
        }
        if (closed) ready.getAndSet(null)?.close()
        version.intValue++
    }

    /** The frame to draw: the newest offered, or the one already on screen. */
    fun current(): PreviewFrame? = synchronized(this) {
        ready.getAndSet(null)?.let { newest ->
            shown?.close()
            shown = newest
            stats.drawn.incrementAndGet()
        }
        shown
    }

    /** Releases every frame it holds, and any offered from now on. */
    fun close() = synchronized(this) {
        closed = true
        ready.getAndSet(null)?.close()
        shown?.close()
        shown = null
    }
}

/**
 * What a desktop camera streams to a viewfinder: its frames, drawn as images through the
 * viewfinder's transform. The frames arrive upright, since a desktop camera turns with nothing,
 * so they turn by 0; a front camera's are mirrored as everywhere else.
 */
internal class DesktopPreview(
    /** Whether the frames show mirrored. */
    val mirrored: Boolean,
    /** The frames. */
    val frames: FrameQueue = FrameQueue(),
) : CameraPreview {
    /** The frames for analysis, which the stream hands over beside the preview's. */
    val analysis = DesktopFrames(mirrored)

    /** Written as the stream learns its size. */
    private val mutableGeometry = MutableStateFlow<PreviewGeometry?>(null)

    override val geometry: StateFlow<PreviewGeometry?> = mutableGeometry.asStateFlow()

    /**
     * Where the stream also hands each frame it shows, for pictures and recordings, or null where
     * nothing captures. Set before the stream starts.
     */
    @Volatile
    var captures: FrameHub? = null

    /**
     * The look the stream grades each frame it shows and hands to [captures] with, or null for
     * the camera's own colours. Analysis takes the camera's own frames either way. Set from any
     * thread; the next frame takes it.
     */
    @Volatile
    var look: Look? = null

    /**
     * The overlays the stream draws over each frame it shows and hands to [captures], bottom
     * first, where the viewfinder shows them. Analysis takes the camera's own frames either way.
     * Set from any thread; the next frame takes them.
     */
    @Volatile
    var overlays: List<PreparedOverlay> = emptyList()

    /**
     * A second camera's pictures the stream draws over each frame it shows, under [overlays], as
     * the session's inset; or null for none. Set from any thread; the next frame takes it.
     */
    @Volatile
    var inset: InsetPictures? = null

    /**
     * Where this camera's frames go as it shows them, while it's a second camera another camera's
     * inset draws; or null. Set from any thread.
     */
    @Volatile
    var insetOf: InsetPictures? = null

    /**
     * The background the stream draws behind the people in each frame it shows and hands to
     * [captures], under the look, or null for the camera's own. Analysis takes the camera's own
     * frames either way. Set from any thread; the next frame takes it.
     */
    @Volatile
    var background: PreparedBackground? = null

    /** Makes the segmenter that finds the people for [background], or null where there's none. */
    @Volatile
    var mattes: () -> MatteEngine? = { null }

    /**
     * The part of the frame the last viewfinder drawn shows, which captures keep to, or null
     * where it shows none or none is drawn yet. Read from any thread.
     */
    @Volatile
    var visibleFrame: ComposeRect? = null
        private set

    /** Says the frames are now [width] by [height], from any thread. */
    fun sized(width: Int, height: Int) {
        val now = mutableGeometry.value
        if (now?.buffer?.width != width || now.buffer.height != height) {
            mutableGeometry.value = PreviewGeometry(Resolution(width, height), 0, mirrored)
        }
    }

    /** Stops showing frames, for good. */
    fun close() {
        frames.close()
    }

    @Composable
    override fun Content(transform: PreviewTransform?, modifier: Modifier) {
        SideEffect { visibleFrame = transform?.visibleFrame }
        Spacer(
            modifier.drawBehind {
                // Read, so that each new frame draws again.
                frames.version.intValue
                val placement = transform ?: return@drawBehind
                val started = System.nanoTime()
                val frame = frames.current() ?: return@drawBehind
                val image = frame.image
                drawIntoCanvas { canvas ->
                    val skia = canvas.nativeCanvas
                    val saved = skia.save()
                    skia.concat(placement.bufferToView.toSkia())
                    val bounds = Rect.makeWH(image.width.toFloat(), image.height.toFloat())
                    skia.drawImageRect(image, bounds, bounds, SamplingMode.LINEAR, null, true)
                    skia.restoreToCount(saved)
                }
                frames.stats.drawNanos.addAndGet(System.nanoTime() - started)
                frames.stats.draws.incrementAndGet()
            },
        )
    }
}

/** As Skia's matrix: x' = a·x + c·y + tx and y' = b·x + d·y + ty, row by row. */
internal fun Affine.toSkia(): Matrix33 = Matrix33(
    a.toFloat(), c.toFloat(), tx.toFloat(),
    b.toFloat(), d.toFloat(), ty.toFloat(),
    0f, 0f, 1f)
