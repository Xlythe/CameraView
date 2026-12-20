package com.xlythe.camera.compose.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import com.xlythe.camera.compose.CameraPreview
import com.xlythe.camera.compose.PreviewGeometry
import com.xlythe.camera.compose.PreviewTransform
import com.xlythe.camera.compose.Resolution
import kotlinx.browser.document
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.w3c.dom.HTMLElement

/**
 * A browser camera's preview: its video element, placed over the viewfinder's bounds by the
 * viewfinder's transform as a CSS matrix, so it's cropped, aligned and mirrored exactly as every
 * other platform's preview is, with no copy of a frame. While the session has an effect to draw,
 * the canvas [WebEffects] draws on shows over the video, placed the same way.
 */
internal class WebPreview(
    /** The video element showing the camera's stream. */
    private val video: VideoJs,
    /** Whether the frames show mirrored, as a front camera's do. */
    val mirrored: Boolean,
) : CameraPreview {
    /** How the frames lie, from the stream's size. */
    private val mutableGeometry = MutableStateFlow(
        PreviewGeometry(Resolution(videoWidth(video), videoHeight(video)), 0, mirrored))

    override val geometry: StateFlow<PreviewGeometry?> = mutableGeometry.asStateFlow()

    /**
     * The part of the frame the viewfinder shows, in frame coordinates, which captures keep to,
     * or null where no viewfinder shows the camera, which captures the whole frame.
     */
    var visibleFrame: Rect? = null
        private set

    /** The element the video is shown in, once the viewfinder shows the preview. */
    private var container: HTMLElement? = null

    /** The canvas the effects are drawn on, while it's shown in place of the video. */
    private var effects: CanvasJs? = null

    /** The viewfinder's transform as last placed. */
    private var placed: PreviewTransform? = null

    /** The session's effects on this camera, which draw what the preview shows while they're set. */
    var drawing: WebEffects? = null

    /**
     * What the preview shows now, before any mirroring, as RGBA rows from the top: the frame
     * drawn with the effects where there's one, the video's own frame otherwise; or null where
     * there's no frame yet.
     */
    fun shownRgba(): Triple<Int, Int, ByteArray>? {
        val width = videoWidth(video)
        val height = videoHeight(video)
        if (width <= 0 || height <= 0) return null
        val effects = drawing
        if (effects != null && effects.render()) {
            return effects.pixels(width, height)?.let { Triple(width, height, it) }
        }
        val bgra = videoPixels(video, width, height)?.toByteArray() ?: return null
        for (i in bgra.indices step 4) {
            val blue = bgra[i]
            bgra[i] = bgra[i + 2]
            bgra[i + 2] = blue
        }
        return Triple(width, height, bgra)
    }

    /**
     * Shows [canvas], the effects' canvas, over the video, or the video alone again for null.
     * The canvas is placed as the video is.
     */
    fun showEffects(canvas: CanvasJs?) {
        val shown = effects
        if (shown != null && shown != canvas) placeElement(shown, 1, 1, 1.0, 0.0, 0.0, 1.0, 0.0, 0.0, shown = false)
        effects = canvas
        val container = container
        if (canvas != null && container != null) appendElement(container, canvas)
        place(placed)
    }

    /** Says the frames are now [width] by [height], as a phone turning makes them. */
    fun sized(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val now = mutableGeometry.value
        if (now.buffer.width != width || now.buffer.height != height) {
            mutableGeometry.value = PreviewGeometry(Resolution(width, height), 0, mirrored)
        }
    }

    @Composable
    override fun Content(transform: PreviewTransform?, modifier: Modifier) {
        SideEffect { visibleFrame = transform?.visibleFrame }
        Underlay(
            factory = {
                (document.createElement("div") as HTMLElement).apply {
                    style.setProperty("position", "relative")
                    style.setProperty("overflow", "hidden")
                    style.setProperty("pointer-events", "none")
                    appendChild(video.unsafeCast<HTMLElement>())
                    effects?.let { appendElement(this, it) }
                    container = this
                }
            },
            modifier = modifier,
            update = { place(transform) },
        )
    }

    /** Places the video by [transform], from buffer pixels to the viewfinder's CSS pixels. */
    private fun place(transform: PreviewTransform?) {
        placed = transform
        val geometry = transform?.geometry
        val matrix = transform?.bufferToView
        val effects = effects
        if (geometry == null || matrix == null) {
            placeVideo(video, 1, 1, 1.0, 0.0, 0.0, 1.0, 0.0, 0.0, shown = false)
            effects?.let { placeElement(it, 1, 1, 1.0, 0.0, 0.0, 1.0, 0.0, 0.0, shown = false) }
            return
        }
        // Compose's pixels are the device's, and CSS's are a devicePixelRatio of them.
        val scale = 1.0 / devicePixelRatio()
        val width = geometry.buffer.width
        val height = geometry.buffer.height
        placeVideo(
            video, width, height,
            matrix.a * scale, matrix.b * scale, matrix.c * scale, matrix.d * scale,
            matrix.tx * scale, matrix.ty * scale, shown = true,
        )
        // The video stays shown under the canvas, as a browser only says when a shown video
        // has a new frame.
        effects?.let {
            placeElement(
                it, width, height,
                matrix.a * scale, matrix.b * scale, matrix.c * scale, matrix.d * scale,
                matrix.tx * scale, matrix.ty * scale, shown = true,
            )
        }
    }
}
