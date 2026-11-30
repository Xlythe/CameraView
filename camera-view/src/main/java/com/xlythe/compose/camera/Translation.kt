package com.xlythe.compose.camera

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.xlythe.view.camera.text.TranslatedText
import com.xlythe.view.camera.text.TranslatedTextView

/**
 * Draws [TranslatedText] over what its text was read from: each block filled with the colour
 * around it, and the app's text drawn in it. See [TranslatedTextView]. Text from
 * [CameraController.enterTextRecognizer] is in [Camera]'s coordinates, so give this the same size
 * and place as the camera. For a picture shown in [Media], pass it to [Media] instead, which
 * follows the picture as it is zoomed.
 *
 * @param text The text to draw, in this composable's coordinates, or null for none.
 * @param modifier Modifier for layout.
 */
@Composable
fun Translation(
    text: TranslatedText?,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        modifier = modifier,
        factory = { context -> TranslatedTextView(context) },
        update = { view ->
            if (view.text !== text) {
                view.text = text
            }
        },
    )
}
