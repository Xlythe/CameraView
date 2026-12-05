package com.xlythe.sample.camera

import com.xlythe.view.camera.viewer.MediaView
import org.junit.Assert.assertEquals
import org.junit.Test

class ViewerTest {

    /** Edit is offered for still pictures, whatever their kind, and nothing that moves. */
    @Test
    fun onlyStillPicturesCanBeEdited() {
        val editable = listOf(MediaView.UNKNOWN, MediaView.PICTURE, MediaView.PANORAMA,
            MediaView.PHOTOSPHERE, MediaView.VIDEO, MediaView.MOTION_PHOTO,
            MediaView.SPHERICAL_VIDEO, MediaView.AUDIO, MediaView.ANIMATION).filter(::isEditable)
        assertEquals(listOf(MediaView.PICTURE, MediaView.PANORAMA, MediaView.PHOTOSPHERE,
            MediaView.MOTION_PHOTO), editable)
    }

    /**
     * Home lists the use cases; the viewer opens from a capture and the editor from the viewer,
     * so home leaves both out.
     */
    @Test
    fun homeListsEveryScreenButTheViewerAndTheEditor() {
        assertEquals(Screen.entries - Screen.HOME - Screen.VIEWER - Screen.EDITOR,
            USE_CASES.map { it.screen })
    }
}
