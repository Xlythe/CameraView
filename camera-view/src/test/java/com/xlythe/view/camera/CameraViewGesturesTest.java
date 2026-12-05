package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.Looper;
import android.os.Parcelable;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The swipe and double tap a CameraView reports once an app turns them on, and the taps, clicks
 * and pinches they must leave alone.
 *
 * <p>Driven through {@link CameraView#onTouchEvent} with the event times a finger would give, so
 * the timeouts are the platform's own. The view is 1000 by 2000, which makes the shortest swipe a
 * tenth of its height, 200 pixels.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@LooperMode(LooperMode.Mode.PAUSED)
public class CameraViewGesturesTest {
    /** The view's height; a swipe has to cover a tenth of it. */
    private static final int HEIGHT = 2000;

    private CameraView cameraView;
    /** Every gesture the listener heard, in order. */
    private final List<CameraView.Gesture> heard = new ArrayList<>();
    /** How many times the view clicked. */
    private final AtomicInteger clicks = new AtomicInteger();
    /** The event clock, advanced by each touch. */
    private long now;

    @Before
    public void setUp() {
        Context context = RuntimeEnvironment.getApplication();
        cameraView = new CameraView(context);
        cameraView.layout(0, 0, 1000, HEIGHT);
        cameraView.setOnGestureListener(heard::add);
        cameraView.setOnClickListener(view -> clicks.incrementAndGet());
        now = SystemClock.uptimeMillis();
    }

    @Test
    public void everyGestureIsOffByDefault() {
        for (CameraView.Gesture gesture : CameraView.Gesture.values()) {
            assertFalse(gesture + " is on", cameraView.isGestureEnabled(gesture));
        }

        swipe(500, 1500, 500, 500);
        tap(500, 1000);
        tap(500, 1000);

        assertTrue("nothing was turned on, so nothing is reported", heard.isEmpty());
        assertEquals("both taps click, as they always have", 2, clicks.get());
    }

    @Test
    public void aSwipeUpOrDownIsReported() {
        cameraView.setGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL, true);

        swipe(500, 1500, 500, 1000);
        swipe(500, 500, 520, 900);

        assertEquals(List.of(CameraView.Gesture.SWIPE_VERTICAL,
                CameraView.Gesture.SWIPE_VERTICAL), heard);
        assertEquals("a swipe is not a click", 0, clicks.get());
    }

    @Test
    public void aSwipeShorterThanATenthOfTheViewIsNotOne() {
        cameraView.setGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL, true);

        swipe(500, 1000, 500, 1000 - HEIGHT / 10 + 10);
        assertTrue(heard.isEmpty());

        swipe(500, 1000, 500, 1000 - HEIGHT / 10);
        assertEquals(List.of(CameraView.Gesture.SWIPE_VERTICAL), heard);
    }

    @Test
    public void aDiagonalOrSidewaysDragIsNotASwipe() {
        cameraView.setGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL, true);

        swipe(200, 1500, 700, 1000);
        swipe(100, 1000, 900, 1000);

        assertTrue(heard.isEmpty());
    }

    @Test
    public void aLongPressDraggedIsNotASwipe() {
        cameraView.setGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL, true);
        long down = now;
        long held = down + ViewConfiguration.getLongPressTimeout() + 50;

        touch(down, down, MotionEvent.ACTION_DOWN, 500, 1500);
        touch(down, held, MotionEvent.ACTION_MOVE, 500, 1490);
        touch(down, held + 20, MotionEvent.ACTION_MOVE, 500, 1000);
        touch(down, held + 40, MotionEvent.ACTION_UP, 500, 1000);
        now = held + 100;

        assertTrue("the finger rested before it moved", heard.isEmpty());
    }

    @Test
    public void aPinchIsNotASwipe() {
        cameraView.setGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL, true);
        long down = now;

        touch(down, down, MotionEvent.ACTION_DOWN, 500, 1500);
        pointerDown(down, down + 10, 500, 1500, 500, 1000);
        touch(down, down + 20, MotionEvent.ACTION_MOVE, 500, 1200);
        touch(down, down + 30, MotionEvent.ACTION_UP, 500, 1000);
        now = down + 100;

        assertTrue("a second finger made it a pinch", heard.isEmpty());
    }

    @Test
    public void aDoubleTapIsReportedAndItsSecondTapDoesNotClick() {
        cameraView.setGestureEnabled(CameraView.Gesture.DOUBLE_TAP, true);

        tap(500, 1000);
        assertEquals("the first tap clicks at once, without waiting for a second",
                1, clicks.get());
        tap(520, 1010);

        assertEquals(List.of(CameraView.Gesture.DOUBLE_TAP), heard);
        assertEquals("the second tap is the gesture's", 1, clicks.get());
    }

    @Test
    public void aThirdTapStartsAfresh() {
        cameraView.setGestureEnabled(CameraView.Gesture.DOUBLE_TAP, true);

        tap(500, 1000);
        tap(500, 1000);
        tap(500, 1000);

        assertEquals(List.of(CameraView.Gesture.DOUBLE_TAP), heard);
        assertEquals("the first and third taps click", 2, clicks.get());

        tap(500, 1000);
        assertEquals("the third and fourth are a double tap of their own",
                List.of(CameraView.Gesture.DOUBLE_TAP, CameraView.Gesture.DOUBLE_TAP), heard);
    }

    @Test
    public void tapsTooFarApartInTimeOrPlaceAreTwoTaps() {
        cameraView.setGestureEnabled(CameraView.Gesture.DOUBLE_TAP, true);

        tap(500, 1000);
        now += ViewConfiguration.getDoubleTapTimeout() + 50;
        tap(500, 1000);
        assertTrue("the second came too late", heard.isEmpty());

        now += ViewConfiguration.getDoubleTapTimeout() + 50;
        int slop = ViewConfiguration.get(cameraView.getContext()).getScaledDoubleTapSlop();
        tap(100, 100);
        tap(100 + slop + 10, 100);
        assertTrue("the second landed too far away", heard.isEmpty());
        assertEquals(4, clicks.get());
    }

    @Test
    public void aHeldSecondTapIsNotADoubleTap() {
        cameraView.setGestureEnabled(CameraView.Gesture.DOUBLE_TAP, true);

        tap(500, 1000);
        long down = now;
        touch(down, down, MotionEvent.ACTION_DOWN, 500, 1000);
        touch(down, down + ViewConfiguration.getLongPressTimeout() + 50,
                MotionEvent.ACTION_UP, 500, 1000);

        assertTrue(heard.isEmpty());
    }

    @Test
    public void aGestureLeftOffChangesNothing() {
        cameraView.setGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL, true);

        tap(500, 1000);
        tap(500, 1000);

        assertTrue("double taps were not asked for", heard.isEmpty());
        assertEquals(2, clicks.get());
    }

    @Test
    public void aGestureCanBeTurnedOffAgain() {
        cameraView.setGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL, true);
        cameraView.setGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL, false);

        swipe(500, 1500, 500, 500);

        assertFalse(cameraView.isGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL));
        assertTrue(heard.isEmpty());
    }

    @Test
    public void withoutAListenerAGestureIsDropped() {
        cameraView.setOnGestureListener(null);
        cameraView.setGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL, true);
        cameraView.setGestureEnabled(CameraView.Gesture.DOUBLE_TAP, true);

        swipe(500, 1500, 500, 500);
        tap(500, 1000);
        tap(500, 1000);

        assertTrue(heard.isEmpty());
        assertEquals(1, clicks.get());
    }

    @Test
    public void theGesturesTurnedOnOutliveARecreation() {
        cameraView.setGestureEnabled(CameraView.Gesture.DOUBLE_TAP, true);
        Parcelable state = cameraView.onSaveInstanceState();

        CameraView recreated = new CameraView(RuntimeEnvironment.getApplication());
        recreated.onRestoreInstanceState(state);

        assertTrue(recreated.isGestureEnabled(CameraView.Gesture.DOUBLE_TAP));
        assertFalse(recreated.isGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL));
    }

    @Test
    public void theMaskHoldsEachGesture() {
        for (CameraView.Gesture gesture : CameraView.Gesture.values()) {
            int mask = CameraView.Gesture.toMask(Collections.singleton(gesture));
            for (CameraView.Gesture other : CameraView.Gesture.values()) {
                assertEquals(gesture == other, CameraView.Gesture.inMask(mask, other));
            }
        }
    }

    /** A quick touch that lifts where it landed. */
    /**
     * A finger held still past the long-press timeout holds exposure and focus, is reported once
     * held, and the next tap lets go; neither touch clicks as a tap would, but the tap does.
     * Without a camera to focus, the hold comes at once.
     */
    @Test
    public void aLongPressHoldsAndTheNextTapLetsGo() {
        cameraView.setGestureEnabled(CameraView.Gesture.LONG_PRESS_LOCK, true);
        ICameraModule module = ReflectionHelpers.getField(cameraView, "mCameraModule");

        longPress(500, 1000);

        assertEquals(List.of(CameraView.Gesture.LONG_PRESS_LOCK), heard);
        assertTrue(module.isLongPressLocked());
        assertTrue(module.holdsAutoExposure());
        assertTrue(module.holdsFocus());
        assertFalse("the long press holds; the app's own lock is untouched",
                cameraView.isExposureLocked());
        assertFalse(cameraView.isFocusLocked());
        assertEquals("a long press is not a click", 0, clicks.get());

        tap(500, 1000);

        assertFalse(module.isLongPressLocked());
        assertFalse(module.holdsAutoExposure());
        assertEquals(1, clicks.get());
    }

    /** Off, a long press holds nothing and reports nothing, as it always did. */
    @Test
    public void aLongPressHoldsNothingWhileItIsOff() {
        ICameraModule module = ReflectionHelpers.getField(cameraView, "mCameraModule");

        longPress(500, 1000);

        assertTrue(heard.isEmpty());
        assertFalse(module.isLongPressLocked());
    }

    /** The app's own lock is not let go by a tap. */
    @Test
    public void aTapLeavesTheAppsLockAlone() {
        cameraView.setGestureEnabled(CameraView.Gesture.LONG_PRESS_LOCK, true);
        cameraView.setExposureLocked(true);
        cameraView.setFocusLocked(true);

        tap(500, 1000);

        assertTrue(cameraView.isExposureLocked());
        assertTrue(cameraView.isFocusLocked());
    }

    /** A finger held still past the long-press timeout, with the main thread run meanwhile. */
    private void longPress(float x, float y) {
        if (cameraView.getParent() == null) {
            // A long click asks the parent for a context menu, as on a screen.
            new FrameLayout(cameraView.getContext()).addView(cameraView);
            cameraView.layout(0, 0, 1000, HEIGHT);
        }
        long down = now;
        long held = ViewConfiguration.getLongPressTimeout() + 50;
        touch(down, down, MotionEvent.ACTION_DOWN, x, y);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(held));
        touch(down, down + held, MotionEvent.ACTION_UP, x, y);
        now = down + held + ViewConfiguration.getDoubleTapTimeout() + 100;
    }

    private void tap(float x, float y) {
        long down = now;
        touch(down, down, MotionEvent.ACTION_DOWN, x, y);
        touch(down, down + 40, MotionEvent.ACTION_UP, x, y);
        now = down + 100;
    }

    /** A finger drawn from one point to another in a fifth of a second. */
    private void swipe(float fromX, float fromY, float toX, float toY) {
        long down = now;
        touch(down, down, MotionEvent.ACTION_DOWN, fromX, fromY);
        for (int step = 1; step <= 4; step++) {
            float f = step / 4f;
            touch(down, down + 50L * step, MotionEvent.ACTION_MOVE,
                    fromX + (toX - fromX) * f, fromY + (toY - fromY) * f);
        }
        touch(down, down + 210, MotionEvent.ACTION_UP, toX, toY);
        // Far enough from the next touch that it cannot be the second of a double tap.
        now = down + 210 + ViewConfiguration.getDoubleTapTimeout() + 100;
    }

    private void touch(long downTime, long eventTime, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0);
        cameraView.onTouchEvent(event);
        event.recycle();
    }

    /** A second finger landing during a touch. */
    private void pointerDown(long downTime, long eventTime, float x0, float y0, float x1,
            float y1) {
        MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[2];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[2];
        for (int i = 0; i < 2; i++) {
            properties[i] = new MotionEvent.PointerProperties();
            properties[i].id = i;
            properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
        }
        coords[0].x = x0;
        coords[0].y = y0;
        coords[1].x = x1;
        coords[1].y = y1;
        MotionEvent event = MotionEvent.obtain(downTime, eventTime,
                MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                2, properties, coords, 0, 0, 1f, 1f, 0, 0, 0, 0);
        cameraView.onTouchEvent(event);
        event.recycle();
    }
}
