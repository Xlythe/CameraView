package com.xlythe.view.camera.ui;

import static org.junit.Assert.assertEquals;
import static org.robolectric.Shadows.shadowOf;

import android.os.Build;
import android.view.HapticFeedbackConstants;
import android.view.View;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * The library's haptics, each through the view's own feedback: a confirmation where the system has
 * one for something found, a light tick for a detent, and a long press for a hold.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class HapticsTest {
    @Test
    public void somethingFoundTicksOnce() {
        View view = new View(ApplicationProvider.getApplicationContext());

        Haptics.found(view);

        int expected = Build.VERSION.SDK_INT >= 30 ? HapticFeedbackConstants.CONFIRM
                : Build.VERSION.SDK_INT >= 23 ? HapticFeedbackConstants.CONTEXT_CLICK
                : HapticFeedbackConstants.VIRTUAL_KEY;
        assertEquals(expected, Haptics.foundFeedback());
        assertEquals(expected, shadowOf(view).lastHapticFeedbackPerformed());
    }

    @Test
    public void aDetentTicksLightly() {
        View view = new View(ApplicationProvider.getApplicationContext());

        Haptics.detent(view);

        assertEquals(HapticFeedbackConstants.CLOCK_TICK, Haptics.detentFeedback());
        assertEquals(HapticFeedbackConstants.CLOCK_TICK,
                shadowOf(view).lastHapticFeedbackPerformed());
    }

    @Test
    public void aHoldFeelsLikeALongPress() {
        View view = new View(ApplicationProvider.getApplicationContext());

        Haptics.held(view);

        assertEquals(HapticFeedbackConstants.LONG_PRESS,
                shadowOf(view).lastHapticFeedbackPerformed());
    }
}
