package com.xlythe.sample.camera;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.xlythe.view.camera.edit.Overlay;
import com.xlythe.view.camera.edit.VideoEdits;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Collections;

@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 33)
public class VideoEditorFragmentTest {

    /** The Stabilize toggle reaches the edits the video is saved with. */
    @Test
    public void theStabilizeToggleSteadiesTheSavedVideo() {
        VideoEdits steadied = VideoEditorFragment.edits(Collections.<Overlay>emptyList(), 1280,
                720, true);
        assertTrue(steadied.isStabilized());
        VideoEdits asRecorded = VideoEditorFragment.edits(Collections.<Overlay>emptyList(), 1280,
                720, false);
        assertFalse(asRecorded.isStabilized());
    }
}
