package com.xlythe.sample.camera;

import static org.junit.Assert.assertEquals;

import com.xlythe.view.camera.CameraView;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/** The camera's modes and its self-timer. */
public class MainFragmentTest {
    /** Photo, Video and Panorama are on every lens; Night and Portrait where it has them. */
    @Test
    public void eachLensOffersTheModesItHas() {
        assertEquals(Arrays.asList(MainFragment.Mode.PHOTO, MainFragment.Mode.VIDEO,
                        MainFragment.Mode.PANORAMA),
                MainFragment.offeredModes(Collections.singletonList(CameraView.PhotoMode.NONE)));
        assertEquals(Arrays.asList(MainFragment.Mode.NIGHT, MainFragment.Mode.PORTRAIT,
                        MainFragment.Mode.PHOTO, MainFragment.Mode.VIDEO,
                        MainFragment.Mode.PANORAMA),
                MainFragment.offeredModes(Arrays.asList(CameraView.PhotoMode.NONE,
                        CameraView.PhotoMode.BACKGROUND_BLUR, CameraView.PhotoMode.NIGHT,
                        CameraView.PhotoMode.HDR)));
    }

    /** Only the shutter's modes take pictures; Video records and Panorama sweeps. */
    @Test
    public void videoAndPanoramaDoNotTakePictures() {
        assertEquals(Arrays.asList(true, true, true, false, false), Arrays.asList(
                MainFragment.Mode.NIGHT.takesPictures(), MainFragment.Mode.PORTRAIT.takesPictures(),
                MainFragment.Mode.PHOTO.takesPictures(), MainFragment.Mode.VIDEO.takesPictures(),
                MainFragment.Mode.PANORAMA.takesPictures()));
    }

    /** The timer steps off, 3 seconds, 10 seconds and round to off, and anything else to off. */
    @Test
    public void theTimerStepsThroughItsDelays() {
        assertEquals(3000, MainFragment.nextTimerDelay(0));
        assertEquals(10000, MainFragment.nextTimerDelay(3000));
        assertEquals(0, MainFragment.nextTimerDelay(10000));
        assertEquals(0, MainFragment.nextTimerDelay(5000));
    }
}
