package com.xlythe.compose.camera

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.xlythe.view.camera.text.RecognizedText
import com.xlythe.view.camera.text.TextSelectionView

/**
 * Lets the user select and copy recognised text, laid over what it was read from. See
 * [TextSelectionView]: long-press a word, drag the handles, and copy from the platform's own
 * toolbar. Text from [CameraController.enterTextRecognizer] is in [Camera]'s coordinates, so give
 * this the same size and place as the camera.
 *
 * @param text The text to select from, in this composable's coordinates, or null for none.
 *   Changing it clears the selection, so hold it still while the user selects.
 * @param modifier Modifier for layout.
 * @param onSelectionChanged Called with what is selected, or an empty string for nothing.
 * @param onView Called once with the view, for selecting everything or copying.
 */
@Composable
fun TextSelection(
    text: RecognizedText?,
    modifier: Modifier = Modifier,
    onSelectionChanged: (String) -> Unit = {},
    onView: (TextSelectionView) -> Unit = {},
) {
    val changed by rememberUpdatedState(onSelectionChanged)
    AndroidView(
        modifier = modifier,
        factory = { context ->
            TextSelectionView(context).apply {
                setOnSelectionChangedListener { changed(it) }
                onView(this)
            }
        },
        update = { view ->
            if (view.text != text) {
                view.setText(text)
            }
        },
    )
}
