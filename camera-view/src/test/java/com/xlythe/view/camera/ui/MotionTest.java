package com.xlythe.view.camera.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.animation.ValueAnimator;
import android.provider.Settings;

import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** The shared timings and easing: the spring's shape, letting go, and animations turned off. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class MotionTest {
    @After
    public void tearDown() {
        setDurationScale(1f);
    }

    @Test
    public void theSpringGoesALittlePastAndSettles() {
        assertEquals(0f, Motion.spring(0f), 0f);
        assertEquals(1f, Motion.spring(1f), 0f);
        float peak = 0f;
        for (float t = 0f; t < 1f; t += 0.01f) {
            peak = Math.max(peak, Motion.spring(t));
        }
        assertTrue("past and back: " + peak, peak > 1.01f && peak < 1.06f);
        assertEquals("at rest by the end, with no snap", 1f, Motion.spring(0.99f), 0.002f);
    }

    @Test
    public void aHighlightLandsAtTheArrival() {
        float landing = Motion.pull(Motion.ARRIVAL * Motion.MORPH_MILLIS, 0f);
        assertEquals("on its subject as the tick comes", 1f, landing, 0.04f);
        assertEquals("the bloom peaks then", 1f,
                Motion.bloom(Motion.ARRIVAL * Motion.MORPH_MILLIS), 1e-4f);
    }

    @Test
    public void lettingGoRunsThePullPartlyBackwards() {
        assertEquals(1f, Motion.pull(Motion.ENDED, 0f), 0f);
        assertEquals(1f - Motion.CLEAR_REVERSE, Motion.pull(Motion.ENDED, 1f), 1e-5f);
        assertTrue("easing out of the hold", Motion.pull(Motion.ENDED, 0.1f) > 0.97f);
    }

    @Test
    public void colourFlowEasesToAStop() {
        float settled = Motion.settlingFlow(2f, Motion.ENDED);
        assertEquals(2f + Motion.FLOW_PER_SECOND * Motion.SETTLE_MILLIS / 1000f, settled, 1e-4f);
        assertEquals(2f, Motion.settlingFlow(2f, 0f), 1e-6f);
    }

    @Test
    public void withAnimationsOffEveryTransitionHasEnded() {
        setDurationScale(0f);

        float scale = Motion.durationScale(ApplicationProvider.getApplicationContext());

        assertEquals(0f, scale, 0f);
        assertEquals(Motion.ENDED, Motion.elapsed(1000, 0, scale), 0f);
    }

    @Test
    public void aSlowerScaleStretchesTime() {
        setDurationScale(2f);

        float scale = Motion.durationScale(ApplicationProvider.getApplicationContext());

        assertEquals(500f, Motion.elapsed(1000, 0, scale), 1e-3f);
    }

    /** Sets the animator duration scale as the system's setting does, in both its places. */
    private static void setDurationScale(float scale) {
        Settings.Global.putFloat(ApplicationProvider.getApplicationContext().getContentResolver(),
                Settings.Global.ANIMATOR_DURATION_SCALE, scale);
        try {
            ValueAnimator.class.getMethod("setDurationScale", float.class).invoke(null, scale);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
