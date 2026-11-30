package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

import com.xlythe.view.camera.gl.ColorMatrix;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The filter strip: thumbnails drawn with each filter, tapped and dragged. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 37)
public class FilterStripViewTest {
    private FilterStripView strip;
    private final List<float[]> chosen = new ArrayList<>();

    @Before
    public void setUp() {
        strip = new FilterStripView(RuntimeEnvironment.getApplication());
        strip.setFilters(Arrays.asList(ColorMatrix.identity(), ColorMatrix.grayscale(),
                ColorMatrix.invert()));
        Bitmap red = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
        red.eraseColor(Color.RED);
        strip.setPicture(red);
        strip.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.AT_MOST));
        strip.layout(0, 0, 600, strip.getMeasuredHeight());
        strip.setOnFilterSelectedListener((index, intensity, matrix) -> chosen.add(matrix));
    }

    @Test
    public void eachThumbnailShowsThePictureThroughItsFilter() {
        assertEquals(Color.RED, center(thumb(0)));
        int grey = center(thumb(1));
        assertEquals(Color.red(grey), Color.green(grey), 2);
        assertEquals(Color.CYAN, center(thumb(2)) | 0xFF000000, 2);
    }

    @Test
    public void tappingAThumbnailChoosesIt() {
        tap(thumb(2), 10, 10);
        assertEquals(2, strip.getSelectedIndex());
        assertEquals(1f, strip.getIntensity(), 0f);
        assertArrayEquals(ColorMatrix.invert(), strip.getColorMatrix(), 1e-6f);
        assertEquals(1, chosen.size());
    }

    @Test
    public void draggingTheChosenThumbnailSetsHowStronglyItApplies() {
        tap(thumb(1), 10, 10);
        View thumb = thumb(1);
        float height = thumb.getHeight();
        thumb.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 10, height, 0));
        thumb.dispatchTouchEvent(MotionEvent.obtain(0, 10, MotionEvent.ACTION_MOVE, 10,
                height - height * 1.5f * 0.5f, 0));
        thumb.dispatchTouchEvent(MotionEvent.obtain(0, 20, MotionEvent.ACTION_UP, 10,
                height - height * 1.5f * 0.5f, 0));
        // Starting from full, half of the drag's reach up stays at full; down lowers it.
        assertEquals(1f, strip.getIntensity(), 0.01f);
        strip.setIntensity(0.5f);
        float[] half = strip.getColorMatrix();
        assertArrayEquals(FilterStripView.blend(ColorMatrix.grayscale(), 0.5f), half, 1e-6f);
        assertEquals(0.5f * (ColorMatrix.grayscale()[0] - 1) + 1, half[0], 1e-6f);
    }

    @Test
    public void intensityRunsFromNothingToTheFilter() {
        assertArrayEquals(ColorMatrix.identity(),
                FilterStripView.blend(ColorMatrix.sepia(), 0f), 0f);
        assertArrayEquals(ColorMatrix.sepia(), FilterStripView.blend(ColorMatrix.sepia(), 1f),
                1e-6f);
        strip.setSelectedIndex(9);
        assertEquals(2, strip.getSelectedIndex());
        assertEquals(3, strip.getFilters().size());
        assertThrows(IllegalArgumentException.class, () -> strip.setFilters(new ArrayList<>()));
        assertThrows(IllegalArgumentException.class,
                () -> strip.setFilters(Arrays.asList(new float[3])));
        assertTrue(FilterStripView.defaultFilters().size() > 4);
    }

    @Test
    public void eachChoiceAndEachDragIsAStepToUndo() {
        tap(thumb(1), 10, 10);
        View grey = thumb(1);
        float height = grey.getHeight();
        grey.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 10, height,
                0));
        for (int i = 1; i <= 5; i++) {
            grey.dispatchTouchEvent(MotionEvent.obtain(0, i * 10, MotionEvent.ACTION_MOVE, 10,
                    height + i * height * 0.15f, 0));
        }
        grey.dispatchTouchEvent(MotionEvent.obtain(0, 60, MotionEvent.ACTION_UP, 10,
                height + 5 * height * 0.15f, 0));
        assertTrue("dragged down, weaker", strip.getIntensity() < 0.6f);
        strip.undo();
        assertEquals("the whole drag is one step", 1f, strip.getIntensity(), 0f);
        assertEquals(1, strip.getSelectedIndex());
        strip.undo();
        assertEquals(0, strip.getSelectedIndex());
        assertFalse(strip.canUndo());
        strip.redo();
        assertEquals(1, strip.getSelectedIndex());
        assertArrayEquals("undo is heard", ColorMatrix.grayscale(),
                chosen.get(chosen.size() - 1), 1e-6f);
        strip.setSelectedIndex(2);
        assertFalse("a choice the app makes has nothing to undo", strip.canUndo());
    }

    private View thumb(int index) {
        return ((ViewGroup) strip.getChildAt(0)).getChildAt(index);
    }

    private static int center(View view) {
        Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(),
                Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(bitmap));
        return bitmap.getPixel(view.getWidth() / 2, view.getHeight() / 2);
    }

    private static void tap(View view, float x, float y) {
        view.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, x, y, 0));
        view.dispatchTouchEvent(MotionEvent.obtain(0, 10, MotionEvent.ACTION_UP, x, y, 0));
    }
}
