package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Rect

/**
 * A second camera drawn into a part of the open camera's frames, picture in picture, as phones'
 * dual video modes draw it: in the preview and at the same place in every recording, as
 * [CameraSession.setRecordingInset] sets it. Pictures are of the open camera alone.
 *
 * The open camera's frames are drawn first, behind the people where a [CameraSession] background
 * is set, then graded by its look; the inset goes over that, as the second camera shows it, with
 * its own colours, as a phone's dual video shows each camera as it is; the overlays go over both.
 */
public data class RecordingInset(
    /** The camera drawn, one that [CameraCapabilities.recordingInset] lists. */
    public val camera: CameraId,
    /**
     * Where it's drawn, as fractions of the part of the frame the viewfinder shows, from its top
     * left: each edge from 0 to 1. The second camera's picture fills it, cut to its shape about
     * its middle.
     */
    public val bounds: Rect,
) {
    init {
        require(
            bounds.left >= 0f && bounds.top >= 0f && bounds.right <= 1f && bounds.bottom <= 1f &&
                bounds.width > 0f && bounds.height > 0f,
        ) { "An inset's bounds are inside 0 to 1, and not empty: $bounds" }
    }
}
