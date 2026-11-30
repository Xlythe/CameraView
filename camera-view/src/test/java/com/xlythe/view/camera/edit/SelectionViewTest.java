package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.SystemClock;
import android.view.MotionEvent;

import androidx.annotation.NonNull;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.util.ArrayList;
import java.util.List;

/**
 * The overlay a user picks an object with: a tap or a loop, reported in the picture's pixels, and
 * a selection shown as a tint.
 *
 * <p>The view is 200 by 200 over a 100 by 50 picture, which fits it at twice the size, 50 pixels
 * down from the top.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class SelectionViewTest {
    private SelectionView view;
    /** The taps heard, x then y, in the picture's pixels. */
    private final List<float[]> taps = new ArrayList<>();
    /** The loops heard. */
    private final List<float[]> loops = new ArrayList<>();
    /** The event clock. */
    private long now;

    @Before
    public void setUp() {
        Context context = RuntimeEnvironment.getApplication();
        view = new SelectionView(context);
        view.measure(200, 200);
        view.layout(0, 0, 200, 200);
        view.setCanvasSize(100, 50);
        view.setOnSelectListener(new SelectionView.OnSelectListener() {
            @Override
            public void onTap(float x, float y) {
                taps.add(new float[] {x, y});
            }

            @Override
            public void onLoop(@NonNull float[] loop) {
                loops.add(loop);
            }
        });
        now = SystemClock.uptimeMillis();
    }

    @Test
    public void aTapIsReportedInThePicturesPixels() {
        touch(MotionEvent.ACTION_DOWN, 30, 100);
        touch(MotionEvent.ACTION_UP, 31, 101);

        assertEquals(1, taps.size());
        assertArrayEquals(new float[] {15.5f, 25.5f}, taps.get(0), 0.01f);
        assertTrue("a tap is not a loop", loops.isEmpty());
    }

    @Test
    public void aLoopIsReportedInThePicturesPixels() {
        touch(MotionEvent.ACTION_DOWN, 20, 60);
        touch(MotionEvent.ACTION_MOVE, 120, 60);
        assertTrue("the loop is drawn as the finger goes", view.isDrawingLoop());
        touch(MotionEvent.ACTION_MOVE, 120, 140);
        touch(MotionEvent.ACTION_UP, 20, 140);

        assertTrue(taps.isEmpty());
        assertEquals(1, loops.size());
        assertArrayEquals(new float[] {10, 5, 60, 5, 60, 45, 10, 45}, loops.get(0), 0.01f);
        assertFalse("and is gone once reported", view.isDrawingLoop());
    }

    @Test
    public void aSlowFingerDoesNotFillTheLoopWithPoints() {
        touch(MotionEvent.ACTION_DOWN, 20, 60);
        for (int i = 1; i <= 100; i++) {
            touch(MotionEvent.ACTION_MOVE, 20 + i, 60);
        }
        touch(MotionEvent.ACTION_UP, 120, 60);

        assertTrue("a point every few pixels: " + view.getLoopPointCount(),
                view.getLoopPointCount() <= 30);
    }

    @Test
    public void aCancelledTouchReportsNothing() {
        touch(MotionEvent.ACTION_DOWN, 20, 60);
        touch(MotionEvent.ACTION_MOVE, 120, 60);
        touch(MotionEvent.ACTION_CANCEL, 120, 60);

        assertTrue(taps.isEmpty());
        assertTrue(loops.isEmpty());
        assertFalse(view.isDrawingLoop());
    }

    @Test
    public void withoutAPictureTouchesPassThrough() {
        SelectionView empty = new SelectionView(RuntimeEnvironment.getApplication());
        empty.layout(0, 0, 200, 200);

        assertFalse(empty.onTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN,
                10, 10, 0)));
    }

    @Test
    public void theHighlightIsTheThemesAccentUntilToldOtherwise() {
        int accent = DrawingView.themeColor(RuntimeEnvironment.getApplication(),
                android.R.attr.colorControlActivated, Color.WHITE);
        assertEquals(accent, view.getHighlightColor());

        view.setHighlightColor(Color.MAGENTA);
        assertEquals(Color.MAGENTA, view.getHighlightColor());
    }

    @Test
    public void aSelectionIsShownAsATintOverItsObject() {
        view.setHighlightColor(Color.BLUE);
        Selection selection = leftHalfSelected();
        view.setSelection(selection);
        assertSame(selection, view.getSelection());

        Bitmap drawn = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(drawn));

        int over = drawn.getPixel(40, 100);
        assertEquals("tinted over the object", Color.BLUE & 0xFFFFFF, over & 0xFFFFFF);
        assertTrue("and see-through: " + Integer.toHexString(over),
                Color.alpha(over) > 0x40 && Color.alpha(over) < 0x90);
        assertEquals("clear elsewhere", 0, Color.alpha(drawn.getPixel(160, 100)));

        view.setSelection(null);
        assertNull(view.getSelection());
    }

    /** A selection of the left half of the 100 by 50 picture. */
    private static Selection leftHalfSelected() {
        Bitmap picture = Bitmap.createBitmap(100, 50, Bitmap.Config.ARGB_8888);
        ObjectSelector selector = new ObjectSelector(picture, new ObjectSelector.MaskSource() {
            @NonNull
            @Override
            public ObjectSelector.Grid segment(@NonNull Bitmap picture) {
                return new ObjectSelector.Grid(new float[] {0f, 0f}, 2, 1);
            }

            @Override
            public void close() {}
        });
        Selection selection = selector.selectWithin(new float[] {0, 0, 50, 0, 50, 50, 0, 50});
        assertNotNull(selection);
        return selection;
    }

    private void touch(int action, float x, float y) {
        now += 16;
        MotionEvent event = MotionEvent.obtain(now, now, action, x, y, 0);
        view.onTouchEvent(event);
        event.recycle();
    }
}
