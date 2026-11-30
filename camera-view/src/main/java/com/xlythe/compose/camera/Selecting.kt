package com.xlythe.compose.camera

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.xlythe.view.camera.edit.ObjectSelector
import com.xlythe.view.camera.edit.Selection
import com.xlythe.view.camera.edit.SelectionView

/**
 * The overlay a user picks an object out of a picture with, by tapping it or drawing a loop
 * around it. See [SelectionView]. Hand the tap or the loop to an [ObjectSelector], off the main
 * thread, and pass the [Selection] it returns back in to show it.
 *
 * @param modifier Modifier for layout, over the picture.
 * @param canvasWidth The picture's width in pixels, which the tap and the loop are reported in.
 * @param canvasHeight The picture's height in pixels.
 * @param selection The selection to show as a tint over its object, or null for none.
 * @param onTap Called with where a tap landed, in the picture's pixels.
 * @param onLoop Called with a loop's points, x then y, in the picture's pixels.
 * @param onView Called once with the view, to change its highlight colour.
 */
@Composable
fun ObjectSelection(
    modifier: Modifier = Modifier,
    canvasWidth: Float = 0f,
    canvasHeight: Float = 0f,
    selection: Selection? = null,
    onTap: (x: Float, y: Float) -> Unit = { _, _ -> },
    onLoop: (loop: FloatArray) -> Unit = {},
    onView: (SelectionView) -> Unit = {},
) {
    val tapped by rememberUpdatedState(onTap)
    val looped by rememberUpdatedState(onLoop)
    AndroidView(
        modifier = modifier,
        factory = { context ->
            SelectionView(context).apply {
                setOnSelectListener(object : SelectionView.OnSelectListener {
                    override fun onTap(x: Float, y: Float) = tapped(x, y)
                    override fun onLoop(loop: FloatArray) = looped(loop)
                })
                onView(this)
            }
        },
        update = { view ->
            view.setCanvasSize(canvasWidth, canvasHeight)
            if (view.selection !== selection) {
                view.setSelection(selection)
            }
        },
    )
}
