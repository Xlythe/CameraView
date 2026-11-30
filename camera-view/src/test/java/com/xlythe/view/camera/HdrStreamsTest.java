package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Dialog;
import android.content.pm.ActivityInfo;
import android.graphics.PixelFormat;
import android.view.Display;
import android.view.View;
import android.view.Window;
import android.widget.FrameLayout;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.time.Duration;

/**
 * When an HDR stream on a TextureView is shown as HDR, and how the window is held in HDR colour
 * mode for it, and given back.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class HdrStreamsTest {
    private Activity activity;
    private View view;
    private HdrStreams streams;

    @Before
    public void setUp() {
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        view = new FrameLayout(activity);
        activity.setContentView(view);
        idle();
        streams = new HdrStreams(view);
    }

    // ---------- When it is offered ----------

    @Test
    public void anHdrDisplayShowsAnHdrStream() {
        makeTheDisplayHdr();
        assertTrue(streams.isAvailable());
    }

    @Test
    public void anSdrDisplayDoesNot() {
        assertFalse(streams.isAvailable());
    }

    @Test
    public void norDoesAViewThatIsNotOnScreen() {
        makeTheDisplayHdr();
        activity.setContentView(new FrameLayout(activity));
        assertFalse(streams.isAvailable());
    }

    /**
     * The TextureView draws its buffer in the buffer's own dataspace from Android 14. Before it,
     * an HDR stream is tone-mapped whatever the window, so nothing is offered.
     */
    @Test
    @Config(sdk = 33)
    public void norDoesAReleaseBeforeAndroid14() {
        makeTheDisplayHdr();
        assertFalse(streams.isAvailable());
    }

    @Test
    @Config(sdk = 34)
    public void android14Does() {
        makeTheDisplayHdr();
        assertTrue(streams.isAvailable());
    }

    /**
     * The stream stays on the TextureView, which draws however the view is shown: turned,
     * mirrored, faded, in a translucent window. None of it changes what is offered; a fade or a
     * translucent window only keeps the window out of HDR while it lasts.
     */
    @Test
    public void howTheViewIsShownChangesNothingOffered() {
        makeTheDisplayHdr();
        view.setRotation(30f);
        view.setScaleX(-1f);
        view.setAlpha(0.5f);
        window().setFormat(PixelFormat.TRANSLUCENT);
        window().setBackgroundDrawable(null);
        assertTrue(streams.isAvailable());
    }

    // ---------- Holding the window ----------

    @Test
    public void aStreamHoldsTheWindowInHdr() {
        makeTheDisplayHdr();
        HdrStreams.Hold hold = streams.hold();
        assertEquals(ActivityInfo.COLOR_MODE_HDR, window().getColorMode());
        assertTrue(streams.isShowing());

        hold.release();
        assertEquals("not straight away", ActivityInfo.COLOR_MODE_HDR, window().getColorMode());
        settle();
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, window().getColorMode());
        assertFalse(streams.isShowing());
    }

    /** On an SDR display the window is left alone, though the stream still takes a hold. */
    @Test
    public void anSdrDisplayLeavesTheWindowAlone() {
        HdrStreams.Hold hold = streams.hold();
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, window().getColorMode());
        assertFalse(streams.isShowing());
        hold.release();
        settle();
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, window().getColorMode());
    }

    @Test
    @Config(sdk = 33)
    public void beforeAndroid14TheWindowIsLeftAlone() {
        makeTheDisplayHdr();
        streams.hold();
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, window().getColorMode());
    }

    /**
     * A camera rebind delivers its next stream before it has finished with the last, and builds
     * its next session a few frames after closing the last. The window stays in HDR throughout.
     */
    @Test
    public void overlappingStreamsKeepTheWindowInHdr() {
        makeTheDisplayHdr();
        HdrStreams.Hold first = streams.hold();
        HdrStreams.Hold second = streams.hold();
        first.release();
        settle();
        assertEquals(ActivityInfo.COLOR_MODE_HDR, window().getColorMode());

        second.release();
        HdrStreams.Hold third = streams.hold();
        settle();
        assertEquals("the next session took over in time", ActivityInfo.COLOR_MODE_HDR,
                window().getColorMode());
        third.release();
        settle();
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, window().getColorMode());
    }

    @Test
    public void releasingTwiceIsHarmless() {
        makeTheDisplayHdr();
        HdrStreams.Hold first = streams.hold();
        HdrStreams.Hold second = streams.hold();
        first.release();
        first.release();
        settle();
        assertEquals(ActivityInfo.COLOR_MODE_HDR, window().getColorMode());
        second.release();
        settle();
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, window().getColorMode());
    }

    /** A view leaving the window, or a camera closing, gives the window back at once. */
    @Test
    public void resetPutsTheWindowBackAtOnce() {
        makeTheDisplayHdr();
        HdrStreams.Hold hold = streams.hold();
        streams.reset();
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, window().getColorMode());
        assertFalse(streams.isShowing());
        // The stream's own release, once it gets there, changes nothing.
        hold.release();
        settle();
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, window().getColorMode());
    }

    /** The window's mode is shared with whatever else holds it, such as an HDR picture. */
    @Test
    public void theWindowStaysInHdrForAnyoneElseHoldingIt() {
        makeTheDisplayHdr();
        HdrColorMode.acquire(window());
        HdrStreams.Hold hold = streams.hold();
        hold.release();
        settle();
        assertEquals(ActivityInfo.COLOR_MODE_HDR, window().getColorMode());
        HdrColorMode.release(window());
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, window().getColorMode());
    }

    /**
     * An HDR window blends a faded view differently, so while the view or a parent is faded the
     * window is left alone, and goes HDR again once nothing is.
     */
    @Test
    public void aFadeKeepsTheWindowOutOfHdrWhileItLasts() {
        makeTheDisplayHdr();
        streams.hold();
        assertEquals(ActivityInfo.COLOR_MODE_HDR, window().getColorMode());

        view.setAlpha(0.5f);
        preDraw();
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, window().getColorMode());
        assertFalse(streams.isShowing());
        view.setAlpha(1f);
        preDraw();
        assertEquals(ActivityInfo.COLOR_MODE_HDR, window().getColorMode());

        View parent = (View) view.getParent();
        parent.setAlpha(0.99f);
        preDraw();
        assertEquals("a parent's fade", ActivityInfo.COLOR_MODE_DEFAULT, window().getColorMode());
        parent.setAlpha(1f);
        parent.setTransitionAlpha(0.5f);
        preDraw();
        assertEquals("a transition's fade", ActivityInfo.COLOR_MODE_DEFAULT,
                window().getColorMode());
        parent.setTransitionAlpha(1f);
        preDraw();
        assertEquals(ActivityInfo.COLOR_MODE_HDR, window().getColorMode());
    }

    /** Turned and mirrored, the TextureView draws HDR as it draws anything, so HDR stays. */
    @Test
    public void aTurnOrAMirrorKeepsHdr() {
        makeTheDisplayHdr();
        streams.hold();
        view.setRotation(30f);
        view.setScaleX(-1f);
        preDraw();
        assertEquals(ActivityInfo.COLOR_MODE_HDR, window().getColorMode());
    }

    /** In a translucent window HDR would lose a fade, so the window is left alone. */
    @Test
    public void aTranslucentWindowStaysOutOfHdr() {
        makeTheDisplayHdr();
        streams.hold();
        window().setFormat(PixelFormat.TRANSLUCENT);
        preDraw();
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, window().getColorMode());
        window().setFormat(PixelFormat.OPAQUE);
        preDraw();
        assertEquals(ActivityInfo.COLOR_MODE_HDR, window().getColorMode());
    }

    /** A dialog's theme makes its window floating, so a view in one never puts HDR on. */
    @Test
    public void aDialogStaysOutOfHdr() {
        makeTheDisplayHdr();
        Dialog dialog = new Dialog(activity);
        FrameLayout inDialog = new FrameLayout(activity);
        dialog.setContentView(inDialog);
        dialog.show();
        idle();
        HdrStreams dialogStreams = new HdrStreams(inDialog);
        dialogStreams.hold();
        inDialog.getViewTreeObserver().dispatchOnPreDraw();
        assertFalse(dialogStreams.isShowing());
        assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, window().getColorMode());
        dialog.dismiss();
    }

    /** A stream that starts before its view is on screen puts HDR on once the view is. */
    @Test
    public void aViewThatArrivesLaterGoesHdrThen() {
        makeTheDisplayHdr();
        FrameLayout later = new FrameLayout(activity);
        HdrStreams laterStreams = new HdrStreams(later);
        laterStreams.hold();
        assertFalse(laterStreams.isShowing());
        ((FrameLayout) view).addView(later);
        idle();
        later.getViewTreeObserver().dispatchOnPreDraw();
        assertTrue(laterStreams.isShowing());
        assertEquals(ActivityInfo.COLOR_MODE_HDR, window().getColorMode());
    }

    private void preDraw() {
        view.getViewTreeObserver().dispatchOnPreDraw();
    }

    private Window window() {
        return activity.getWindow();
    }

    private void makeTheDisplayHdr() {
        Display display = view.getDisplay();
        Shadows.shadowOf(display).setDisplayHdrCapabilities(display.getDisplayId(),
                1000f, 500f, 0.0005f, Display.HdrCapabilities.HDR_TYPE_HLG,
                Display.HdrCapabilities.HDR_TYPE_HDR10);
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }

    /** Runs the main looper past the pause a released stream waits before the window goes. */
    private static void settle() {
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofSeconds(1));
    }
}
