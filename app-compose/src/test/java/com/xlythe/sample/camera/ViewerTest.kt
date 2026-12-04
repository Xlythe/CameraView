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
     * The viewer is reached from the camera's last capture and the editor from the viewer, so the
     * drawer leaves both out; the viewer keeps its bar, with a way back, and the editor has its own.
     */
    @Test
    fun theDrawerLeavesOutTheViewerAndTheEditor() {
        assertEquals(DemoScreen.entries - DemoScreen.VIEWER - DemoScreen.EDITOR,
            DemoScreen.entries.filter { it.inDrawer })
        assertEquals(DemoScreen.entries - DemoScreen.EDITOR,
            DemoScreen.entries.filter { it.hasBar })
    }
}
