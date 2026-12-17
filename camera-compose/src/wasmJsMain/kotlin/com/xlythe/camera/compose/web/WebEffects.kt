package com.xlythe.camera.compose.web

import com.xlythe.camera.compose.Affine
import com.xlythe.camera.compose.CameraBackground
import com.xlythe.camera.compose.CameraOverlay
import com.xlythe.camera.compose.FrameMatte
import com.xlythe.camera.compose.FrameMattes
import com.xlythe.camera.compose.Look
import com.xlythe.camera.compose.LookTable
import com.xlythe.camera.compose.MatteEngine
import com.xlythe.camera.compose.backgroundBounds
import com.xlythe.camera.compose.opaquePixels
import com.xlythe.camera.compose.overlayPlacement
import com.xlythe.camera.compose.readPixels
import com.xlythe.camera.compose.smallArgbOfBgra
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.await
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

/**
 * The session's effects on one browser camera, drawn through WebGL 2 on a canvas the frame's
 * size: the background behind the people, by the segmenter's matte, then the look over all of
 * it, then the overlays on top, as every platform draws them. The preview shows the canvas in
 * place of the video while there's an effect to draw, and pictures and recordings are drawn from
 * it, so they show what the preview does; analysis reads the video, which no effect touches.
 */
internal class WebEffects(
    /** Where the preview's drawing runs, for as long as the camera is open. */
    private val scope: CoroutineScope,
    /** The video element showing the camera's stream. */
    private val video: VideoJs,
    /** The preview, for what the viewfinder shows and whether it mirrors. */
    private val preview: WebPreview,
    /** Makes the segmenter a background is drawn behind the people with, or null where there's none. */
    private val mattes: () -> MatteEngine?,
) {
    /** The renderer, made with the first effect, or null before then and once closed. */
    private var renderer: EffectsJs? = null

    /** Whether the camera has closed, after which nothing draws. */
    private var closed = false

    /** Whether a look that changes a colour is set. */
    private var graded = false

    /** The overlays, first at the bottom. */
    private var overlays: List<CameraOverlay> = emptyList()

    /** The background, or null for the camera's own. */
    private var background: CameraBackground? = null

    /** The background's picture's size, where it's a picture. */
    private var pictureSize: Pair<Int, Int>? = null

    /** Finds the people for the background, while there is one. */
    private var finding: FrameMattes? = null

    /** The matte last handed to the renderer, so a new one is sent only once. */
    private var sentMatte: FrameMatte? = null

    /** Draws the preview with each new frame, while there's an effect. */
    private var drawing: Job? = null

    /** When the camera opened, which the segmenter's frames are stamped from. */
    private val opened = TimeSource.Monotonic.markNow()

    /** Whether any effect is set. */
    val active: Boolean
        get() = graded || overlays.isNotEmpty() || background != null

    /** The canvas the effects are drawn on, once there is one. */
    val canvas: CanvasJs?
        get() = renderer?.let(::effectsCanvas)

    /** Draws the camera's frames graded by [look], from the next frame on, or as they are for null. */
    fun setLook(look: Look?) {
        val table = LookTable.of(look)
        graded = table != null
        if (table != null) effectsTable(renderer() ?: return, false, table.values.toFloatBytes())
        else renderer?.let { effectsTable(it, false, null) }
        changed()
    }

    /** Draws [overlays] over the frames, the first at the bottom, from the next frame on. */
    fun setOverlays(overlays: List<CameraOverlay>) {
        this.overlays = overlays
        val renderer = if (overlays.isEmpty()) renderer else renderer()
        if (renderer != null) {
            effectsClearOverlays(renderer)
            for (overlay in overlays) {
                val pixels = overlay.readPixels()
                effectsAddOverlay(
                    renderer, pixels.premultipliedBgra().toBytesJs(), pixels.width, pixels.height,
                    overlay.alpha.toDouble())
            }
        }
        changed()
    }

    /** Draws [background] behind the people, from the next frame on, or nothing for null. */
    fun setBackground(background: CameraBackground?) {
        this.background = background
        pictureSize = null
        if (background == null) {
            finding?.close()
            finding = null
            sentMatte = null
            renderer?.let { effectsBehind(it, NOTHING, 0.0, 0.0, 0.0) }
            changed()
            return
        }
        val renderer = renderer() ?: return
        val rgb = background.rgb
        val picture = background.opaquePixels()
        val own = background.look?.let { LookTable.of(it) }
        when {
            rgb != null -> effectsBehind(
                renderer, COLOUR, (rgb shr 16 and 0xFF) / 255.0, (rgb shr 8 and 0xFF) / 255.0, (rgb and 0xFF) / 255.0)
            picture != null -> {
                effectsPicture(renderer, picture.premultipliedBgra().toBytesJs(), picture.width, picture.height)
                pictureSize = picture.width to picture.height
                effectsBehind(renderer, PICTURE, 0.0, 0.0, 0.0)
            }
            own != null -> {
                effectsTable(renderer, true, own.values.toFloatBytes())
                effectsBehind(renderer, OWN_LOOK, 0.0, 0.0, 0.0)
            }
            else -> effectsBehind(renderer, CAMERA, 0.0, 0.0, 0.0)
        }
        if (finding == null) finding = FrameMattes(mattes)
        changed()
    }

    /**
     * Draws the current frame with the effects onto [canvas], and says whether it did: false
     * where there's no effect, no frame yet, or no renderer, and the video is the picture.
     */
    fun render(): Boolean {
        if (closed || !active) return false
        val renderer = renderer ?: return false
        val width = videoWidth(video)
        val height = videoHeight(video)
        if (width <= 0 || height <= 0) return false
        place(renderer, width, height)
        matte(renderer, width, height)
        effectsDraw(renderer, video, width, height)
        return true
    }

    /** The canvas with the current frame drawn on it with the effects, or null where [render] doesn't draw. */
    fun drawn(): CanvasJs? = if (render()) canvas else null

    /** The canvas's pixels as last drawn, [width] x [height] RGBA rows from the top, for tests. */
    fun pixels(width: Int, height: Int): ByteArray? =
        renderer?.let { effectsPixels(it, width, height).toByteArray() }

    /** Stops drawing and lets the renderer go, as the camera closes. */
    fun close() {
        closed = true
        drawing?.cancel()
        drawing = null
        finding?.close()
        finding = null
        renderer?.let(::releaseEffects)
        renderer = null
        preview.showEffects(null)
    }

    /** The renderer, made now where there's none yet; null where the browser can't draw them. */
    private fun renderer(): EffectsJs? {
        if (closed) return null
        renderer?.let { return it }
        return newEffects()?.also { renderer = it }
    }

    /** Shows the canvas in the preview and draws it with each frame while there's an effect. */
    private fun changed() {
        if (closed) return
        val canvas = canvas
        if (active && canvas != null) {
            preview.showEffects(canvas)
            if (drawing == null) {
                drawing = scope.launch {
                    while (true) {
                        nextVideoFrame(video).await<JsNumber>()
                        render()
                    }
                }
            }
            render()
        } else {
            drawing?.cancel()
            drawing = null
            preview.showEffects(null)
        }
    }

    /** Sets where the overlays and the background's picture land on a [width] x [height] frame. */
    private fun place(renderer: EffectsJs, width: Int, height: Int) {
        val visible = preview.visibleFrame
        val mirrored = preview.mirrored
        val pixels = Affine(width.toDouble(), 0.0, 0.0, height.toDouble(), 0.0, 0.0)
        overlays.forEachIndexed { index, overlay ->
            val inverse = overlayPlacement(overlay.bounds, visible, 0, mirrored).then(pixels).inverse()
            if (inverse != null) {
                effectsPlaceOverlay(renderer, index, inverse.a, inverse.b, inverse.c, inverse.d, inverse.tx, inverse.ty)
            } else {
                effectsPlaceOverlay(renderer, index, 0.0, 0.0, 0.0, 0.0, OUTSIDE, OUTSIDE)
            }
        }
        val (pictureWidth, pictureHeight) = pictureSize ?: return
        val shown = visible ?: Rect(0f, 0f, 1f, 1f)
        val bounds = backgroundBounds(pictureWidth, pictureHeight, shown.width * width, shown.height * height)
        val inverse = overlayPlacement(bounds, visible, 0, mirrored).then(pixels).inverse() ?: return
        effectsPicturePlace(renderer, inverse.a, inverse.b, inverse.c, inverse.d, inverse.tx, inverse.ty)
    }

    /**
     * Offers the segmenter this frame where it's free, and sends the renderer the newest matte
     * found on frames of this size, or none yet, which draws the camera's own picture where the
     * background would go, so a person is never lost behind it before the segmenter has seen them.
     */
    private fun matte(renderer: EffectsJs, width: Int, height: Int) {
        val finding = finding ?: return
        if (finding.wantsFrame) {
            val (smallWidth, smallHeight) = smallSize(width, height)
            videoPixels(video, smallWidth, smallHeight)?.toByteArray()?.let { bytes ->
                // A browser's frames are upright as they come.
                finding.offer(
                    smallArgbOfBgra(smallWidth, smallHeight, smallWidth * 4, SEGMENTED_SIDE, bytes::get),
                    0, opened.elapsedNow().inWholeNanoseconds, width, height)
            }
        }
        val matte = finding.latestFor(width, height)
        if (matte === sentMatte) return
        sentMatte = matte
        if (matte == null) effectsMatte(renderer, null, 0, 0)
        else effectsMatte(renderer, matte.values.toFloatBytes(), matte.width, matte.height)
    }

    private companion object {
        /** Nothing behind the people. */
        const val NOTHING = 0

        /** One colour behind the people. */
        const val COLOUR = 1

        /** A picture behind the people. */
        const val PICTURE = 2

        /** The camera's own background through its own look. */
        const val OWN_LOOK = 3

        /** The camera's own background as it is. */
        const val CAMERA = 4

        /** The longest side of the copy of a frame the segmenter reads, as the other platforms'. */
        const val SEGMENTED_SIDE = 320

        /** A point no picture covers, for a placement that collapses. */
        const val OUTSIDE = -1e9

        /** The size a [width] x [height] frame is read at for the segmenter. */
        fun smallSize(width: Int, height: Int): Pair<Int, Int> {
            val scale = minOf(1f, SEGMENTED_SIDE / maxOf(width, height).toFloat())
            return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
        }
    }
}

/** These floats as little-endian bytes, as a Float32Array reads them. */
internal fun FloatArray.toFloatBytes(): BytesJs {
    val bytes = ByteArray(size * 4)
    for (i in indices) {
        val bits = this[i].toRawBits()
        bytes[i * 4] = bits.toByte()
        bytes[i * 4 + 1] = (bits shr 8).toByte()
        bytes[i * 4 + 2] = (bits shr 16).toByte()
        bytes[i * 4 + 3] = (bits shr 24).toByte()
    }
    return bytes.toBytesJs()
}
