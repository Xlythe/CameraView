package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.animation.ValueAnimator;
import android.graphics.Matrix;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.NonNull;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Starting or stopping a recording carries the preview to the new session's crop: unchanged when
 * the crop is, held when it differs by a few percent, glided to when it differs by more, and
 * snapped to when the two cannot be compared.
 *
 * <p>The transforms are the ones the backends really produce. A 1080x1440 view showing a 4:3
 * stream is the identity, and CameraX's crop of the same stream to a 16:9 recording beside it is
 * the 4/3 zoom about the centre the device test measured on the API 37 emulator.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class PreviewTransitionTest {
    private static final int VIEW_WIDTH = 1080;
    private static final int VIEW_HEIGHT = 1440;
    private static final int BUFFER_WIDTH = 1280;
    private static final int BUFFER_HEIGHT = 960;
    private static final long GLIDE_MILLIS = 200;
    private static final float TOLERANCE = 1e-3f;

    /** Every transform the transition put on screen, in order. */
    private final List<Matrix> shown = new ArrayList<>();

    private PreviewTransition transition;

    /**
     * Sets the system's animator duration scale, which Robolectric leaves at zero: animations
     * off, as a person can turn them off in the accessibility settings.
     */
    static void setAnimatorScale(float scale) {
        ReflectionHelpers.callStaticMethod(ValueAnimator.class, "setDurationScale",
                ReflectionHelpers.ClassParameter.from(float.class, scale));
    }

    @Before
    public void setUp() {
        setAnimatorScale(1f);
        shown.clear();
        transition = new PreviewTransition(matrix -> shown.add(new Matrix(matrix)), GLIDE_MILLIS);
        // The first transform of an open camera, which always applies as it is.
        transition.show(new Matrix(), BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);
        shown.clear();
    }

    /** A zoom about the centre of the view, as a narrower crop of the same stream is shown. */
    @NonNull
    private static Matrix zoom(float scale) {
        Matrix matrix = new Matrix();
        matrix.setScale(scale, scale, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
        return matrix;
    }

    @NonNull
    private static Matrix shift(float dx, float dy) {
        Matrix matrix = new Matrix();
        matrix.setTranslate(dx, dy);
        return matrix;
    }

    @NonNull
    private static float[] values(@NonNull Matrix matrix) {
        float[] values = new float[9];
        matrix.getValues(values);
        return values;
    }

    private static float halfDiagonal() {
        return (float) Math.hypot(VIEW_WIDTH, VIEW_HEIGHT) / 2f;
    }

    @PreviewTransition.Step
    private static int decide(@NonNull Matrix from, @NonNull Matrix to) {
        return PreviewTransition.decide(from, BUFFER_WIDTH, BUFFER_HEIGHT,
                to, BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);
    }

    private void advance(long millis) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }

    // The arithmetic.

    @Test
    public void aZoomAboutTheCentreMovesTheCornersByTheZoom() {
        assertEquals(0.05f * halfDiagonal(),
                PreviewTransition.displacement(new Matrix(), zoom(1.05f), VIEW_WIDTH, VIEW_HEIGHT),
                0.5f);
        assertEquals("a zoom out moves them as far the other way", 0.05f * halfDiagonal(),
                PreviewTransition.displacement(new Matrix(), zoom(0.95f), VIEW_WIDTH, VIEW_HEIGHT),
                0.5f);
    }

    @Test
    public void aShiftMovesEveryPointByTheShift() {
        assertEquals(50f,
                PreviewTransition.displacement(new Matrix(), shift(30f, 40f), VIEW_WIDTH, VIEW_HEIGHT),
                TOLERANCE);
    }

    @Test
    public void theMoveIsMeasuredFromWhereThePreviewIsNotFromTheIdentity() {
        assertEquals(0f,
                PreviewTransition.displacement(zoom(1.25f), zoom(1.25f), VIEW_WIDTH, VIEW_HEIGHT),
                TOLERANCE);
        // From 1.25 to 1.3125 is a further 5% zoom of what is already on screen.
        assertEquals(0.05f * halfDiagonal(),
                PreviewTransition.displacement(zoom(1.25f), zoom(1.3125f), VIEW_WIDTH, VIEW_HEIGHT),
                0.5f);
    }

    @Test
    public void aTransformThatCannotBeUndoneIsInfinitelyFarFromAnything() {
        Matrix flat = new Matrix();
        flat.setScale(0f, 1f);
        assertEquals(Float.POSITIVE_INFINITY,
                PreviewTransition.displacement(flat, new Matrix(), VIEW_WIDTH, VIEW_HEIGHT), 0f);
    }

    @Test
    public void zoomsAndShiftsShareAnOrientation() {
        Matrix stretched = new Matrix();
        stretched.setScale(1.6666666f, 1f);
        stretched.postTranslate(-360f, 0f);
        assertTrue(PreviewTransition.sameOrientation(new Matrix(), zoom(1.333f)));
        assertTrue(PreviewTransition.sameOrientation(stretched, zoom(1.25f)));
        assertTrue(PreviewTransition.sameOrientation(shift(10f, 20f), zoom(0.9f)));
    }

    @Test
    public void aTurnOrAMirrorIsAnotherOrientation() {
        Matrix turned = zoom(1.333f);
        turned.postRotate(90f, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
        Matrix mirrored = zoom(1.333f);
        mirrored.postScale(-1f, 1f, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
        assertFalse(PreviewTransition.sameOrientation(new Matrix(), turned));
        assertFalse(PreviewTransition.sameOrientation(new Matrix(), mirrored));
    }

    /** Two turned transforms that differ only in zoom can be glided between. */
    @Test
    public void twoTransformsTurnedAlikeShareAnOrientation() {
        Matrix from = new Matrix();
        from.setScale(1.2f, 0.8f);
        from.postRotate(-90f, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
        Matrix to = new Matrix();
        to.setScale(1.6f, 1.1f);
        to.postTranslate(-30f, 12f);
        to.postRotate(-90f, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
        assertTrue(PreviewTransition.sameOrientation(from, to));
    }

    @Test
    public void interpolationRunsFromOneEndToTheOther() {
        float[] from = values(new Matrix());
        float[] to = values(zoom(1.3333334f));
        float[] between = new float[9];

        PreviewTransition.interpolate(from, to, 0f, between);
        assertArrayEquals(from, between, TOLERANCE);
        PreviewTransition.interpolate(from, to, 1f, between);
        assertArrayEquals(to, between, TOLERANCE);

        // Halfway between the identity and a 4/3 zoom about the centre is a 7/6 zoom about it.
        PreviewTransition.interpolate(from, to, 0.5f, between);
        assertArrayEquals(values(zoom(7f / 6f)), between, 0.01f);
    }

    /** Every step of a glide is a zoom on the way, never past either end and never squashed. */
    @Test
    public void everyStepOfAGlideIsAZoomOnTheWay() {
        Matrix fromMatrix = new Matrix();
        Matrix toMatrix = zoom(1.3333334f);
        float[] from = values(fromMatrix);
        float[] to = values(toMatrix);
        float[] between = new float[9];
        float total = PreviewTransition.displacement(fromMatrix, toMatrix, VIEW_WIDTH, VIEW_HEIGHT);
        float previous = 0f;
        for (int step = 1; step <= 10; step++) {
            PreviewTransition.interpolate(from, to, step / 10f, between);
            Matrix matrix = new Matrix();
            matrix.setValues(between);
            assertTrue(PreviewTransition.sameOrientation(fromMatrix, matrix));
            float moved = PreviewTransition.displacement(fromMatrix, matrix, VIEW_WIDTH, VIEW_HEIGHT);
            assertTrue("step " + step + " went backwards", moved >= previous);
            assertTrue("step " + step + " went too far", moved <= total + TOLERANCE);
            previous = moved;
        }
    }

    // The decision.

    @Test
    public void theSameTransformChangesNothing() {
        assertEquals(PreviewTransition.SAME, decide(zoom(1.25f), zoom(1.25f)));
        assertEquals("a fraction of a pixel is rounding", PreviewTransition.SAME,
                decide(new Matrix(), shift(0.3f, 0f)));
    }

    @Test
    public void aCropWithinTheLimitIsHeld() {
        assertEquals(PreviewTransition.HOLD, decide(new Matrix(), zoom(1.03f)));
        assertEquals(PreviewTransition.HOLD, decide(new Matrix(), zoom(0.97f)));
        assertEquals(PreviewTransition.HOLD,
                decide(new Matrix(), zoom(1f + PreviewTransition.HOLD_LIMIT - 0.001f)));
        assertEquals("a small shift is held too", PreviewTransition.HOLD,
                decide(new Matrix(), shift(0f, 0.04f * halfDiagonal())));
    }

    @Test
    public void aCropBeyondTheLimitIsGlidedTo() {
        assertEquals(PreviewTransition.GLIDE,
                decide(new Matrix(), zoom(1f + PreviewTransition.HOLD_LIMIT + 0.001f)));
        assertEquals("a 4:3 preview cropped to a 16:9 recording", PreviewTransition.GLIDE,
                decide(new Matrix(), zoom(1.3333334f)));
        assertEquals("and back again", PreviewTransition.GLIDE,
                decide(zoom(1.3333334f), new Matrix()));
        assertEquals(PreviewTransition.GLIDE,
                decide(new Matrix(), shift(0.1f * halfDiagonal(), 0f)));
    }

    @Test
    public void aBufferOfAnotherSizeSnaps() {
        assertEquals(PreviewTransition.SNAP, PreviewTransition.decide(new Matrix(),
                BUFFER_WIDTH, BUFFER_HEIGHT, zoom(1.03f), 1920, 1080, VIEW_WIDTH, VIEW_HEIGHT));
        assertEquals("even one showing the same thing", PreviewTransition.SNAP,
                PreviewTransition.decide(new Matrix(), BUFFER_WIDTH, BUFFER_HEIGHT,
                        new Matrix(), 640, 480, VIEW_WIDTH, VIEW_HEIGHT));
    }

    @Test
    public void aTurnOrAMirrorSnaps() {
        Matrix turned = new Matrix();
        turned.setRotate(90f, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
        Matrix mirrored = new Matrix();
        mirrored.setScale(-1f, 1f, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
        assertEquals(PreviewTransition.SNAP, decide(new Matrix(), turned));
        assertEquals(PreviewTransition.SNAP, decide(new Matrix(), mirrored));
    }

    @Test
    public void withoutAViewOrAnEarlierBufferThereIsNothingToCarry() {
        assertEquals(PreviewTransition.SNAP, PreviewTransition.decide(new Matrix(),
                BUFFER_WIDTH, BUFFER_HEIGHT, zoom(1.3f), BUFFER_WIDTH, BUFFER_HEIGHT, 0, 0));
        assertEquals(PreviewTransition.SNAP, PreviewTransition.decide(new Matrix(),
                0, 0, zoom(1.3f), BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT));
    }

    // On screen.

    @Test
    public void anUnexpectedTransformAppliesAtOnce() {
        Matrix target = zoom(1.3333334f);
        transition.show(target, BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);

        assertEquals(1, shown.size());
        assertEquals(target, shown.get(0));
        assertFalse(transition.isGliding());
    }

    @Test
    public void anExpectedTransformThatChangesNothingAppliesAsItIs() {
        transition.expect();
        transition.show(new Matrix(), BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);

        assertEquals(1, shown.size());
        assertEquals(new Matrix(), shown.get(0));
        assertFalse(transition.isGliding());
        assertFalse(transition.isHeld());
    }

    /** A rebuilt session's transform, carried to from the new session's first frame. */
    private void rebuild(@NonNull Matrix target) {
        transition.expect();
        transition.show(target, BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);
        transition.onFrameShown();
    }

    /** Asserts that nothing but the identity, the transform the camera opened with, was shown. */
    private void assertNothingMoved() {
        for (Matrix step : shown) {
            assertEquals("nothing should move", new Matrix(), step);
        }
    }

    @Test
    public void nothingMovesUntilTheNewSessionDrawsAFrame() {
        transition.expect();
        transition.show(zoom(1.3333334f), BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);
        assertTrue(transition.isWaitingForFrame());

        // However long the camera takes to reconfigure, the old frame stays as it was.
        advance(GLIDE_MILLIS * 5);
        assertTrue(shown.isEmpty());

        transition.onFrameShown();
        assertFalse(transition.isWaitingForFrame());
        assertEquals("the new frame is drawn where the old one was", new Matrix(), shown.get(0));
        assertTrue(transition.isGliding());
    }

    @Test
    public void aSmallChangeOfCropKeepsThePreviewWhereItWas() {
        rebuild(zoom(1.03f));
        assertNothingMoved();
        assertTrue(transition.isHeld());

        // The same transform again, as CameraX may resend it, keeps the hold.
        transition.show(zoom(1.03f), BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);
        transition.onFrameShown();
        assertNothingMoved();
        assertTrue(transition.isHeld());

        // Stopping the recording returns to the crop the preview was held at, at once.
        transition.expect();
        transition.show(new Matrix(), BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);
        assertFalse(transition.isWaitingForFrame());
        assertNothingMoved();
        assertFalse(transition.isHeld());
    }

    @Test
    public void aLayoutChangeEndsAHold() {
        rebuild(zoom(1.03f));
        shown.clear();

        Matrix relaidOut = zoom(1.5f);
        transition.show(relaidOut, BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);
        assertEquals(1, shown.size());
        assertEquals(relaidOut, shown.get(0));
        assertFalse(transition.isHeld());
    }

    @Test
    public void aLargeChangeOfCropGlidesThere() {
        Matrix target = zoom(1.3333334f);
        float total = PreviewTransition.displacement(new Matrix(), target, VIEW_WIDTH, VIEW_HEIGHT);
        rebuild(target);
        assertTrue(transition.isGliding());

        advance(GLIDE_MILLIS * 2);
        assertFalse(transition.isGliding());
        assertEquals("the glide ends exactly on the new crop",
                target, shown.get(shown.size() - 1));

        // Frame by frame from one crop to the other: several steps on the way, each further than
        // the last, and none a jump.
        int between = 0;
        float previousMoved = 0f;
        Matrix previous = new Matrix();
        for (Matrix step : shown) {
            float moved = PreviewTransition.displacement(new Matrix(), step, VIEW_WIDTH, VIEW_HEIGHT);
            assertTrue("the glide went backwards", moved >= previousMoved - TOLERANCE);
            assertTrue("a step jumped", PreviewTransition.displacement(
                    previous, step, VIEW_WIDTH, VIEW_HEIGHT) < total / 3f);
            if (moved > TOLERANCE && moved < total - TOLERANCE) {
                between++;
            }
            previousMoved = moved;
            previous = step;
        }
        assertTrue("only " + between + " steps between the two crops", between >= 4);
    }

    /** With animations turned off, the preview goes straight to the new crop. */
    @Test
    public void withAnimationsOffTheCropChangesAtOnce() {
        setAnimatorScale(0f);
        Matrix target = zoom(1.3333334f);
        rebuild(target);
        advance(16);

        assertFalse(transition.isGliding());
        assertEquals(target, shown.get(shown.size() - 1));
        for (Matrix step : shown) {
            assertTrue("nothing should be drawn between the two",
                    step.equals(new Matrix()) || step.equals(target));
        }
    }

    @Test
    public void theTargetRepeatedDuringAGlideLetsItFinish() {
        Matrix target = zoom(1.3333334f);
        rebuild(target);

        transition.show(target, BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);
        assertTrue(transition.isGliding());
        advance(GLIDE_MILLIS);
        assertEquals(target, shown.get(shown.size() - 1));
    }

    @Test
    public void anotherTransformDuringAGlideAppliesAtOnce() {
        rebuild(zoom(1.3333334f));
        assertTrue(transition.isGliding());

        Matrix rotated = new Matrix();
        rotated.setRotate(90f, VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
        transition.show(rotated, BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);
        assertFalse(transition.isGliding());
        int count = shown.size();
        assertEquals(rotated, shown.get(count - 1));

        advance(GLIDE_MILLIS);
        assertEquals("the cancelled glide must not draw again", count, shown.size());
    }

    @Test
    public void stoppingBeforeTheNewSessionDrawsLeavesThePreviewWhereItIs() {
        // The recording's session is asked for, and the recording stops before it draws. No glide
        // has begun, so nothing depends on how Robolectric paces the animator.
        transition.expect();
        transition.show(zoom(1.3333334f), BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);
        assertTrue(transition.isWaitingForFrame());

        rebuild(new Matrix());
        assertFalse(transition.isWaitingForFrame());
        assertFalse(transition.isGliding());
        assertNothingMoved();

        int count = shown.size();
        advance(GLIDE_MILLIS * 2);
        assertEquals("nothing is left to draw", count, shown.size());
    }

    @Test
    public void stoppingAfterTheGlideGlidesBack() {
        rebuild(zoom(1.3333334f));
        advance(GLIDE_MILLIS * 5);
        assertFalse(transition.isGliding());

        shown.clear();
        rebuild(new Matrix());
        assertTrue(transition.isGliding());
        assertEquals("the glide back starts where the preview is", zoom(1.3333334f),
                shown.get(0));
        advance(GLIDE_MILLIS * 5);
        assertEquals(new Matrix(), shown.get(shown.size() - 1));
        assertTrue("the glide back should take several steps", shown.size() > 3);
    }

    @Test
    public void aClosedCameraEndsAGlideAndForgetsTheBuffer() {
        rebuild(zoom(1.3333334f));
        assertTrue(transition.isGliding());

        transition.set(new Matrix());
        assertFalse(transition.isGliding());
        int count = shown.size();
        assertEquals(new Matrix(), shown.get(count - 1));
        advance(GLIDE_MILLIS);
        assertEquals(count, shown.size());

        // Reopened, there is no earlier buffer to carry from, even if a switch was expected.
        transition.expect();
        Matrix reopened = zoom(1.3333334f);
        transition.show(reopened, BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);
        assertFalse(transition.isGliding());
        assertEquals(reopened, shown.get(shown.size() - 1));
    }

    @Test
    public void anExpectationIsSpentOnOneTransform() {
        transition.expect();
        transition.show(new Matrix(), BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);
        shown.clear();

        Matrix relaidOut = zoom(1.3333334f);
        transition.show(relaidOut, BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);
        assertFalse(transition.isGliding());
        assertEquals(relaidOut, shown.get(0));
    }

    // A buffer of another size.

    @Test
    public void aNewBufferWaitsForItsFirstFrameThenCarriesOnFromWhatWasShown() {
        // The new buffer needs a 1.1 zoom to show what is on screen, and asks for 4/3.
        Matrix equivalent = zoom(1.1f);
        Matrix target = zoom(1.3333334f);
        transition.expect();
        transition.show(target, equivalent, 1920, 1080, VIEW_WIDTH, VIEW_HEIGHT);

        assertTrue("the old frame keeps the old transform", shown.isEmpty());
        assertTrue(transition.isWaitingForFrame());

        transition.onFrameShown();
        assertFalse(transition.isWaitingForFrame());
        assertEquals("the new frame first shows what the old one did", equivalent, shown.get(0));
        assertTrue(transition.isGliding());

        advance(GLIDE_MILLIS * 2);
        assertEquals(target, shown.get(shown.size() - 1));
    }

    @Test
    public void aNewBufferCloseToWhatWasShownIsHeldThere() {
        Matrix equivalent = zoom(1.1f);
        transition.expect();
        transition.show(zoom(1.12f), equivalent, 1920, 1080, VIEW_WIDTH, VIEW_HEIGHT);
        transition.onFrameShown();

        assertEquals(1, shown.size());
        assertEquals(equivalent, shown.get(0));
        assertTrue(transition.isHeld());
    }

    @Test
    public void aNewBufferNobodyCanRelateIsShownAsAskedWithItsFirstFrame() {
        Matrix target = zoom(1.3333334f);
        transition.expect();
        transition.show(target, null, 1920, 1080, VIEW_WIDTH, VIEW_HEIGHT);
        assertTrue(shown.isEmpty());

        transition.onFrameShown();
        assertEquals(1, shown.size());
        assertEquals(target, shown.get(0));
        assertFalse(transition.isGliding());

        // Later frames change nothing.
        transition.onFrameShown();
        assertEquals(1, shown.size());
    }

    @Test
    public void whatANewBufferAsksForWhileItWaitsReplacesWhatItAskedBefore() {
        Matrix target = zoom(1.25f);
        transition.expect();
        transition.show(zoom(1.3333334f), null, 1920, 1080, VIEW_WIDTH, VIEW_HEIGHT);
        transition.show(target, null, 1920, 1080, VIEW_WIDTH, VIEW_HEIGHT);
        assertTrue(transition.isWaitingForFrame());

        transition.onFrameShown();
        assertEquals(target, shown.get(shown.size() - 1));
    }

    @Test
    public void aClosedCameraForgetsAWaitingBuffer() {
        transition.expect();
        transition.show(zoom(1.3333334f), null, 1920, 1080, VIEW_WIDTH, VIEW_HEIGHT);
        transition.set(new Matrix());
        shown.clear();

        transition.onFrameShown();
        assertTrue(shown.isEmpty());
        assertFalse(transition.isWaitingForFrame());
    }

    @Test
    public void anExpectationLapses() {
        transition.expect();
        long expectedAt = SystemClock.uptimeMillis();
        advance(PreviewTransition.EXPECT_WINDOW_MILLIS + 1);
        assertTrue(SystemClock.uptimeMillis() > expectedAt + PreviewTransition.EXPECT_WINDOW_MILLIS);

        Matrix late = zoom(1.3333334f);
        transition.show(late, BUFFER_WIDTH, BUFFER_HEIGHT, VIEW_WIDTH, VIEW_HEIGHT);
        assertFalse(transition.isGliding());
        assertEquals(late, shown.get(shown.size() - 1));
    }
}
