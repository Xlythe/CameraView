// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.xlythe.compose.camera.Overlays
import com.xlythe.view.camera.edit.Overlay
import com.xlythe.view.camera.edit.OverlayView

@Composable
fun OverlaysEveryArgument() {
    Overlays(
        modifier = stub<Modifier>(),
        canvasWidth = stub<Float>(),
        canvasHeight = stub<Float>(),
        overlays = stub<List<Overlay>?>(),
        dropTarget = stub<Boolean>(),
        onOverlaysChanged = stub<(List<Overlay>) -> Unit>(),
        onSelectionChanged = stub<(Overlay?) -> Unit>(),
        onView = stub<(OverlayView) -> Unit>(),
    )
}

@Composable
fun OverlaysRequiredArguments() {
    Overlays()
}
