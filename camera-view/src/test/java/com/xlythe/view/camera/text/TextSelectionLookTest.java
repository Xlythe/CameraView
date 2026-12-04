package com.xlythe.view.camera.text;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Looper;
import android.view.ViewGroup;

import com.xlythe.view.camera.ui.Motion;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.time.Duration;

/**
 * How a selection looks as it comes and goes, in pixels: the highlight growing out of the finger,
 * the rest of the picture dimming, the highlight following a handle, and letting go. The text is
 * {@link TextSelectionTest#sample}, drawn over white.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TextSelectionLookTest {
    private TextSelectionView view;

    @Before
    public void setUp() {
        setDurationScale(1f);
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        view = new TextSelectionView(activity);
        activity.setContentView(view, new ViewGroup.LayoutParams(400, 400));
        view.layout(0, 0, 400, 400);
        view.setText(TextSelectionTest.sample());
    }

    @After
    public void tearDown() {
        setDurationScale(1f);
    }

    @Test
    public void aSelectionGrowsOutOfTheFingerOntoItsLine() {
        view.selectWordAt(25, 10);

        Bitmap first = draw();
        assertTrue("under the finger at once", isHighlighted(first.getPixel(25, 10)));
        assertFalse("not yet at the word's far end", isHighlighted(first.getPixel(47, 10)));

        idle(Motion.MORPH_MILLIS);
        assertTrue("then across the word", isHighlighted(draw().getPixel(47, 10)));
    }

    @Test
    public void theRestOfThePictureDimsWhileSomethingIsSelected() {
        view.selectWordAt(25, 10);
        assertFalse("not at first", isDimmed(draw().getPixel(300, 300)));

        idle(Motion.MORPH_MILLIS);
        Bitmap drawn = draw();

        assertTrue("dimmed away from it: " + hex(drawn.getPixel(300, 300)),
                isDimmed(drawn.getPixel(300, 300)));
        assertFalse("and on the next word: " + hex(drawn.getPixel(85, 10)),
                isHighlighted(drawn.getPixel(85, 10)));
        assertTrue("but not the selection", isHighlighted(drawn.getPixel(25, 10)));
    }

    @Test
    public void clearedTheHighlightLetsGoAndTheDimLifts() {
        view.selectWordAt(25, 10);
        idle(Motion.MORPH_MILLIS);
        draw();

        view.clearSelection();
        assertTrue("letting go, not gone", isHighlighted(draw().getPixel(25, 10)));

        idle(Motion.CLEAR_MILLIS + 20);
        draw();
        Bitmap drawn = draw();
        assertFalse(isHighlighted(drawn.getPixel(25, 10)));
        assertFalse(isDimmed(drawn.getPixel(300, 300)));
    }

    @Test
    public void theHighlightFollowsTheSelectionAsItGrows() {
        view.selectWordAt(25, 10);
        idle(Motion.MORPH_MILLIS);
        draw();

        view.selectAll();
        assertFalse("not there at once", isHighlighted(draw().getPixel(105, 10)));

        idle(400);
        Bitmap drawn = draw();
        assertTrue("there", isHighlighted(drawn.getPixel(105, 10)));
        assertTrue("and on the lines after", isHighlighted(drawn.getPixel(50, 110)));
    }

    @Test
    public void withAnimationsOffItIsThereAtOnceAndGoneAtOnce() {
        setDurationScale(0f);

        view.selectWordAt(25, 10);
        Bitmap shown = draw();
        assertTrue(isHighlighted(shown.getPixel(47, 10)));
        assertTrue(isDimmed(shown.getPixel(300, 300)));

        view.clearSelection();
        draw();
        Bitmap cleared = draw();
        assertFalse(isHighlighted(cleared.getPixel(47, 10)));
        assertFalse(isDimmed(cleared.getPixel(300, 300)));
    }

    private Bitmap draw() {
        Bitmap drawn = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888);
        drawn.eraseColor(Color.WHITE);
        view.draw(new Canvas(drawn));
        return drawn;
    }

    /** Tinted with the highlight: no longer the white it was drawn over, nor a grey. */
    private static boolean isHighlighted(int pixel) {
        int max = Math.max(Color.red(pixel), Math.max(Color.green(pixel), Color.blue(pixel)));
        int min = Math.min(Color.red(pixel), Math.min(Color.green(pixel), Color.blue(pixel)));
        return max - min > 16;
    }

    /** Under the scrim: a grey well below the white it was drawn over. */
    private static boolean isDimmed(int pixel) {
        return !isHighlighted(pixel) && Color.red(pixel) < 200;
    }

    private static String hex(int pixel) {
        return Integer.toHexString(pixel);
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
