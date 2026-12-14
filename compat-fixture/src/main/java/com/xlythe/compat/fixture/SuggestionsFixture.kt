// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.Suggestion
import com.xlythe.view.camera.suggestionFlow
import kotlinx.coroutines.flow.Flow

fun suggestionFlowCall() {
    read<Flow<List<Suggestion>>>(stub<CameraView>().suggestionFlow())
}
