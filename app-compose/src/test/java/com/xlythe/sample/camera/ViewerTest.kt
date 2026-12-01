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

    /** The editor is reached from the viewer, so the drawer leaves it out. */
    @Test
    fun theDrawerLeavesOutTheEditor() {
        assertEquals(DemoScreen.entries - DemoScreen.EDITOR,
            DemoScreen.entries.filter { it.inDrawer })
    }
}
