// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.xlythe.compose.camera.BrushPanel
import com.xlythe.compose.camera.DrawingSurface
import com.xlythe.view.camera.edit.Brush
import com.xlythe.view.camera.edit.Drawing
import com.xlythe.view.camera.edit.DrawingView

@Composable
fun DrawingSurfaceEveryArgument() {
    DrawingSurface(
        modifier = stub<Modifier>(),
        drawing = stub<Drawing?>(),
        brush = stub<Brush>(),
        tool = stub<Int>(),
        eraseMode = stub<Int>(),
        fingerDrawing = stub<Boolean>(),
        onDrawingChanged = stub<(Drawing) -> Unit>(),
        onView = stub<(DrawingView) -> Unit>(),
    )
}

@Composable
fun DrawingSurfaceRequiredArguments() {
    DrawingSurface()
}

@Composable
fun BrushPanelEveryArgument() {
    BrushPanel(
        modifier = stub<Modifier>(),
        brush = stub<Brush>(),
        onBrushChange = stub<(Brush) -> Unit>(),
        brushes = stub<List<Brush>>(),
        colors = stub<IntArray?>(),
    )
}

@Composable
fun BrushPanelRequiredArguments() {
    BrushPanel(
        brush = stub<Brush>(),
        onBrushChange = stub<(Brush) -> Unit>(),
    )
}
