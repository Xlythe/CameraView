// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import com.xlythe.compose.camera.CameraController
import com.xlythe.compose.camera.barcodes
import com.xlythe.view.camera.Barcode
import kotlinx.coroutines.flow.Flow

fun barcodesEveryArgument() {
    read<Flow<List<Barcode>>>(stub<CameraController>().barcodes(
        formats = stub<IntArray>(),
    ))
}
