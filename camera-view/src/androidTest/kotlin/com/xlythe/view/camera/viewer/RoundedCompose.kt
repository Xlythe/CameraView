package com.xlythe.view.camera.viewer

import android.view.View
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.viewinterop.AndroidView

/**
 * A view inside a composition that clips it to a rounded rectangle, as Modifier.clip does, and
 * fades it by [alpha], for the device tests of HDR under Compose's clip and alpha.
 */
object RoundedCompose {
    /** The alpha the view is drawn with. */
    @JvmField
    val alpha = mutableFloatStateOf(1f)

    /** The corner radius, in pixels. */
    const val RADIUS = 160f

    private val rounded = object : Shape {
        override fun createOutline(size: Size, layoutDirection: LayoutDirection,
                density: Density): Outline =
            Outline.Rounded(RoundRect(0f, 0f, size.width, size.height, CornerRadius(RADIUS)))
    }

    /** Puts a view in the composition, clipped and faded. */
    @JvmStatic
    fun show(composeView: ComposeView, child: View) {
        composeView.setContent {
            AndroidView(factory = { child }, modifier = Modifier.graphicsLayer {
                this.alpha = RoundedCompose.alpha.floatValue
                this.shape = rounded
                this.clip = true
            })
        }
    }
}
