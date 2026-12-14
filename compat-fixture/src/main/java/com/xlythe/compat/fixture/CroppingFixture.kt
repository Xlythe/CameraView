// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.xlythe.compose.camera.Crop
import com.xlythe.compose.camera.FilterStrip
import com.xlythe.view.camera.edit.CropView
import com.xlythe.view.camera.edit.FilterStripView
import com.xlythe.view.camera.edit.PictureEdits

@Composable
fun CropEveryArgument() {
    Crop(
        modifier = stub<Modifier>(),
        picture = stub<Bitmap?>(),
        edits = stub<PictureEdits?>(),
        perspective = stub<Boolean>(),
        onEditsChanged = stub<(PictureEdits) -> Unit>(),
        onView = stub<(CropView) -> Unit>(),
    )
}

@Composable
fun CropRequiredArguments() {
    Crop()
}

@Composable
fun FilterStripEveryArgument() {
    FilterStrip(
        modifier = stub<Modifier>(),
        picture = stub<Bitmap?>(),
        filters = stub<List<FloatArray>?>(),
        onFilterSelected = stub<(index: Int, intensity: Float, colorMatrix: FloatArray) -> Unit>(),
        onView = stub<(FilterStripView) -> Unit>(),
    )
}

@Composable
fun FilterStripRequiredArguments() {
    FilterStrip()
}
