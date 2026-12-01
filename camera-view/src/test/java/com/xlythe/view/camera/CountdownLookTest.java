package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;

import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.ui.Haptics;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/**
 * How the count looks in the library's visual language: its ring draining as each second runs
 * out, the last second's tick, and the count standing still with animations off.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class CountdownLookTest {
    private CountdownView countdown;

    @Before
    public void setUp() {
        setDurationScale(1f);
        countdown = new CountdownView(ApplicationProvider.getApplicationContext());
        countdown.layout(0, 0, 400, 400);
        countdown.setTextAppearance(android.R.style.TextAppearance_Large_Inverse);
    }

    @After
    public void tearDown() {
        setDurationScale(1f);
    }

    @Test
    public void theRingDrainsAsTheSecondRunsOut() {
        countdown.show(8);

        countdown.freezeAt(100);
        assertTrue("the ring round the left, early in the second", litLeftOfTheNumber());

        countdown.freezeAt(700);
        assertFalse("drained from the left, late in it", litLeftOfTheNumber());
    }

    @Test
    public void onlyTheLastSecondTicks() {
        countdown.show(3);
        countdown.show(2);
        assertNotEquals(Haptics.foundFeedback(),
                shadowOf(countdown).lastHapticFeedbackPerformed());

        countdown.show(1);

        assertEquals(Haptics.foundFeedback(), shadowOf(countdown).lastHapticFeedbackPerformed());
    }

    @Test
    public void withAnimationsOffTheRingStaysWholeForItsSecond() {
        setDurationScale(0f);
        countdown.show(8);

        assertTrue(litLeftOfTheNumber());
    }

    /** Whether anything bright is drawn well left of the number, where only the ring reaches. */
    private boolean litLeftOfTheNumber() {
        Bitmap drawn = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888);
        countdown.draw(new Canvas(drawn));
        for (int y = 120; y < 280; y++) {
            for (int x = 60; x < 140; x++) {
                if (Color.alpha(drawn.getPixel(x, y)) > 128) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Sets the animator duration scale the system's settings would, 0 turning animations off. */
    private static void setDurationScale(float scale) {
        try {
            ValueAnimator.class.getMethod("setDurationScale", float.class).invoke(null, scale);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
