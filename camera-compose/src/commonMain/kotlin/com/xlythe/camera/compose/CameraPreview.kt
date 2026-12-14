package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.StateFlow

/**
 * What an open camera streams to a [Viewfinder], which its platform provides and draws. The
 * viewfinder lays the frames out from [geometry] and hands [Content] the result; how frames
 * reach the screen, through a texture, a layer or an image each, is the platform's.
 */
internal interface CameraPreview {
    /**
     * How the frames lie now, or null until the platform knows. It changes as the display turns
     * or the stream is rebuilt at another size, and the camera stays open through it.
     */
    val geometry: StateFlow<PreviewGeometry?>

    /**
     * Draws the frames over [modifier]'s bounds, each buffer pixel where [transform] puts it.
     * Composed for as long as a viewfinder shows this camera, from before the first frame, as a
     * platform may only start streaming once its surface is in place; the transform is null
     * until [geometry] and the viewfinder's size are known, and nothing shows until then.
     */
    @Composable
    fun Content(transform: PreviewTransform?, modifier: Modifier)
}
