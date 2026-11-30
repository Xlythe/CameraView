package com.xlythe.view.camera.viewer

import android.app.Activity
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner

/**
 * A view inside a composition that clips it to a rounded rectangle, as Modifier.clip does, and
 * fades, turns and mirrors it by [alpha], [rotation] and [scaleX], for the device tests of HDR
 * under Compose's own transforms.
 */
object RoundedCompose {
    /** The alpha the view is drawn with. */
    @JvmField
    val alpha = mutableFloatStateOf(1f)

    /** The alpha of a layer around it, as a faded parent composable would draw it. */
    @JvmField
    val parentAlpha = mutableFloatStateOf(1f)

    /** How far the view is turned, in degrees. */
    @JvmField
    val rotation = mutableFloatStateOf(0f)

    /** The view's horizontal scale; -1 mirrors it. */
    @JvmField
    val scaleX = mutableFloatStateOf(1f)

    /** The corner radius, in pixels. */
    const val RADIUS = 160f

    private val rounded = object : Shape {
        override fun createOutline(size: Size, layoutDirection: LayoutDirection,
                density: Density): Outline =
            Outline.Rounded(RoundRect(0f, 0f, size.width, size.height, CornerRadius(RADIUS)))
    }

    /**
     * Puts a view in the composition, clipped and faded. The test activity is a plain Activity,
     * so the window is given the lifecycle and saved state a composition looks up.
     */
    @JvmStatic
    fun show(composeView: ComposeView, child: View) {
        val decor = (composeView.context as Activity).window.decorView
        val owner = ResumedOwner()
        decor.setViewTreeLifecycleOwner(owner)
        decor.setViewTreeSavedStateRegistryOwner(owner)
        composeView.setContent {
            AndroidView(factory = { child }, modifier = Modifier.graphicsLayer {
                this.alpha = RoundedCompose.parentAlpha.floatValue
            }.graphicsLayer {
                this.alpha = RoundedCompose.alpha.floatValue
                this.rotationZ = RoundedCompose.rotation.floatValue
                this.scaleX = RoundedCompose.scaleX.floatValue
                this.shape = rounded
                this.clip = true
            })
        }
    }
}

/** A lifecycle that is always resumed, with empty saved state. */
private class ResumedOwner : LifecycleOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)

    init {
        savedState.performRestore(null)
        registry.currentState = Lifecycle.State.RESUMED
    }

    override val lifecycle: Lifecycle
        get() = registry

    override val savedStateRegistry: SavedStateRegistry
        get() = savedState.savedStateRegistry
}
