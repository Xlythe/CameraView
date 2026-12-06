package com.xlythe.compose.camera

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.viewinterop.AndroidView
import com.xlythe.view.camera.HighlightView

/**
 * A match to show lifted out of the preview, squared up, before the subject glows. See
 * [HighlightView.setMatch].
 *
 * @property picture What the match was found in, such as the frame text was read from.
 * @property corners Its four corners in the picture's pixels, clockwise from its top left as it
 *     reads.
 * @property pictureToView Maps the picture's pixels onto the [Highlight]'s.
 */
class HighlightMatch(
    val picture: Bitmap,
    val corners: List<Offset>,
    val pictureToView: Matrix,
) {
    init {
        require(corners.size >= 4) { "A match needs four corners" }
    }
}

/**
 * Makes something the app found in the camera's preview glow along its outline, in the look a
 * selected object has. See [HighlightView]: the glow grows onto the outline, the rest of the
 * preview dims, the phone ticks as it lands, and it follows the outline as it moves. Give this
 * the same size and place as [Camera].
 *
 * @param outline The shape to glow round, in this composable's pixels, or null to let it go. A
 *     new path moves the glow onto it.
 * @param modifier Modifier for layout.
 * @param match A match to show first, lifted and squared up, or null to put it back. An outline
 *     given while it's up takes over once it has been seen.
 */
@Composable
fun Highlight(outline: Path?, modifier: Modifier = Modifier, match: HighlightMatch? = null) {
    val applied = remember { Applied() }
    AndroidView(
        modifier = modifier,
        factory = { context -> HighlightView(context) },
        update = { view ->
            applied.applyMatch(view, match)
            if (outline !== applied.outline || !applied.outlineSet) {
                applied.outline = outline
                applied.outlineSet = true
                view.setOutline(outline?.asAndroidPath())
            }
        },
    )
}

/**
 * Makes a subject glow along the outline of a mask, as a segmenter gives one. See
 * [HighlightView.setOutline]: the subject is where the mask is opaque, and the mask is traced
 * off the main thread.
 *
 * @param mask The mask, or null to let the glow go. A new mask moves the glow onto it.
 * @param maskToView Maps the mask's pixels onto this composable's.
 * @param modifier Modifier for layout.
 * @param match A match to show first, lifted and squared up, or null to put it back.
 */
@Composable
fun Highlight(
    mask: Bitmap?,
    maskToView: Matrix,
    modifier: Modifier = Modifier,
    match: HighlightMatch? = null,
) {
    val applied = remember { Applied() }
    AndroidView(
        modifier = modifier,
        factory = { context -> HighlightView(context) },
        update = { view ->
            applied.applyMatch(view, match)
            if (mask !== applied.mask || !applied.outlineSet) {
                applied.mask = mask
                applied.outlineSet = true
                if (mask == null) {
                    view.setOutline(null)
                } else {
                    view.setOutline(mask, maskToView)
                }
            }
        },
    )
}

/** What a [Highlight] last gave its view, so only changes reach it. */
private class Applied {
    /** The outline last given. */
    var outline: Path? = null

    /** The mask last given. */
    var mask: Bitmap? = null

    /** Whether an outline or a mask has been given at all. */
    var outlineSet = false

    /** The match last given. */
    var match: HighlightMatch? = null

    /** Gives the view the match, if it changed. */
    fun applyMatch(view: HighlightView, match: HighlightMatch?) {
        if (match === this.match) {
            return
        }
        this.match = match
        if (match == null) {
            view.clearMatch()
            return
        }
        val corners = FloatArray(8)
        for (i in 0 until 4) {
            corners[i * 2] = match.corners[i].x
            corners[i * 2 + 1] = match.corners[i].y
        }
        view.setMatch(match.picture, corners, match.pictureToView)
    }
}
