package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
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

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.time.Duration;

/** How the focus reticle comes and goes: a lock's tick, its hold, and letting go. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class FocusReticleTest {
    /** A metering area in the middle of the view. */
    private static final RectF AREA = new RectF(130, 130, 230, 230);

    private FocusReticle reticle;

    @Before
    public void setUp() {
        setDurationScale(1f);
        reticle = new FocusReticle(ApplicationProvider.getApplicationContext());
        reticle.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY));
        reticle.layout(0, 0, 360, 360);
    }

    @After
    public void tearDown() {
        setDurationScale(1f);
    }

    @Test
    public void aLockTicksOnce() {
        reticle.showAt(AREA);
        idle(Motion.MORPH_MILLIS);

        reticle.settle(true);

        assertEquals(Haptics.foundFeedback(), shadowOf(reticle).lastHapticFeedbackPerformed());
    }

    @Test
    public void aLockIsDrawnAsItComesRatherThanAfterTheHold() {
        reticle.showAt(AREA);
        idle(Motion.MORPH_MILLIS);
        shadowOf(reticle).clearWasInvalidated();

        reticle.settle(true);

        assertTrue("redrawn in the locked colour at once", shadowOf(reticle).wasInvalidated());
    }

    @Test
    public void aFocusThatDidNotLockDoesNotTick() {
        reticle.showAt(AREA);
        idle(Motion.MORPH_MILLIS);

        reticle.settle(false);

        assertNotEquals(Haptics.foundFeedback(), shadowOf(reticle).lastHapticFeedbackPerformed());
    }

    @Test
    public void aLockIsHeldThenLetGo() {
        reticle.showAt(AREA);
        idle(Motion.MORPH_MILLIS);
        reticle.settle(true);

        idle(300);
        assertTrue("held", drawsSomething());

        idle(450 + Motion.CLEAR_MILLIS);
        assertTrue("then gone", !drawsSomething());
    }

    @Test
    public void withAnimationsOffALockIsStillHeldLongEnoughToRead() {
        setDurationScale(0f);
        reticle.showAt(AREA);
        idle(16);
        assertTrue("there at once", drawsSomething());

        reticle.settle(true);
        idle(300);
        assertTrue("held, though nothing moves", drawsSomething());

        idle(200);
        assertTrue("then gone at once", !drawsSomething());
    }

    /**
     * A lock the camera reported just before a long press held it stays up while it is held,
     * past when the settled lock would have let go.
     */
    @Test
    public void aLockHeldSoonAfterItSettledStaysUpWhileHeld() {
        reticle.showAt(AREA);
        idle(Motion.MORPH_MILLIS);
        reticle.settle(true);
        idle(100);

        reticle.hold();
        idle(450 + Motion.CLEAR_MILLIS + 100);

        assertTrue(reticle.isHeld());
        assertTrue("still drawn while held", drawsSomething());
    }

    /** The same with animations off, as on the test emulators. */
    @Test
    public void withAnimationsOffALockHeldSoonAfterItSettledStaysUpWhileHeld() {
        setDurationScale(0f);
        reticle.showAt(AREA);
        idle(16);
        reticle.settle(true);
        idle(100);

        reticle.hold();
        idle(450 + 100);

        assertTrue("still drawn while held", drawsSomething());
    }

    @Test
    public void aLockGlowsOnlyFaintlyPastItsStroke() {
        reticle.showAt(AREA);
        idle(Motion.MORPH_MILLIS);
        // At the height of a lock's bloom, the brightest the glow gets.
        reticle.settle(true);

        Bitmap drawn = Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888);
        drawn.eraseColor(Color.BLACK);
        reticle.draw(new Canvas(drawn));

        // The left side of the reticle runs down x = 130; its tick sits on y = 180, inside it.
        int stroke = brightest(drawn.getPixel(130, 160));
        int nearby = brightest(drawn.getPixel(127, 180));
        int beyond = brightest(drawn.getPixel(124, 180));
        assertTrue("the stroke shows: " + stroke, stroke > 0xC0);
        assertTrue("3 dp out, a faint glow: " + nearby, nearby < 0x20);
        assertTrue("6 dp out, none: " + beyond, beyond < 0x08);
    }

    /** The brightest of a colour's channels. */
    private static int brightest(int colour) {
        return Math.max(Color.red(colour), Math.max(Color.green(colour), Color.blue(colour)));
    }

    /** Whether the reticle draws anything over a black background. */
    private boolean drawsSomething() {
        Bitmap drawn = Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888);
        drawn.eraseColor(Color.BLACK);
        reticle.draw(new Canvas(drawn));
        int[] pixels = new int[360 * 360];
        drawn.getPixels(pixels, 0, 360, 0, 0, 360, 360);
        for (int pixel : pixels) {
            if ((pixel & 0x00FFFFFF) != 0) {
                return true;
            }
        }
        return false;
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
