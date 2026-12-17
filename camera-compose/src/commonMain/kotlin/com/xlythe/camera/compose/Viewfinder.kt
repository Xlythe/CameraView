package com.xlythe.camera.compose

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.LayoutScopeMarker
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection

/**
 * Shows what [session]'s camera sees, upright and, for a front camera, mirrored, over the space
 * [modifier] gives it, and lays [overlay] over it.
 *
 * The camera's frames are placed as Compose's Image places a picture of their shape: scaled by
 * [contentScale] and placed by [alignment]. [ContentScale.Crop], the default, fills the
 * viewfinder and crops what overflows it evenly; [ContentScale.Fit] shows every pixel and leaves
 * the rest of the viewfinder clear. Nothing is drawn outside the viewfinder, and nothing at all
 * until the camera streams: the viewfinder has no background of its own, so whatever is behind
 * it shows, and an app draws its own.
 *
 * The viewfinder only shows the session's camera. Opening and closing it is the session's, so
 * the camera stays open while no viewfinder shows it.
 *
 * @param session The camera to show. See [rememberCameraSession].
 * @param modifier Modifier for layout. The viewfinder has no size of its own, so it's sized here.
 * @param contentScale How the camera's frames are scaled to the viewfinder.
 * @param alignment Where the scaled frames sit in the viewfinder.
 * @param tapToFocus Whether a tap or a click focuses and meters where it lands, as
 *  [CameraSession.focusAt] does, where the camera can. So do Enter and the space bar, at the
 *  middle of the viewfinder, while it has the keyboard's focus, and a screen reader's activate.
 * @param pinchToZoom Whether pinching zooms, as [CameraSession.setZoomRatio] does, where the
 *  camera can. So do a mouse's wheel, the plus and minus keys while the viewfinder has the
 *  keyboard's focus, and a screen reader's adjust, which reads the zoom as a value in its range.
 * @param overlay Laid over the frames, filling the viewfinder, with [ViewfinderScope] to place
 *  what the camera reports on the part of the scene it means and to turn a tap into a point to
 *  focus on. What it handles itself, as a button does a tap, never reaches the viewfinder.
 */
@Composable
public fun Viewfinder(
    session: CameraSession,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    alignment: Alignment = Alignment.Center,
    tapToFocus: Boolean = true,
    pinchToZoom: Boolean = true,
    overlay: @Composable ViewfinderScope.() -> Unit = {},
) {
    val preview by session.preview.collectAsState()
    val layoutDirection = LocalLayoutDirection.current
    // The transform as it stands, which the gestures read as they land.
    val current = remember { TransformHolder() }
    BoxWithConstraints(
        modifier.viewfinderGestures(session, { current.transform }, tapToFocus, pinchToZoom)
            .clipToBounds(),
    ) {
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
        val height =
            if (constraints.hasBoundedHeight) constraints.maxHeight else constraints.minHeight
        // Keyed by the camera, so another camera's preview is a new piece of composition and the
        // last one's leaves it.
        val transform = preview?.let { camera ->
            key(camera) {
                val geometry by camera.geometry.collectAsState()
                val now = geometry
                remember(now, width, height, contentScale, alignment, layoutDirection) {
                    now?.let {
                        previewTransform(
                            it, Size(width.toFloat(), height.toFloat()), contentScale, alignment,
                            layoutDirection)
                    }
                }.also { camera.Content(it, Modifier.fillMaxSize()) }
            }
        }
        SideEffect { current.transform = transform }
        val scope = remember(this, transform) { MappedViewfinderScope(this, transform) }
        scope.overlay()
    }
}

/**
 * The viewfinder as it was before it took gestures: it shows the camera and takes no tap, pinch,
 * key or screen reader action, as `tapToFocus` and `pinchToZoom` both false do now.
 */
@Deprecated(
    "Kept for binary compatibility: the viewfinder now takes tap to focus and pinch to zoom.",
    level = DeprecationLevel.HIDDEN,
)
@Composable
public fun Viewfinder(
    session: CameraSession,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    alignment: Alignment = Alignment.Center,
    overlay: @Composable ViewfinderScope.() -> Unit = {},
) {
    Viewfinder(
        session, modifier, contentScale, alignment, tapToFocus = false, pinchToZoom = false,
        overlay = overlay)
}

/** The viewfinder's transform, as the last composition placed the frames. */
private class TransformHolder {
    /** Null while nothing shows. Written by composition, read by gestures, on the main thread. */
    var transform: PreviewTransform? = null
}

/**
 * What a [Viewfinder]'s overlay places its content with: a [BoxScope] over the whole viewfinder,
 * and the mapping between the viewfinder and the camera's frames.
 *
 * Frame coordinates run from (0, 0) at the top left of the camera's frame, as its sensor reads
 * it, to (1, 1) at its bottom right: before the frame is turned upright or mirrored, so they
 * don't change as the device turns. A point the camera reports, a face or a focus area, is in
 * them, and so is the point a camera is asked to focus on.
 *
 * Viewfinder coordinates are pixels from the viewfinder's top left, which is the overlay's too.
 * Each mapping is null until the open camera's frames are known, as there's nothing to map onto.
 */
@LayoutScopeMarker
@Stable
public interface ViewfinderScope : BoxScope {
    /** Where a point of the frame shows on the viewfinder: outside it where it's cropped off. */
    public fun toView(framePoint: Offset): Offset?

    /**
     * Where a region of the frame shows on the viewfinder: the bounds of its corners, which the
     * frame's turn and mirroring reorder.
     */
    public fun toView(frameRect: Rect): Rect?

    /**
     * The point of the frame shown at a point of the viewfinder, such as a tap, to focus on.
     * Null where the viewfinder shows no part of the frame there, beside a frame fitted inside it.
     */
    public fun toFrame(viewPoint: Offset): Offset?
}

/** The overlay's scope, mapping through the viewfinder's [transform] as it stands. */
private class MappedViewfinderScope(
    box: BoxScope,
    /** The frames' place on the viewfinder, or null while there's none. */
    private val transform: PreviewTransform?,
) : ViewfinderScope, BoxScope by box {
    override fun toView(framePoint: Offset): Offset? = transform?.frameToView(framePoint)

    override fun toView(frameRect: Rect): Rect? = transform?.frameToView(frameRect)

    override fun toFrame(viewPoint: Offset): Offset? = transform?.viewToFrame(viewPoint)
}
