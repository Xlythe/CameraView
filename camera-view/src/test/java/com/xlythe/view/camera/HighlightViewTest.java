package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.RectF;
import android.os.Looper;
import android.view.View;

import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.ui.Haptics;
import com.xlythe.view.camera.ui.Motion;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.time.Duration;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class HighlightViewTest {
    /** The view's size: a phone held upright. */
    private static final int WIDTH = 1080;
    private static final int HEIGHT = 1920;
    /** When a new highlight's brackets land. */
    private static final long LANDING = Math.round(Motion.ARRIVAL * Motion.MORPH_MILLIS);
    /** A car's box, in the middle of the view. */
    private static final RectF CAR = new RectF(240, 760, 840, 1160);

    /** How many times the view has ticked. */
    private int ticks;
    private HighlightView view;

    @Before
    public void setUp() {
        setDurationScale(1f);
        ticks = 0;
        view = new HighlightView(ApplicationProvider.getApplicationContext()) {
            @Override
            public boolean performHapticFeedback(int feedbackConstant) {
                if (feedbackConstant == Haptics.foundFeedback()) {
                    ticks++;
                }
                return super.performHapticFeedback(feedbackConstant);
            }
        };
        view.measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, WIDTH, HEIGHT);
    }

    @Test
    public void theHighlightIsTheAreaGiven() {
        assertNull(view.getHighlight());

        view.setHighlight(CAR);

        assertEquals(CAR, view.getHighlight());
        assertTrue(view.isShowing());
    }

    @Test
    public void letGoItFadesAndIsGone() {
        view.setHighlight(CAR);
        idle(Motion.MORPH_MILLIS);
        draw();

        view.setHighlight(null);

        assertNull(view.getHighlight());
        assertTrue("still letting go", view.isShowing());
        idle(Motion.CLEAR_MILLIS + 50);
        draw();
        assertFalse(view.isShowing());
    }

    @Test
    public void oneTickAsItLands() {
        view.setHighlight(CAR);
        idle(LANDING - 50);
        assertEquals(0, ticks);

        idle(100);

        assertEquals(1, ticks);
        idle(Motion.MORPH_MILLIS);
        assertEquals(1, ticks);
    }

    @Test
    public void followingTheAreaDoesntGrowOrTickAgain() {
        view.setHighlight(CAR);
        idle(Motion.MORPH_MILLIS);

        RectF moved = new RectF(CAR);
        moved.offset(200, 50);
        view.setHighlight(moved);
        idle(Motion.MORPH_MILLIS);

        assertEquals(moved, view.getHighlight());
        assertEquals(1, ticks);
    }

    @Test
    public void letGoBeforeItLandsItNeverTicks() {
        view.setHighlight(CAR);
        idle(100);

        view.setHighlight(null);
        idle(Motion.MORPH_MILLIS);

        assertEquals(0, ticks);
    }

    @Test
    public void aHighlightAfterOneLetGoGrowsAndTicksAfresh() {
        view.setHighlight(CAR);
        idle(Motion.MORPH_MILLIS);
        view.setHighlight(null);
        idle(Motion.CLEAR_MILLIS + 50);
        draw();

        view.setHighlight(CAR);
        idle(LANDING + 50);

        assertEquals(2, ticks);
    }

    @Test
    public void theRestOfThePreviewDimsAndTheAreaDoesnt() {
        view.setHighlight(CAR);
        idle(Motion.MORPH_MILLIS + 600);
        Bitmap drawn = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        drawn.eraseColor(Color.WHITE);

        view.draw(new Canvas(drawn));

        int inside = drawn.getPixel(540, 960);
        int outside = drawn.getPixel(540, 300);
        assertEquals("the area itself: " + Integer.toHexString(inside), Color.WHITE, inside);
        assertTrue("dimmed round it: " + Integer.toHexString(outside),
                Color.red(outside) < 230 && Color.red(outside) > 60);
    }

    @Test
    public void bracketsOfLightLandOnTheCorners() {
        view.setHighlight(CAR);
        idle(Motion.MORPH_MILLIS + 600);
        Bitmap drawn = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        drawn.eraseColor(Color.BLACK);

        view.draw(new Canvas(drawn));

        // Just outside the top left corner, where the bracket bends, and nothing midway along
        // the top, between the brackets.
        assertTrue("lit at the corner", brightest(drawn, 210, 730, 260, 780) > 120);
        assertTrue("dark between the brackets", brightest(drawn, 520, 735, 560, 760) < 60);
    }

    @Test
    public void withAnimationsOffItLandsAndTicksAtOnce() {
        setDurationScale(0f);

        view.setHighlight(CAR);

        assertEquals(1, ticks);
        Bitmap drawn = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        drawn.eraseColor(Color.BLACK);
        view.draw(new Canvas(drawn));
        assertTrue(brightest(drawn, 210, 730, 260, 780) > 120);

        view.setHighlight(null);
        draw();
        assertFalse(view.isShowing());
    }

    private void draw() {
        view.draw(new Canvas(Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)));
    }

    /** The brightest channel of any pixel in a rectangle. */
    private static int brightest(Bitmap bitmap, int left, int top, int right, int bottom) {
        int most = 0;
        for (int y = top; y < bottom; y++) {
            for (int x = left; x < right; x++) {
                int pixel = bitmap.getPixel(x, y);
                most = Math.max(most, Math.max(Color.red(pixel),
                        Math.max(Color.green(pixel), Color.blue(pixel))));
            }
        }
        return most;
    }

    /** Moves the clock on, running what falls due. */
    private static void idle(long millis) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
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
