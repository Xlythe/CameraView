// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import android.view.Menu
import android.view.MenuItem
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.xlythe.compose.camera.TextSelection
import com.xlythe.view.camera.text.RecognizedText
import com.xlythe.view.camera.text.TextEntity
import com.xlythe.view.camera.text.TextSelectionView

@Composable
fun TextSelectionEveryArgument() {
    TextSelection(
        text = stub<RecognizedText?>(),
        modifier = stub<Modifier>(),
        onSelectionChanged = stub<(String) -> Unit>(),
        onView = stub<(TextSelectionView) -> Unit>(),
        onCreateEntityActions = stub<((entity: TextEntity, menu: Menu) -> Unit)?>(),
        onEntityActionClicked = stub<(entity: TextEntity, item: MenuItem) -> Boolean>(),
    )
}

@Composable
fun TextSelectionRequiredArguments() {
    TextSelection(
        text = stub<RecognizedText?>(),
    )
}
