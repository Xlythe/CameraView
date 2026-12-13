// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.xlythe.compose.camera.ObjectSelection
import com.xlythe.view.camera.edit.Selection
import com.xlythe.view.camera.edit.SelectionView

@Composable
fun ObjectSelectionEveryArgument() {
    ObjectSelection(
        modifier = stub<Modifier>(),
        canvasWidth = stub<Float>(),
        canvasHeight = stub<Float>(),
        selection = stub<Selection?>(),
        onTap = stub<(x: Float, y: Float) -> Unit>(),
        onLoop = stub<(loop: FloatArray) -> Unit>(),
        onView = stub<(SelectionView) -> Unit>(),
    )
}

@Composable
fun ObjectSelectionRequiredArguments() {
    ObjectSelection()
}
