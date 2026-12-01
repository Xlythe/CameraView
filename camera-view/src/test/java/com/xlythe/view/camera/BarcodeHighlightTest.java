package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.RectF;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;

import androidx.annotation.NonNull;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class BarcodeHighlightTest {
    /** The view's size: a phone held upright. */
    private static final int WIDTH = 1080;
    private static final int HEIGHT = 1920;
    /** The frame as the camera writes it, a quarter turn from upright. */
    private static final int RAW_WIDTH = 640;
    private static final int RAW_HEIGHT = 480;
    /** How often frames are scanned. */
    private static final long FRAME_MILLIS = 50;
    /** When a found code's brackets land. */
    private static final long LANDING = Math.round(Motion.ARRIVAL * Motion.MORPH_MILLIS);

    /** The codes the highlight chose, in order. */
    private final List<Barcode> chosen = new ArrayList<>();
    /** The codes it put back, in order. */
    private final List<Barcode> dismissed = new ArrayList<>();
    /** How far the display is turned. */
    private int displayRotation;
    private BarcodeHighlight view;

    @Before
    public void setUp() {
        setDurationScale(1f);
        view = new BarcodeHighlight(ApplicationProvider.getApplicationContext());
        view.measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, WIDTH, HEIGHT);
        view.setHost(new BarcodeHighlight.Host() {
            @Override
            public int getDisplayRotation() {
                return displayRotation;
            }

            @Override
            public void onBarcodeChosen(@NonNull Barcode barcode) {
                chosen.add(barcode);
            }

            @Override
            public void onBarcodeDismissed(@NonNull Barcode barcode) {
                dismissed.add(barcode);
            }
        });
        view.setHighlighting(true);
    }

    @After
    public void tearDown() {
        setDurationScale(1f);
    }

    @Test
    public void aCodesCornersLandOnTheViewThroughTheFramesTurnAndCrop() {
        // Upright, the frame is 480 by 640; it is scaled 3 times to cover the view and cropped
        // 180 off each side.
        see(sighting("a", upright(100, 100, 100)));

        assertArrayEquals(new float[] {120, 300, 420, 300, 420, 600, 120, 600},
                only().target, 0.01f);
    }

    @Test
    public void aMirroredPreviewMirrorsTheCorners() {
        view.onSighted(Collections.singletonList(sighting("a", upright(100, 100, 100))),
                new BarcodeHighlight.FrameShape(new RectF(0, 0, RAW_WIDTH, RAW_HEIGHT), 90,
                        true, true, SystemClock.uptimeMillis()));

        assertArrayEquals(new float[] {960, 300, 660, 300, 660, 600, 960, 600},
                only().target, 0.01f);
    }

    @Test
    public void theDisplaysTurnComesOffAFrameTurnedForTheDevice() {
        displayRotation = 90;
        view.onSighted(Collections.singletonList(sighting("a", upright(100, 100, 100))),
                new BarcodeHighlight.FrameShape(new RectF(0, 0, RAW_WIDTH, RAW_HEIGHT), 90,
                        true, false, SystemClock.uptimeMillis()));
        float[] deviceTurned = only().target.clone();
        view.setHighlighting(false);
        view.setHighlighting(true);

        displayRotation = 0;
        view.onSighted(Collections.singletonList(sighting("a", upright(100, 100, 100))),
                new BarcodeHighlight.FrameShape(new RectF(0, 0, RAW_WIDTH, RAW_HEIGHT), 0,
                        false, false, SystemClock.uptimeMillis()));

        assertArrayEquals("as a frame already turned for the display", only().target,
                deviceTurned, 0.01f);
    }

    @Test
    public void theOnlyCodeIsChosenOnceItsBracketsLandAndItHoldsStill() {
        BarcodeHighlight.Sighting code = sighting("a", upright(100, 100, 100));

        seeFor(LANDING - 100, code);
        assertEquals(BarcodeHighlight.TRACKING, view.getState());
        assertTrue(chosen.isEmpty());

        seeFor(300, code);

        assertEquals(BarcodeHighlight.CHOSEN, view.getState());
        assertEquals(1, chosen.size());
        assertEquals("a", chosen.get(0).getRawValue());
    }

    @Test
    public void aMovingCodeIsNotChosenUntilItStops() {
        long start = SystemClock.uptimeMillis();
        for (int frame = 0; frame < 30; frame++) {
            // A third of its size each frame.
            see(sighting("a", upright(100 + (frame % 2) * 34, 100, 100)));
            idle(FRAME_MILLIS);
        }
        assertTrue(SystemClock.uptimeMillis() - start > Motion.MORPH_MILLIS);
        assertTrue("not while it moves", chosen.isEmpty());

        seeFor(250, sighting("a", upright(100, 100, 100)));

        assertEquals(1, chosen.size());
    }

    @Test
    public void heldStillIsSomethingOnlyAFrameCanShow() {
        // Frames a fifth of a second apart, moving each time, with drawing in between.
        Bitmap drawn = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        for (int frame = 0; frame < 12; frame++) {
            see(sighting("a", upright(100 + (frame % 2) * 34, 100, 100)));
            for (int i = 0; i < 4; i++) {
                idle(50);
                view.draw(new Canvas(drawn));
            }
        }

        assertTrue("not chosen between frames while it moves", chosen.isEmpty());
    }

    @Test
    public void aMovingCodesBracketsAreDrawnWhereItShouldBeByNow() {
        // 30 pixels in a tenth of a second, as the view sees it: upright 10, scaled 3 times.
        see(sighting("a", upright(100, 300, 100)));
        idle(100);
        see(sighting("a", upright(110, 300, 100)));
        float[] last = only().target.clone();
        idle(100);

        view.draw(new Canvas(Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)));

        // Its last frame was taken a tenth of a second ago, so it is drawn further on: by 18,
        // as 60% of the first speed measured counts.
        float ahead = only().shown[0] - last[0];
        assertEquals("ahead of its last frame", 18f, ahead, 1f);
        assertEquals("not down", last[1], only().shown[1], 0.5f);
    }

    @Test
    public void aFramesAgeIsReadOnWhicheverClockTheCameraStampedIt() {
        long before = System.nanoTime();
        long ageOnUptime = BarcodeHighlight.Feed.frameAgeMillis(before - 80_000_000L);
        long ageOnRealtime = BarcodeHighlight.Feed.frameAgeMillis(
                SystemClock.elapsedRealtimeNanos() - 80_000_000L);
        long took = (System.nanoTime() - before) / 1_000_000;

        // At least the 80 ms it was stamped before, and no more than the call itself took on top.
        assertTrue("on uptime: " + ageOnUptime, ageOnUptime >= 80 && ageOnUptime <= 80 + took);
        assertTrue("on realtime: " + ageOnRealtime,
                ageOnRealtime >= 80 && ageOnRealtime <= 80 + took);
        assertEquals("a stamp from no clock we know", 0,
                BarcodeHighlight.Feed.frameAgeMillis(before + 60_000_000_000L));
    }

    @Test
    public void withSeveralCodesNoneIsChosenUntilOneIsTapped() {
        BarcodeHighlight.Sighting left = sighting("left", upright(20, 100, 100));
        BarcodeHighlight.Sighting right = sighting("right", upright(300, 100, 100));
        for (int frame = 0; frame < 30; frame++) {
            view.onSighted(java.util.Arrays.asList(left, right), portrait());
            idle(FRAME_MILLIS);
        }
        assertEquals(BarcodeHighlight.TRACKING, view.getState());
        assertTrue(chosen.isEmpty());

        assertFalse("a tap on neither is the preview's", view.onTap(540, 1700));
        // The right code's middle: upright (350, 150), so 3 * 350 - 180 across, 450 down.
        assertTrue(view.onTap(870, 450));

        assertEquals(1, chosen.size());
        assertEquals("right", chosen.get(0).getRawValue());
        assertEquals("right", view.getChosen().barcode.getRawValue());
    }

    @Test
    public void theLiftedCodeLandsSquaredUpInTheMiddleAtThreeFifthsOfTheWidth() {
        chooseOne();
        idle(Motion.MORPH_MILLIS);
        float[] corners = new float[8];

        view.chosenCorners(SystemClock.uptimeMillis(), corners);

        // 0.6 of 1080 is 648, round the middle at 540, 960.
        assertArrayEquals(new float[] {216, 636, 864, 636, 864, 1284, 216, 1284}, corners, 0.5f);
    }

    @Test
    public void itLiftsFromWhereItWasFound() {
        chooseOne();
        float[] corners = new float[8];

        view.chosenCorners(SystemClock.uptimeMillis(), corners);

        assertArrayEquals(view.getChosen().target, corners, 0.5f);
    }

    @Test
    public void aTapOnTheLiftedCodeIsTakenButKeepsItUp() {
        chooseOne();
        idle(Motion.MORPH_MILLIS);

        assertTrue(view.onTap(540, 960));

        assertEquals(BarcodeHighlight.CHOSEN, view.getState());
        assertTrue(dismissed.isEmpty());
    }

    @Test
    public void aTapBesideTheLiftedCodePutsItBackAndItIsNotChosenAgainByItself() {
        BarcodeHighlight.Sighting code = chooseOne();
        idle(Motion.MORPH_MILLIS);

        assertTrue(view.onTap(40, 1880));
        assertEquals(BarcodeHighlight.RETURNING, view.getState());
        assertEquals("the app hears it's going back", 1, dismissed.size());
        assertSame(chosen.get(0), dismissed.get(0));
        seeFor(Motion.MORPH_MILLIS + 100, code);
        assertEquals(BarcodeHighlight.TRACKING, view.getState());

        seeFor(1500, code);

        assertEquals("still only the once", 1, chosen.size());
        assertEquals(BarcodeHighlight.TRACKING, view.getState());
    }

    @Test
    public void dismissedItGoesBackToWhereTheCodeIsNow() {
        chooseOne();
        idle(Motion.MORPH_MILLIS);
        // The camera moved while it was up.
        BarcodeHighlight.Sighting moved = sighting("a", upright(200, 300, 100));
        seeFor(500, moved);

        view.dismiss();
        seeFor(Math.round(Motion.MORPH_MILLIS * 0.5), moved);
        float[] corners = new float[8];
        view.chosenCorners(SystemClock.uptimeMillis(), corners);
        assertTrue("on its way: " + corners[0], corners[0] > 300 && corners[0] < 700);
        seeFor(Math.round(Motion.MORPH_MILLIS * 0.4), moved);
        view.chosenCorners(SystemClock.uptimeMillis(), corners);

        // Upright (200, 300) is 420, 900 in the view.
        assertEquals(420, corners[0], 6f);
        assertEquals(900, corners[1], 6f);
    }

    @Test
    public void aCodeThatHasGoneLetsGo() {
        see(sighting("a", upright(100, 100, 100)));
        assertEquals(1, view.getCodes().size());

        for (long t = 0; t < BarcodeHighlight.LOST_MILLIS + FRAME_MILLIS; t += FRAME_MILLIS) {
            idle(FRAME_MILLIS);
            see();
        }
        assertTrue("letting go", view.getCodes().get(0).lostAt >= 0);
        idle(Motion.CLEAR_MILLIS);
        see();

        assertTrue(view.getCodes().isEmpty());
        assertTrue(chosen.isEmpty());
    }

    @Test
    public void oneTickAsTheLiftedCodeLands() {
        chooseOne();
        idle(LANDING - 50);
        assertTrue(shadowOf(view).lastHapticFeedbackPerformed() != Haptics.foundFeedback());

        idle(100);

        assertEquals(Haptics.foundFeedback(), shadowOf(view).lastHapticFeedbackPerformed());
    }

    @Test
    public void putBackBeforeItLandsItNeverTicks() {
        chooseOne();
        idle(100);

        view.dismiss();
        idle(Motion.MORPH_MILLIS);

        assertTrue(shadowOf(view).lastHapticFeedbackPerformed() != Haptics.foundFeedback());
    }

    @Test
    public void withAnimationsOffEachEndStateComesAtOnceAndItStillTicks() {
        setDurationScale(0f);
        BarcodeHighlight.Sighting code = sighting("a", upright(100, 100, 100));
        see(code);
        idle(BarcodeHighlight.HOLD_MILLIS);
        see(code);

        assertEquals(1, chosen.size());
        float[] corners = new float[8];
        view.chosenCorners(SystemClock.uptimeMillis(), corners);
        assertArrayEquals(new float[] {216, 636, 864, 636, 864, 1284, 216, 1284}, corners, 0.5f);
        assertEquals(Haptics.foundFeedback(), shadowOf(view).lastHapticFeedbackPerformed());

        view.dismiss();
        see(code);
        assertEquals(BarcodeHighlight.TRACKING, view.getState());
    }

    @Test
    public void theLiftedPixelsFloatOverTheDimmedPreview() {
        chooseOne();
        idle(Motion.MORPH_MILLIS + 600);
        Bitmap drawn = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        drawn.eraseColor(Color.WHITE);

        view.draw(new Canvas(drawn));

        int middle = drawn.getPixel(540, 960);
        assertTrue("the code's own red: " + Integer.toHexString(middle),
                Color.red(middle) > 200 && Color.green(middle) < 60);
        int corner = drawn.getPixel(20, 20);
        assertTrue("the preview dimmed: " + Integer.toHexString(corner),
                Color.red(corner) < 180 && Color.red(corner) > 60);
    }

    @Test
    public void turnedOffItLetsGoOfEverythingAndTheAppHearsTheCodeWasPutBack() {
        chooseOne();

        view.setHighlighting(false);

        assertTrue(view.getCodes().isEmpty());
        assertNull(view.getChosen());
        assertEquals(BarcodeHighlight.TRACKING, view.getState());
        assertEquals(1, dismissed.size());
    }

    @Test
    public void dismissingWithNothingLiftedDoesNothing() {
        see(sighting("a", upright(100, 100, 100)));

        view.dismiss();
        view.setHighlighting(false);

        assertTrue(dismissed.isEmpty());
    }

    @Test
    public void dismissedTheAppHearsOnceAsItStartsBack() {
        chooseOne();
        idle(Motion.MORPH_MILLIS);

        view.dismiss();
        view.dismiss();
        idle(Motion.MORPH_MILLIS);

        assertEquals(1, dismissed.size());
        assertEquals("a", dismissed.get(0).getRawValue());
    }

    @Test
    public void theScannerStoppingLeavesTheLiftedCodeUp() {
        chooseOne();
        BarcodeHighlight.Code lifted = view.getChosen();

        view.scannerStopped();
        idle(Motion.CLEAR_MILLIS + 50);
        see();

        assertSame(lifted, view.getChosen());
        assertEquals(BarcodeHighlight.CHOSEN, view.getState());
    }

    /** Sees one code, frame by frame, until the frame the highlight chooses it in. */
    private BarcodeHighlight.Sighting chooseOne() {
        BarcodeHighlight.Sighting code = sighting("a", upright(100, 100, 100));
        for (long t = 0; t <= LANDING + 200; t += FRAME_MILLIS) {
            see(code);
            if (view.getState() == BarcodeHighlight.CHOSEN) {
                return code;
            }
            idle(FRAME_MILLIS);
        }
        throw new AssertionError("never chosen");
    }

    /** One frame's codes, from a frame a quarter turn from upright on an upright display. */
    private void see(BarcodeHighlight.Sighting... sightings) {
        view.onSighted(java.util.Arrays.asList(sightings), portrait());
    }

    /** Sees these codes in a frame every {@link #FRAME_MILLIS} for this long. */
    private void seeFor(long millis, BarcodeHighlight.Sighting... sightings) {
        for (long t = 0; t < millis; t += FRAME_MILLIS) {
            see(sightings);
            idle(FRAME_MILLIS);
        }
        see(sightings);
    }

    private static BarcodeHighlight.FrameShape portrait() {
        return new BarcodeHighlight.FrameShape(new RectF(0, 0, RAW_WIDTH, RAW_HEIGHT), 90, true,
                false, SystemClock.uptimeMillis());
    }

    /**
     * A square code's corners in the frame as the camera wrote it, from where it is in the frame
     * made upright: turned a quarter clockwise, the frame's left edge is the upright top.
     */
    private static float[] upright(float left, float top, float size) {
        float[] upright = {left, top, left + size, top, left + size, top + size, left, top + size};
        float[] raw = new float[8];
        for (int i = 0; i < 4; i++) {
            raw[i * 2] = upright[i * 2 + 1];
            raw[i * 2 + 1] = RAW_HEIGHT - upright[i * 2];
        }
        return raw;
    }

    /** A QR code saying {@code value}, its pixels all red. */
    private static BarcodeHighlight.Sighting sighting(String value, float[] corners) {
        com.google.mlkit.vision.barcode.common.Barcode mlKit =
                mock(com.google.mlkit.vision.barcode.common.Barcode.class);
        when(mlKit.getRawValue()).thenReturn(value);
        when(mlKit.getFormat()).thenReturn(Barcode.Format.QR_CODE);
        Barcode barcode = new Barcode(mlKit);
        Bitmap pixels = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888);
        pixels.eraseColor(Color.RED);
        return new BarcodeHighlight.Sighting(barcode, BarcodeHighlight.keyOf(barcode, 0), corners,
                pixels, 1f);
    }

    private BarcodeHighlight.Code only() {
        assertEquals(1, view.getCodes().size());
        return view.getCodes().get(0);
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
