package com.xlythe.camera.compose.web

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.WebElementView
import org.w3c.dom.HTMLElement

/**
 * Shows [factory]'s element in the place this composable takes, under the page's Compose canvas,
 * which is left clear there. Compose puts HTML elements over its canvas, so a preview or a video
 * there would hide what the app draws over it; under the canvas, the app's grid, buttons and
 * overlays show over it as they do on every other platform.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun Underlay(factory: () -> HTMLElement, modifier: Modifier, update: (HTMLElement) -> Unit) {
    WebElementView(
        factory = factory,
        modifier = modifier.drawBehind { drawRect(Color.Black, blendMode = BlendMode.Clear) },
        update = { element ->
            placeUnderCanvas(element)
            update(element)
        },
    )
}
