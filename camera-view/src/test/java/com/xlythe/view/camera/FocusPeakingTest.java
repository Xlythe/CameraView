package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Color;
import android.view.View;
import android.view.ViewGroup;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * Focus peaking's marks: a sharp edge is marked along its length, a soft one and a flat field are
 * not, and the view shows only while peaking is on.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class FocusPeakingTest {
    private static final int WIDTH = 40;
    private static final int HEIGHT = 20;
    private static final int COLOR = 0xFF00FF00;

    /** A step from dark to light between two columns is marked down both, and nowhere else. */
    @Test
    public void aSharpEdgeIsMarked() {
        int[] pixels = picture(x -> x < WIDTH / 2 ? 40 : 200);
        FocusPeaking.mark(pixels, WIDTH, HEIGHT, COLOR);
        for (int y = 1; y < HEIGHT - 1; y++) {
            assertEquals(COLOR, pixels[y * WIDTH + WIDTH / 2 - 1]);
            assertEquals(COLOR, pixels[y * WIDTH + WIDTH / 2]);
            assertEquals(Color.TRANSPARENT, pixels[y * WIDTH + 5]);
            assertEquals(Color.TRANSPARENT, pixels[y * WIDTH + WIDTH - 5]);
        }
    }

    /** The same change spread over the whole width, as out of focus, is not marked. */
    @Test
    public void aSoftEdgeIsNotMarked() {
        int[] pixels = picture(x -> 40 + 160 * x / WIDTH);
        FocusPeaking.mark(pixels, WIDTH, HEIGHT, COLOR);
        for (int pixel : pixels) {
            assertEquals(Color.TRANSPARENT, pixel);
        }
    }

    /** The outermost pixels, which have no neighbours on one side, are never marked. */
    @Test
    public void theBorderIsNeverMarked() {
        int[] pixels = picture(x -> x % 2 == 0 ? 0 : 255);
        FocusPeaking.mark(pixels, WIDTH, HEIGHT, COLOR);
        for (int x = 0; x < WIDTH; x++) {
            assertEquals(Color.TRANSPARENT, pixels[x]);
            assertEquals(Color.TRANSPARENT, pixels[(HEIGHT - 1) * WIDTH + x]);
        }
        for (int y = 0; y < HEIGHT; y++) {
            assertEquals(Color.TRANSPARENT, pixels[y * WIDTH]);
            assertEquals(Color.TRANSPARENT, pixels[y * WIDTH + WIDTH - 1]);
        }
    }

    /** The view over the preview shows only while peaking is on, and keeps the setting. */
    @Test
    public void theViewShowsOnlyWhilePeakingIsOn() {
        Context context = RuntimeEnvironment.getApplication();
        CameraView cameraView = new CameraView(context);
        FocusPeaking peaking = find(cameraView);
        assertEquals(View.GONE, peaking.getVisibility());
        assertFalse(cameraView.isFocusPeakingEnabled());

        cameraView.setFocusPeakingEnabled(true);
        assertEquals(View.VISIBLE, peaking.getVisibility());
        assertTrue(peaking.isPeakingEnabled());
        assertTrue(cameraView.isFocusPeakingEnabled());

        cameraView.setFocusPeakingEnabled(false);
        assertEquals(View.GONE, peaking.getVisibility());
        assertFalse(peaking.isPeakingEnabled());
    }

    /** The layout's colour is the one edges are marked in, and the theme's accent otherwise. */
    @Test
    public void theLayoutChoosesTheColour() {
        Context context = RuntimeEnvironment.getApplication();
        CameraView themed = new CameraView(context);
        assertEquals(PreviewGrid.themeColor(context, android.R.attr.colorAccent,
                FocusPeaking.FALLBACK_COLOR), find(themed).getColor());

        CameraView chosen = new CameraView(context, Robolectric.buildAttributeSet()
                .addAttribute(R.attr.focusPeakingColor, "#FF112233").build());
        assertEquals(0xFF112233, find(chosen).getColor());
    }

    /** Gray pictures, one brightness per column. */
    private static int[] picture(java.util.function.IntUnaryOperator brightness) {
        int[] pixels = new int[WIDTH * HEIGHT];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                int value = brightness.applyAsInt(x);
                pixels[y * WIDTH + x] = Color.rgb(value, value, value);
            }
        }
        return pixels;
    }

    private static FocusPeaking find(ViewGroup parent) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            if (parent.getChildAt(i) instanceof FocusPeaking) {
                return (FocusPeaking) parent.getChildAt(i);
            }
        }
        throw new AssertionError("no focus peaking over the preview");
    }
}
