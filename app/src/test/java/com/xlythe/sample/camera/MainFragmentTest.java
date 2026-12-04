package com.xlythe.sample.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import android.content.Context;

import com.xlythe.view.camera.CameraView;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 33, qualifiers = "en")
public class MainFragmentTest {

    /** The exposure label is the index times the camera's step, in EV, to one decimal place. */
    @Test
    public void theExposureLabelIsInEv() {
        Context context = RuntimeEnvironment.getApplication();

        assertEquals("+0.7 EV", MainFragment.formatExposure(context, 4, 1 / 6f));
        assertEquals("+1.0 EV", MainFragment.formatExposure(context, 6, 1 / 6f));
        assertEquals("-0.7 EV", MainFragment.formatExposure(context, -2, 1 / 3f));
        assertEquals("0 EV", MainFragment.formatExposure(context, 0, 1 / 3f));
    }

    /**
     * Each photo mode in the row has an icon and a description of its own. HDR has no button: it
     * is part of the HDR switch.
     */
    @Test
    public void everyPhotoModeHasItsOwnIconAndDescription() {
        int[] modes = {
                CameraView.PhotoMode.BACKGROUND_BLUR,
                CameraView.PhotoMode.NIGHT,
                CameraView.PhotoMode.FACE_RETOUCH,
                CameraView.PhotoMode.AUTO,
        };
        Set<Integer> icons = new HashSet<>();
        Set<Integer> descriptions = new HashSet<>();
        for (int mode : modes) {
            icons.add(MainFragment.photoModeIcon(mode));
            descriptions.add(MainFragment.photoModeDescription(mode));
        }
        assertEquals(modes.length, icons.size());
        assertEquals(modes.length, descriptions.size());
        assertEquals("Night", RuntimeEnvironment.getApplication().getString(
                MainFragment.photoModeDescription(CameraView.PhotoMode.NIGHT)));
    }

    /**
     * The speed button steps up through the time-lapse speeds, down through the slow-motion rates
     * the lens has, and back to normal, never asking for both at once.
     */
    @Test
    public void theSpeedStepsThroughTimeLapseThenSlowMotion() {
        List<Integer> rates = Arrays.asList(120, 240);

        assertArrayEquals(new int[] {10, 0}, MainFragment.nextSpeed(1, 0, rates));
        assertArrayEquals(new int[] {30, 0}, MainFragment.nextSpeed(10, 0, rates));
        assertArrayEquals(new int[] {120, 0}, MainFragment.nextSpeed(30, 0, rates));
        assertArrayEquals(new int[] {1, 120}, MainFragment.nextSpeed(120, 0, rates));
        assertArrayEquals(new int[] {1, 240}, MainFragment.nextSpeed(1, 120, rates));
        assertArrayEquals(new int[] {1, 0}, MainFragment.nextSpeed(1, 240, rates));
    }

    /** A lens without slow motion goes from the fastest time-lapse back to normal. */
    @Test
    public void withoutSlowMotionTheSpeedWrapsToNormal() {
        assertArrayEquals(new int[] {1, 0},
                MainFragment.nextSpeed(120, 0, Collections.emptyList()));
        assertArrayEquals(new int[] {1, 0},
                MainFragment.nextSpeed(1, 240, Collections.emptyList()));
    }
}
