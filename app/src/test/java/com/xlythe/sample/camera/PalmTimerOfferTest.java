package com.xlythe.sample.camera;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Where the sample offers the palm timer. Its MediaPipe needs API 28, though the sample runs from
 * 24, so below 28 the timer isn't offered even with MediaPipe in the app.
 */
@RunWith(RobolectricTestRunner.class)
public class PalmTimerOfferTest {
    @Test
    @Config(sdk = 27)
    public void belowMediaPipesFloorTheTimerIsNotOffered() {
        assertFalse(PalmTimer.isOffered());
    }

    @Test
    @Config(minSdk = 28)
    public void fromMediaPipesFloorTheTimerIsOffered() {
        assertTrue(PalmTimer.isOffered());
    }
}
