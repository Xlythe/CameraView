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
import org.robolectric.util.ReflectionHelpers;

/**
 * How the count looks in the library's visual language: the number settling in from larger, with
 * nothing drawn round it and only a faint glow at its edge, the last second's tick, and the number
 * standing still with animations off.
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
    public void aNumberSettlesInFromLarger() {
        countdown.show(8);

        countdown.freezeAt(60);
        int entering = inkedWidth();
        countdown.freezeAt(450);
        int settled = inkedWidth();

        assertTrue("entering " + entering + " px, settled " + settled + " px",
                entering > settled);
    }

    @Test
    public void nothingIsDrawnRoundTheNumber() {
        countdown.show(8);
        countdown.freezeAt(300);

        assertFalse("only the number and its glow, no ring", litLeftOfTheNumber());
    }

    @Test
    public void aSecondGlowsOnlyFaintlyPastTheNumber() {
        ReflectionHelpers.setField(countdown, "mColor", Color.WHITE);
        countdown.show(8);
        // Faded in, with the second's bloom still bright: the brightest the glow gets.
        countdown.freezeAt(135);

        Bitmap drawn = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888);
        drawn.eraseColor(Color.BLACK);
        countdown.draw(new Canvas(drawn));

        // The number's left edge, across its middle.
        int edge = -1;
        for (int x = 0; x < 400 && edge < 0; x++) {
            if (brightest(drawn.getPixel(x, 200)) > 0xC0) {
                edge = x;
            }
        }
        assertTrue("the number shows", edge > 0);
        float density = countdown.getResources().getDisplayMetrics().density;
        int nearby = brightest(drawn.getPixel(edge - Math.round(3 * density), 200));
        int beyond = brightest(drawn.getPixel(edge - Math.round(7 * density), 200));
        assertTrue("3 dp out, a faint glow: " + nearby, nearby < 0x20);
        assertTrue("7 dp out, none: " + beyond, beyond < 0x08);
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
    public void withAnimationsOffANumberShowsWholeAtOnce() {
        setDurationScale(0f);
        countdown.show(8);

        assertTrue("shown in full from the start of its second", inkedInTheMiddle());
    }

    /** The brightest of a colour's channels. */
    private static int brightest(int colour) {
        return Math.max(Color.red(colour), Math.max(Color.green(colour), Color.blue(colour)));
    }

    /** How wide what is drawn is, in pixels, across the middle of the view. */
    private int inkedWidth() {
        Bitmap drawn = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888);
        countdown.draw(new Canvas(drawn));
        int left = Integer.MAX_VALUE;
        int right = -1;
        for (int y = 0; y < 400; y++) {
            for (int x = 0; x < 400; x++) {
                if (Color.alpha(drawn.getPixel(x, y)) > 0) {
                    left = Math.min(left, x);
                    right = Math.max(right, x);
                }
            }
        }
        return right < 0 ? 0 : right - left;
    }

    /** Whether the number is drawn, mostly opaque, in the middle of the view. */
    private boolean inkedInTheMiddle() {
        Bitmap drawn = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888);
        countdown.draw(new Canvas(drawn));
        for (int y = 150; y < 250; y++) {
            for (int x = 150; x < 250; x++) {
                if (Color.alpha(drawn.getPixel(x, y)) > 128) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether anything bright is drawn well left of the number, where a ring round it would be. */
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
