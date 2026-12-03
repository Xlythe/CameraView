package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;

import androidx.annotation.NonNull;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * The overlay a user picks an object with: a tap or a loop, reported in the picture's pixels; the
 * wait while the app works out what was picked; and the selection revealed, shown, and cleared.
 *
 * <p>The view is 200 by 200 over a 100 by 50 picture, which fits it at twice the size, 50 pixels
 * down from the top. Outlines are traced on the calling thread unless a test says otherwise.</p>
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
        SelectionView.setWorker(Runnable::run);
        setDurationScale(1f);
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

    @After
    public void tearDown() {
        SelectionView.setWorker(null);
        setDurationScale(1f);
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
        assertFalse("the finger is no longer drawing", view.isDrawingLoop());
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
    public void aCancelledTouchReportsNothingAndFades() {
        touch(MotionEvent.ACTION_DOWN, 20, 60);
        touch(MotionEvent.ACTION_MOVE, 120, 60);
        touch(MotionEvent.ACTION_CANCEL, 120, 60);

        assertTrue(taps.isEmpty());
        assertTrue(loops.isEmpty());
        assertFalse(view.isDrawingLoop());
        assertEquals(SelectionView.GESTURE_FADING, view.getGestureState());
        idle(300);
        assertEquals(SelectionView.GESTURE_NONE, view.getGestureState());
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
        assertEquals(accent | 0xFF000000, view.getHighlightColor());

        view.setHighlightColor(Color.MAGENTA);
        assertEquals(Color.MAGENTA, view.getHighlightColor());
    }

    @Test
    public void aLoopWaitsThenPullsTightOntoItsObject() {
        drawSquare();
        assertEquals("waiting for the app", SelectionView.GESTURE_WAITING,
                view.getGestureState());
        assertEquals(SelectionView.SHOWING_NOTHING, view.getShowingState());

        Selection selection = leftHalfSelected();
        view.setSelection(selection);
        assertSame(selection, view.getSelection());
        assertEquals(SelectionView.GESTURE_NONE, view.getGestureState());
        assertEquals("pulling tight", SelectionView.SHOWING_REVEAL, view.getShowingState());
        float[][] outlines = view.getOutlines();
        assertEquals(1, outlines.length);
        boolean reachesItsEdge = false;
        for (int i = 0; i < outlines[0].length; i += 2) {
            float x = outlines[0][i];
            float y = outlines[0][i + 1];
            assertTrue("on the object: " + x + ", " + y,
                    x >= -0.5f && x <= 50.5f && y >= -0.5f && y <= 50.5f);
            reachesItsEdge |= Math.abs(x - 50) < 1f;
        }
        assertTrue("along the object's own edge", reachesItsEdge);

        idle(600);
        assertEquals(SelectionView.SHOWING_REVEAL, view.getShowingState());
        idle(800);
        assertEquals("settled", SelectionView.SHOWING_STILL, view.getShowingState());
    }

    @Test
    public void aLiftedLoopClosesWithoutItsOvershoot() {
        // Round a box from its top left, and on past the start along the top.
        touch(MotionEvent.ACTION_DOWN, 40, 60);
        touch(MotionEvent.ACTION_MOVE, 160, 60);
        touch(MotionEvent.ACTION_MOVE, 160, 140);
        touch(MotionEvent.ACTION_MOVE, 40, 140);
        touch(MotionEvent.ACTION_MOVE, 40, 60);
        touch(MotionEvent.ACTION_UP, 90, 60);

        float[] closed = view.getClosedLoop();
        float perimeter = 0;
        int count = closed.length / 2;
        for (int i = 0; i < count; i++) {
            int j = (i + 1) % count;
            perimeter += (float) Math.hypot(closed[j * 2] - closed[i * 2],
                    closed[j * 2 + 1] - closed[i * 2 + 1]);
            assertTrue("inside the box", closed[i * 2] >= 19.5f && closed[i * 2] <= 80.5f
                    && closed[i * 2 + 1] >= 4.5f && closed[i * 2 + 1] <= 45.5f);
        }
        // The box is 60 by 40 in the picture; the overshoot would add 25 more along the top.
        assertEquals("once round, smoothed at the corners", 200, perimeter, 8);
    }

    @Test
    public void aTapShowsARingThenLightSpreadsThroughItsObject() {
        touch(MotionEvent.ACTION_DOWN, 40, 100);
        touch(MotionEvent.ACTION_UP, 40, 100);
        assertEquals(SelectionView.GESTURE_WAITING, view.getGestureState());

        view.setSelection(leftHalfSelected());
        assertEquals(SelectionView.GESTURE_NONE, view.getGestureState());
        assertEquals(SelectionView.SHOWING_REVEAL, view.getShowingState());
        drawn();

        idle(1400);
        assertEquals(SelectionView.SHOWING_STILL, view.getShowingState());
    }

    @Test
    public void nothingFoundEndsTheWait() {
        drawSquare();

        view.setSelection(null);

        assertEquals(SelectionView.GESTURE_FADING, view.getGestureState());
        idle(300);
        assertEquals(SelectionView.GESTURE_NONE, view.getGestureState());
        assertEquals(SelectionView.SHOWING_NOTHING, view.getShowingState());
    }

    @Test
    public void withNoAnswerTheWaitEndsByItself() {
        touch(MotionEvent.ACTION_DOWN, 40, 100);
        touch(MotionEvent.ACTION_UP, 40, 100);

        idle(11900);
        assertEquals(SelectionView.GESTURE_WAITING, view.getGestureState());
        idle(200);
        assertEquals(SelectionView.GESTURE_FADING, view.getGestureState());
        idle(300);
        assertEquals(SelectionView.GESTURE_NONE, view.getGestureState());
    }

    @Test
    public void clearingFadesBackToThePicture() {
        drawSquare();
        view.setSelection(leftHalfSelected());
        idle(1400);

        view.setSelection(null);

        assertNull(view.getSelection());
        assertEquals(SelectionView.SHOWING_CLEARING, view.getShowingState());
        idle(400);
        assertEquals(SelectionView.SHOWING_NOTHING, view.getShowingState());
        assertEquals(0, view.getOutlines().length);
        assertEquals("nothing left on the picture", 0, Color.alpha(drawn().getPixel(160, 100)));
    }

    @Test
    public void clearingLetsTheOutlineGoBackTowardsItsLoop() {
        drawSquare();
        view.setSelection(leftHalfSelected());
        idle(1400);
        assertEquals("settled on the object", 1f, view.getMorph(), 1e-3f);

        view.setSelection(null);
        idle(200);

        float morph = view.getMorph();
        assertEquals(SelectionView.SHOWING_CLEARING, view.getShowingState());
        assertTrue("part way back: " + morph, morph < 0.9f && morph > 0.4f);
        idle(200);
        assertEquals(SelectionView.SHOWING_NOTHING, view.getShowingState());
    }

    @Test
    public void aTapsRingGrowsOutOntoTheObject() {
        touch(MotionEvent.ACTION_DOWN, 40, 100);
        touch(MotionEvent.ACTION_UP, 40, 100);

        view.setSelection(leftHalfSelected());

        assertEquals("starting from the ring", 0f, view.getMorph(), 0.05f);
        idle(400);
        float growing = view.getMorph();
        assertTrue("on its way: " + growing, growing > 0.3f && growing < 1.1f);
        idle(500);
        assertEquals("landed", 1f, view.getMorph(), 0.05f);
    }

    @Test
    public void aSelectionLandingGivesOneTick() {
        drawSquare();
        view.setSelection(leftHalfSelected());
        assertTrue("not before it lands",
                shadowOf(view).lastHapticFeedbackPerformed() != landing());

        idle(600);

        assertEquals(landing(), shadowOf(view).lastHapticFeedbackPerformed());
    }

    @Test
    public void withAnimationsOffTheTickComesAtOnce() {
        setDurationScale(0f);
        drawSquare();

        view.setSelection(leftHalfSelected());
        shadowOf(Looper.getMainLooper()).idle();

        assertEquals(landing(), shadowOf(view).lastHapticFeedbackPerformed());
    }

    @Test
    public void aSelectionClearedBeforeItLandsGivesNoTick() {
        drawSquare();
        view.setSelection(leftHalfSelected());
        idle(200);

        view.setSelection(null);
        idle(800);

        assertTrue(shadowOf(view).lastHapticFeedbackPerformed() != landing());
    }

    /** The feedback a selection landing gives on this release. */
    private static int landing() {
        return Build.VERSION.SDK_INT >= 30 ? HapticFeedbackConstants.CONFIRM
                : HapticFeedbackConstants.CONTEXT_CLICK;
    }

    @Test
    public void aNewTouchPutsTheShownSelectionAway() {
        Selection selection = leftHalfSelected();
        view.setSelection(selection);
        idle(1400);
        assertEquals(SelectionView.SHOWING_STILL, view.getShowingState());

        touch(MotionEvent.ACTION_DOWN, 40, 100);

        assertEquals(SelectionView.SHOWING_CLEARING, view.getShowingState());
        assertSame("the app's selection stands until it sets another", selection,
                view.getSelection());
    }

    @Test
    public void outlinesAreTracedOffTheMainThread() throws InterruptedException {
        List<Runnable> queued = new ArrayList<>();
        SelectionView.setWorker(queued::add);
        drawSquare();

        view.setSelection(leftHalfSelected());
        assertEquals("still waiting for the outline", SelectionView.GESTURE_WAITING,
                view.getGestureState());
        assertEquals(SelectionView.SHOWING_NOTHING, view.getShowingState());

        Thread worker = new Thread(queued.get(0));
        worker.start();
        worker.join();
        assertEquals("handed back to the main thread", SelectionView.SHOWING_NOTHING,
                view.getShowingState());
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(SelectionView.SHOWING_REVEAL, view.getShowingState());
    }

    @Test
    public void anOutlineTracedForAnOlderSelectionIsDropped() {
        List<Runnable> queued = new ArrayList<>();
        SelectionView.setWorker(queued::add);
        drawSquare();
        view.setSelection(leftHalfSelected());
        view.setSelection(rightHalfSelected());

        queued.get(0).run();
        assertEquals(SelectionView.SHOWING_NOTHING, view.getShowingState());
        queued.get(1).run();
        assertEquals(SelectionView.SHOWING_REVEAL, view.getShowingState());
        float[] outline = view.getOutlines()[0];
        for (int i = 0; i < outline.length; i += 2) {
            assertTrue("the right half's outline", outline[i] >= 49.5f);
        }
    }

    @Test
    public void withAnimationsOffEachEndShowsAtOnce() {
        setDurationScale(0f);
        drawSquare();

        view.setSelection(leftHalfSelected());
        assertEquals(SelectionView.SHOWING_STILL, view.getShowingState());

        view.setSelection(null);
        assertEquals(SelectionView.SHOWING_NOTHING, view.getShowingState());

        drawSquare();
        view.setSelection(null);
        assertEquals(SelectionView.GESTURE_NONE, view.getGestureState());
    }

    @Test
    public void aSelectionIsShownWithTheRestOfThePictureDimmed() {
        setDurationScale(0f);
        view.setHighlightColor(Color.BLUE);
        view.setSelection(leftHalfSelected());

        Bitmap drawn = drawn();

        assertEquals("the object stays clear", 0, Color.alpha(drawn.getPixel(40, 100)));
        int around = drawn.getPixel(160, 100);
        assertEquals("the rest is dimmed", 0, around & 0xFFFFFF);
        assertTrue("part way: " + Integer.toHexString(around),
                Color.alpha(around) > 0x50 && Color.alpha(around) < 0xA0);
        int edge = drawn.getPixel(100, 100);
        assertTrue("a line of light along the object's edge: " + Integer.toHexString(edge),
                Color.alpha(edge) > 0xC0 && Color.blue(edge) > 0x90);
        assertEquals("but not where the object runs out of the picture", 0,
                Color.alpha(drawn.getPixel(1, 100)));
        assertEquals("nothing beyond the picture", 0, Color.alpha(drawn.getPixel(160, 20)));
    }

    /** Draws a box round most of the picture, which waits for the app. */
    private void drawSquare() {
        touch(MotionEvent.ACTION_DOWN, 20, 60);
        touch(MotionEvent.ACTION_MOVE, 180, 60);
        touch(MotionEvent.ACTION_MOVE, 180, 140);
        touch(MotionEvent.ACTION_MOVE, 20, 140);
        touch(MotionEvent.ACTION_UP, 20, 64);
    }

    /** What the view draws now. */
    @NonNull
    private Bitmap drawn() {
        Bitmap drawn = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(drawn));
        return drawn;
    }

    /** Moves the clock on, running what falls due. */
    private void idle(long millis) {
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

    /** A selection of the left half of the 100 by 50 picture. */
    private static Selection leftHalfSelected() {
        return halfSelected(new float[] {0, 0, 50, 0, 50, 50, 0, 50});
    }

    /** A selection of the right half of the 100 by 50 picture. */
    private static Selection rightHalfSelected() {
        return halfSelected(new float[] {50, 0, 100, 0, 100, 50, 50, 50});
    }

    private static Selection halfSelected(float[] loop) {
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
        Selection selection = selector.selectWithin(loop);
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
