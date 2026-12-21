package com.xlythe.camera.compose.web

import androidx.compose.ui.geometry.Rect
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

    /** The second camera's video, drawn into the frames as the session's inset, or null. */
    private var inset: VideoJs? = null

    /** Where the inset goes, as fractions of what the viewfinder shows. */
    private var insetBounds: Rect? = null

    /** Whether the inset's camera shows mirrored in its own preview, and so in the inset. */
    private var insetMirrored = false

    /** When the camera opened, which the segmenter's frames are stamped from. */
    private val opened = TimeSource.Monotonic.markNow()

    /** Whether any effect is set. */
    val active: Boolean
        get() = graded || overlays.isNotEmpty() || background != null || inset != null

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
     * Draws [video], a second camera's, into [bounds] of what the viewfinder shows, over the look
     * and under the overlays, mirrored where [mirrored] says its own preview is, filling them and
     * cut about its middle; or no inset for null.
     */
    fun setInset(video: VideoJs?, bounds: Rect?, mirrored: Boolean) {
        val shown = video?.takeIf { bounds != null }
        inset = shown
        insetBounds = bounds
        insetMirrored = mirrored
        val renderer = if (shown == null) renderer else renderer()
        renderer?.let { effectsInset(it, shown) }
        changed()
    }

    /**
     * Draws the current frame with the effects onto [canvas], and says whether it did: false
     * where there's no effect, no frame yet, or no renderer, and the video is the picture.
     */
    fun render(): Boolean = render(video)

    /** Draws [source], this camera's video or a frame of it, as [render] draws the current frame. */
    private fun render(source: JsAny): Boolean {
        if (closed || !active) return false
        val renderer = renderer ?: return false
        val width = videoWidth(video)
        val height = videoHeight(video)
        if (width <= 0 || height <= 0) return false
        place(renderer, width, height)
        matte(renderer, width, height)
        effectsDraw(renderer, source, width, height)
        return true
    }

    /** The canvas with the current frame drawn on it with the effects, or null where [render] doesn't draw. */
    fun drawn(): CanvasJs? = if (render()) canvas else null

    /** The canvas with [source], the video or a frame of it, drawn with the effects, or null where there are none. */
    fun drawnFrom(source: JsAny): CanvasJs? = if (render(source)) canvas else null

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
        val shown = visible ?: Rect(0f, 0f, 1f, 1f)
        placeInset(renderer, width, height, shown, pixels)
        val (pictureWidth, pictureHeight) = pictureSize ?: return
        val bounds = backgroundBounds(pictureWidth, pictureHeight, shown.width * width, shown.height * height)
        val inverse = overlayPlacement(bounds, visible, 0, mirrored).then(pixels).inverse() ?: return
        effectsPicturePlace(renderer, inverse.a, inverse.b, inverse.c, inverse.d, inverse.tx, inverse.ty)
    }

    /**
     * Sets where the inset lands on a [width] x [height] frame whose shown part is [shown], and
     * what of the second camera's frame fills it: as much as keeps the bounds' shape, about its
     * middle, as every platform cuts it.
     */
    private fun placeInset(renderer: EffectsJs, width: Int, height: Int, shown: Rect, pixels: Affine) {
        val video = inset ?: return
        val bounds = insetBounds ?: return
        val insetWidth = videoWidth(video)
        val insetHeight = videoHeight(video)
        if (insetWidth <= 0 || insetHeight <= 0) return
        val onBounds = overlayPlacement(bounds, preview.visibleFrame, 0, preview.mirrored).then(pixels).inverse()
            ?: return
        val shape = bounds.width * shown.width * width / (bounds.height * shown.height * height)
        val pictureShape = insetWidth / insetHeight.toFloat()
        val cutWidth = if (pictureShape > shape) insetHeight * shape else insetWidth.toFloat()
        val cutHeight = if (pictureShape > shape) insetHeight.toFloat() else insetWidth / shape
        val left = (insetWidth - cutWidth) / 2.0
        val top = (insetHeight - cutHeight) / 2.0
        // A mirrored inset reads its picture from the right.
        val across = if (insetMirrored) -cutWidth.toDouble() else cutWidth.toDouble()
        val from = if (insetMirrored) left + cutWidth else left
        effectsPlaceInset(
            renderer, onBounds.a, onBounds.b, onBounds.c, onBounds.d, onBounds.tx, onBounds.ty,
            across, 0.0, 0.0, cutHeight.toDouble(), from, top)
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
