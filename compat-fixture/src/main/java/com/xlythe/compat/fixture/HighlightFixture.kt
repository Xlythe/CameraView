// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import com.xlythe.compose.camera.Highlight
import com.xlythe.compose.camera.HighlightMatch

fun highlightMatchEveryArgument() {
    read<HighlightMatch>(HighlightMatch(
        picture = stub<Bitmap>(),
        corners = stub<List<Offset>>(),
        pictureToView = stub<Matrix>(),
    ))
}

fun highlightMatchProperties(value: HighlightMatch) {
    read<Bitmap>(value.picture)
    read<List<Offset>>(value.corners)
    read<Matrix>(value.pictureToView)
}

@Composable
fun HighlightEveryArgument() {
    Highlight(
        outline = stub<Path?>(),
        modifier = stub<Modifier>(),
        match = stub<HighlightMatch?>(),
    )
}

@Composable
fun HighlightRequiredArguments() {
    Highlight(
        outline = stub<Path?>(),
    )
}

@Composable
fun HighlightEveryArgument2() {
    Highlight(
        mask = stub<Bitmap?>(),
        maskToView = stub<Matrix>(),
        modifier = stub<Modifier>(),
        match = stub<HighlightMatch?>(),
    )
}

@Composable
fun HighlightRequiredArguments2() {
    Highlight(
        mask = stub<Bitmap?>(),
        maskToView = stub<Matrix>(),
    )
}
