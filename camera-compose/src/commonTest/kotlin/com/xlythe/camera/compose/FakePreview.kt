package com.xlythe.camera.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A renderer that draws nothing and records what a viewfinder asks of it: the transforms it's
 * composed with, and how often it enters and leaves the composition.
 */
internal class FakePreview(
    geometry: PreviewGeometry?,
    /** The test tag its content takes, to find it on screen. */
    private val tag: String = TAG,
) : CameraPreview {
    /** How the frames lie, for a test to turn the display or rebuild the stream. */
    val geometryFlow = MutableStateFlow(geometry)

    override val geometry: StateFlow<PreviewGeometry?> = geometryFlow

    /** Every transform a composition was applied with, in order. */
    val transforms = mutableListOf<PreviewTransform?>()

    /** How many times the content entered the composition. */
    var attaches = 0
        private set

    /** How many times it left. */
    var detaches = 0
        private set

    /** Whether the content is in the composition now. */
    val attached: Boolean
        get() = attaches > detaches

    @Composable
    override fun Content(transform: PreviewTransform?, modifier: Modifier) {
        SideEffect { transforms += transform }
        DisposableEffect(Unit) {
            attaches++
            onDispose { detaches++ }
        }
        Box(modifier.testTag(tag))
    }

    companion object {
        /** The tag a preview takes unless a test names another. */
        const val TAG = "preview"
    }
}
