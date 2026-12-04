package com.xlythe.compose.camera

import android.view.Menu
import android.view.MenuItem
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.xlythe.view.camera.text.RecognizedText
import com.xlythe.view.camera.text.TextEntity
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
 * @param onCreateEntityActions Called as a phone number, address, email address, link or date in
 *   the text is selected, with the system's own actions on it in the menu, to add an item for each
 *   action of the app's own, or take any away. Each is drawn beside it as a round button with its
 *   icon, as [TextSelectionView.setEntityActionCallback] describes. Null, as by default, for the
 *   system's alone.
 * @param onEntityActionClicked Called as one of those actions is pressed, returning whether it was
 *   handled; if not, a system action does what the system says, and another item's intent starts.
 */
@Composable
fun TextSelection(
    text: RecognizedText?,
    modifier: Modifier = Modifier,
    onSelectionChanged: (String) -> Unit = {},
    onView: (TextSelectionView) -> Unit = {},
    onCreateEntityActions: ((entity: TextEntity, menu: Menu) -> Unit)? = null,
    onEntityActionClicked: (entity: TextEntity, item: MenuItem) -> Boolean = { _, _ -> false },
) {
    val changed by rememberUpdatedState(onSelectionChanged)
    val create by rememberUpdatedState(onCreateEntityActions)
    val clicked by rememberUpdatedState(onEntityActionClicked)
    // The view asks the latest lambdas as each entity is selected.
    val callback = remember {
        object : TextSelectionView.EntityActionCallback {
            override fun onCreateEntityActions(entity: TextEntity, menu: Menu) {
                create?.invoke(entity, menu)
            }

            override fun onEntityActionClicked(entity: TextEntity, item: MenuItem) =
                clicked(entity, item)
        }
    }
    val offersActions = onCreateEntityActions != null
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
            view.setEntityActionCallback(if (offersActions) callback else null)
        },
    )
}
