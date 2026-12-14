package com.xlythe.camera.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Fills the space it's given and draws nothing. Until the shared camera API arrives, it's what
 * holds every target to compiling and composing Compose code.
 */
@Composable
internal fun Placeholder(modifier: Modifier = Modifier) {
    Box(modifier)
}
