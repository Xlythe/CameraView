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
 * other platform's preview is, with no copy of a frame.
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
                }
            },
            modifier = modifier,
            update = { place(transform) },
        )
    }

    /** Places the video by [transform], from buffer pixels to the viewfinder's CSS pixels. */
    private fun place(transform: PreviewTransform?) {
        val geometry = transform?.geometry
        val matrix = transform?.bufferToView
        if (geometry == null || matrix == null) {
            placeVideo(video, 1, 1, 1.0, 0.0, 0.0, 1.0, 0.0, 0.0, shown = false)
            return
        }
        // Compose's pixels are the device's, and CSS's are a devicePixelRatio of them.
        val scale = 1.0 / devicePixelRatio()
        placeVideo(
            video, geometry.buffer.width, geometry.buffer.height,
            matrix.a * scale, matrix.b * scale, matrix.c * scale, matrix.d * scale,
            matrix.tx * scale, matrix.ty * scale, shown = true,
        )
    }
}
