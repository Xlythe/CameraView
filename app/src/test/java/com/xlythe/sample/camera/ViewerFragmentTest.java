package com.xlythe.sample.camera;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.xlythe.view.camera.viewer.MediaView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 33)
public class ViewerFragmentTest {

    /** Edit is offered for still pictures, whatever their kind, and nothing that moves. */
    @Test
    public void onlyStillPicturesCanBeEdited() {
        assertTrue(ViewerFragment.isEditable(MediaView.PICTURE));
        assertTrue(ViewerFragment.isEditable(MediaView.PANORAMA));
        assertTrue(ViewerFragment.isEditable(MediaView.PHOTOSPHERE));
        assertTrue(ViewerFragment.isEditable(MediaView.MOTION_PHOTO));
        assertFalse(ViewerFragment.isEditable(MediaView.UNKNOWN));
        assertFalse(ViewerFragment.isEditable(MediaView.VIDEO));
        assertFalse(ViewerFragment.isEditable(MediaView.SPHERICAL_VIDEO));
        assertFalse(ViewerFragment.isEditable(MediaView.AUDIO));
        assertFalse(ViewerFragment.isEditable(MediaView.ANIMATION));
    }
}
