package com.xlythe.view.camera.text;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.robolectric.Shadows.shadowOf;

import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Looper;
import android.view.View;

import androidx.test.core.app.ApplicationProvider;

import com.xlythe.view.camera.ui.Motion;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.time.Duration;
import java.util.Collections;

/**
 * How translated text comes and goes over the picture, in pixels: a grey sign whose block, from
 * (40, 30) to (160, 60), is filled with the sign's grey and written over.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TranslatedTextViewTest {
    /** The sign's grey, which a block is filled with. */
    private static final int SIGN = 0xFF808080;
    /** What the view is drawn over: anything but the sign's grey. */
    private static final int UNDER = Color.RED;

    private TranslatedTextView view;
    private TranslatedText translated;

    @Before
    public void setUp() {
        setDurationScale(1f);
        view = new TranslatedTextView(ApplicationProvider.getApplicationContext());
        view.measure(View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, 200, 100);
        float[] corners = {40, 30, 160, 30, 160, 60, 40, 60};
        RecognizedText.Block block = new RecognizedText.Block("Ausgang", corners, 0.9f, "de",
                Collections.singletonList(new RecognizedText.Line("Ausgang", corners, 0.9f,
                        "de", Collections.<RecognizedText.Word>emptyList())));
        Bitmap sign = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888);
        sign.eraseColor(SIGN);
        translated = new TranslatedText.Builder(
                new RecognizedText(Collections.singletonList(block)), sign)
                .setText(block, "Exit").build();
    }

    @After
    public void tearDown() {
        setDurationScale(1f);
    }

    @Test
    public void newTextResolvesInOverThePicture() {
        view.setText(translated);
        assertEquals("not at first", UNDER, corner(draw()));

        idle(Motion.SCRIM_MILLIS / 3);
        int partWay = corner(draw());
        assertNotEquals("part way", UNDER, partWay);
        assertNotEquals(SIGN, partWay);

        idle(Motion.REVEAL_MILLIS);
        assertEquals("then filled", SIGN, corner(draw()));
    }

    @Test
    public void textSwappedForOtherTextChangesAtOnce() {
        view.setText(translated);
        idle(Motion.REVEAL_MILLIS);
        draw();

        view.setText(translated.transform(new android.graphics.Matrix()));

        assertEquals(SIGN, corner(draw()));
    }

    @Test
    public void textTakenAwayFadesBackToThePicture() {
        view.setText(translated);
        idle(Motion.REVEAL_MILLIS);
        draw();

        view.setText(null);
        assertEquals("still there as it goes", SIGN, corner(draw()));

        idle(Motion.CLEAR_MILLIS / 2);
        int partWay = corner(draw());
        assertNotEquals(SIGN, partWay);
        assertNotEquals(UNDER, partWay);

        idle(Motion.CLEAR_MILLIS);
        draw();
        assertEquals("gone", UNDER, corner(draw()));
    }

    @Test
    public void withAnimationsOffTextIsThereAndGoneAtOnce() {
        setDurationScale(0f);

        view.setText(translated);
        assertEquals(SIGN, corner(draw()));

        view.setText(null);
        draw();
        assertEquals(UNDER, corner(draw()));
    }

    private Bitmap draw() {
        Bitmap drawn = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888);
        drawn.eraseColor(UNDER);
        view.draw(new Canvas(drawn));
        return drawn;
    }

    /** A point in the fill's padding round the block, clear of its text. */
    private static int corner(Bitmap drawn) {
        return drawn.getPixel(37, 27);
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
