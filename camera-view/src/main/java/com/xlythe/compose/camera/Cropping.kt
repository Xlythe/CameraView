package com.xlythe.compose.camera

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.xlythe.view.camera.edit.CropView
import com.xlythe.view.camera.edit.FilterStripView
import com.xlythe.view.camera.edit.PictureEdits

/**
 * Crops, turns, flips, straightens and squares up a picture. See [CropView] for its handles,
 * what its frame snaps to, and perspective mode.
 *
 * @param modifier Modifier for layout.
 * @param picture The picture, upright, at about the screen's size. Pages and screenshot bars
 *   are found in it alone, not in the edits' overlay.
 * @param edits The edits to show, their filter and overlay drawn over the picture. New edits
 *   that differ from the view's own only in their filter, overlay or page cleanup keep its steps
 *   to undo; any other new edits start again with nothing to undo.
 * @param perspective Whether the four perspective corners show, instead of the frame.
 * @param onEditsChanged Called with the edits as each drag ends, and after each turn, flip and
 *   undo.
 * @param onView Called once with the view, to turn, flip, fix a proportion, square up a page,
 *   and undo.
 */
@Composable
fun Crop(
    modifier: Modifier = Modifier,
    picture: Bitmap? = null,
    edits: PictureEdits? = null,
    perspective: Boolean = false,
    onEditsChanged: (PictureEdits) -> Unit = {},
    onView: (CropView) -> Unit = {},
) {
    val changed by rememberUpdatedState(onEditsChanged)
    AndroidView(
        modifier = modifier,
        factory = { context ->
            CropView(context).apply {
                setOnEditsChangedListener { changed(it) }
                onView(this)
            }
        },
        update = { view ->
            // A new picture is searched for a page and bars, so only a new one is set.
            if (view.tag !== picture) {
                view.tag = picture
                view.setPicture(picture)
            }
            if (edits != null && edits != view.edits) {
                view.setEdits(edits)
            }
            view.isPerspectiveMode = perspective
        },
    )
}

/**
 * A row of the picture under each filter: tap one to choose it, and drag on the chosen one for
 * how strongly it applies. See [FilterStripView].
 *
 * @param modifier Modifier for layout.
 * @param picture The picture the thumbnails show, small and already cropped.
 * @param filters The filters offered, as [com.xlythe.view.camera.gl.ColorMatrix] makes them, or
 *   null for the library's own.
 * @param onFilterSelected Called with the chosen filter's place, its intensity and the colour
 *   matrix to pass to [PictureEdits.Builder.setColorMatrix].
 * @param onView Called once with the view, for undo.
 */
@Composable
fun FilterStrip(
    modifier: Modifier = Modifier,
    picture: Bitmap? = null,
    filters: List<FloatArray>? = null,
    onFilterSelected: (index: Int, intensity: Float, colorMatrix: FloatArray) -> Unit =
        { _, _, _ -> },
    onView: (FilterStripView) -> Unit = {},
) {
    val selected by rememberUpdatedState(onFilterSelected)
    AndroidView(
        modifier = modifier,
        factory = { context ->
            FilterStripView(context).apply {
                setOnFilterSelectedListener { index, intensity, matrix ->
                    selected(index, intensity, matrix)
                }
                filters?.let { setFilters(it) }
                onView(this)
            }
        },
        update = { view -> view.setPicture(picture) },
    )
}
