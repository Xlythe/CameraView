package com.xlythe.compose.camera

import android.graphics.RectF
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.viewinterop.AndroidView
import com.xlythe.view.camera.HighlightView

/**
 * Highlights an area of the camera's preview that the app chooses, in the barcode highlight's
 * look. See [HighlightView]: brackets of light grow onto the area, the rest of the preview dims
 * round it, the phone ticks as they land, and they follow the area as it moves. Give this the same
 * size and place as [Camera], and the area in its coordinates.
 *
 * @param area The area to highlight, in pixels, or null to let the highlight go.
 * @param modifier Modifier for layout.
 */
@Composable
fun Highlight(area: Rect?, modifier: Modifier = Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { context -> HighlightView(context) },
        update = { view ->
            val current = view.highlight
            if (area == null) {
                view.setHighlight(null)
            } else if (current == null || current.left != area.left || current.top != area.top
                || current.right != area.right || current.bottom != area.bottom) {
                view.setHighlight(RectF(area.left, area.top, area.right, area.bottom))
            }
        },
    )
}
