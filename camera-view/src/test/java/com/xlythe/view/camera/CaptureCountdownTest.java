package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.media.MediaActionSound;
import android.os.Looper;
import android.os.Parcelable;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.MotionEvent;
import android.view.View;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowMediaActionSound;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A delayed picture or recording: the count on screen, what the listener hears, and every way of
 * cancelling it.
 *
 * <p>No camera is open, so a capture that is taken fails at once, and that failure is how the
 * test sees the moment it was taken.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@LooperMode(LooperMode.Mode.PAUSED)
public class CaptureCountdownTest {
    private Context context;
    private CameraView cameraView;
    private final Heard heard = new Heard();
    private final File file = new File("countdown.jpg");

    /** Everything a listener heard, in order. */
    private static final class Heard implements CameraView.OnImageCapturedListener,
            CameraView.OnVideoCapturedListener, CameraView.OnCountdownListener {
        final List<Long> countdown = new ArrayList<>();
        int cancelled;
        int taken;

        @Override public void onImageConfirmation() {}

        @Override public void onVideoConfirmation() {}

        @Override public void onCountdown(long remainingMillis) {
            countdown.add(remainingMillis);
        }

        @Override public void onCountdownCancelled() {
            cancelled++;
        }

        /** No camera is open, so a capture that is taken fails. */
        @Override public void onFailure() {
            taken++;
        }
    }

    @Before
    public void setUp() {
        ShadowMediaActionSound.reset();
        context = RuntimeEnvironment.getApplication();
        cameraView = new CameraView(context);
        cameraView.setId(1);
        cameraView.layout(0, 0, 1080, 1920);
        cameraView.setOnImageCapturedListener(heard);
        cameraView.setOnVideoCapturedListener(heard);
        cameraView.setOnCountdownListener(heard);
    }

    @After
    public void tearDown() {
        ShadowMediaActionSound.reset();
    }

    /** Every one of the last ten seconds shows, every fifth before them, and always the first. */
    @Test
    public void theCountShowsTheLastTenAndEveryFifthBefore() {
        assertTrue(CameraView.isCountShown(10, false));
        assertTrue(CameraView.isCountShown(1, false));
        assertTrue(CameraView.isCountShown(15, false));
        assertTrue(CameraView.isCountShown(30, false));
        assertFalse(CameraView.isCountShown(14, false));
        assertFalse(CameraView.isCountShown(11, false));
        assertTrue("the first number shows, whatever it is", CameraView.isCountShown(12, true));
    }

    /** Without a delay, a picture is taken at once. */
    @Test
    public void withoutADelayAPictureIsTakenAtOnce() {
        assertEquals(0, cameraView.getCaptureDelay());
        cameraView.takePicture(file);
        idle();
        assertEquals(1, heard.taken);
        assertTrue(heard.countdown.isEmpty());
    }

    /**
     * Three seconds: a number each second, the listener told each second, the tick each second
     * with the shutter sound on, and the picture taken at the end and not before.
     */
    @Test
    public void aDelayedPictureCountsDownThenIsTaken() {
        cameraView.setCaptureDelay(3_000);
        cameraView.takePicture(file);
        CountdownView countdown = countdown();
        assertTrue(cameraView.isCountingDown());
        assertEquals("3", countdown.getText());
        assertEquals(0, heard.taken);

        advance(1_000);
        assertEquals("2", countdown.getText());
        advance(1_000);
        assertEquals("1", countdown.getText());
        assertEquals(0, heard.taken);
        advance(1_000);
        assertEquals("taken at the end of the count", 1, heard.taken);
        assertFalse(cameraView.isCountingDown());
        assertEquals(List.of(3_000L, 2_000L, 1_000L), heard.countdown);
        assertEquals(3, ShadowMediaActionSound.getPlayCount(MediaActionSound.FOCUS_COMPLETE));
    }

    /** With the shutter sound off, the count is silent. */
    @Test
    public void withTheShutterSoundOffTheCountIsSilent() {
        cameraView.setShutterSoundEnabled(false);
        cameraView.setCaptureDelay(2_000);
        cameraView.takePicture(file);
        advance(2_000);
        assertEquals(1, heard.taken);
        assertEquals(0, ShadowMediaActionSound.getPlayCount(MediaActionSound.FOCUS_COMPLETE));
    }

    /**
     * Fifteen seconds: the number shows at 15, then not again until 10, then every second; the
     * listener hears every second.
     */
    @Test
    public void aLongDelayShowsEveryFiveSecondsThenEverySecond() {
        cameraView.setCaptureDelay(15_000);
        cameraView.takePicture(file);
        CountdownView countdown = countdown();
        List<String> shown = new ArrayList<>();
        shown.add(countdown.getText());
        for (int second = 1; second < 15; second++) {
            countdown.clear();
            advance(1_000);
            shown.add(countdown.getText());
        }
        advance(1_000);
        List<String> expected = new ArrayList<>();
        expected.add("15");
        for (int i = 0; i < 4; i++) {
            expected.add(null);
        }
        for (int seconds = 10; seconds >= 1; seconds--) {
            expected.add(String.valueOf(seconds));
        }
        assertEquals(expected, shown);
        assertEquals(15, heard.countdown.size());
        assertEquals(1, heard.taken);
    }

    /** A delay that is not whole seconds starts on the seconds rounded up, and keeps time. */
    @Test
    public void aPartSecondDelayRoundsUp() {
        cameraView.setCaptureDelay(2_500);
        cameraView.takePicture(file);
        assertEquals("3", countdown().getText());
        advance(500);
        assertEquals("2", countdown().getText());
        advance(1_999);
        assertEquals(0, heard.taken);
        advance(1);
        assertEquals(1, heard.taken);
    }

    /** A tap on the preview cancels the count; no picture is taken, and the listener hears it. */
    @Test
    public void aTapCancelsTheCount() {
        cameraView.setCaptureDelay(3_000);
        cameraView.takePicture(file);
        long now = SystemClock.uptimeMillis();
        cameraView.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN,
                500, 500, 0));
        cameraView.dispatchTouchEvent(MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP,
                500, 500, 0));
        assertCancelled();
    }

    /** cancelCapture() cancels it, and does nothing when nothing counts down. */
    @Test
    public void cancelCaptureCancelsTheCount() {
        cameraView.cancelCapture();
        assertEquals(0, heard.cancelled);
        cameraView.setCaptureDelay(3_000);
        cameraView.takePicture(file);
        advance(1_000);
        cameraView.cancelCapture();
        assertCancelled();
    }

    /** Taking a picture again while it counts stops the count, as a self-timer's button does. */
    @Test
    public void askingAgainCancelsTheCount() {
        cameraView.setCaptureDelay(3_000);
        cameraView.takePicture(file);
        cameraView.takePicture(file);
        assertCancelled();
    }

    /** Closing the camera cancels it. */
    @Test
    public void closingCancelsTheCount() {
        cameraView.setCaptureDelay(3_000);
        cameraView.takePicture(file);
        cameraView.close();
        idle();
        assertCancelled();
    }

    /** The view leaving the screen, or its window going, cancels it. */
    @Test
    public void leavingTheScreenCancelsTheCount() {
        android.app.Activity activity = Robolectric.buildActivity(android.app.Activity.class)
                .setup().get();
        CameraView attached = new CameraView(activity);
        attached.setOnImageCapturedListener(heard);
        attached.setOnCountdownListener(heard);
        activity.setContentView(attached);
        idle();
        attached.setCaptureDelay(3_000);
        attached.takePicture(file);
        assertTrue(attached.isCountingDown());
        attached.dispatchWindowVisibilityChanged(View.GONE);
        assertEquals(1, heard.cancelled);
        assertFalse(attached.isCountingDown());

        attached.takePicture(file);
        assertTrue(attached.isCountingDown());
        ((android.view.ViewGroup) attached.getParent()).removeView(attached);
        assertEquals(2, heard.cancelled);
        advance(3_000);
        assertEquals(0, heard.taken);
    }

    /**
     * A delayed recording counts down to its start, heard by the video listener, and stopping it
     * before then cancels it.
     */
    @Test
    public void aDelayedRecordingCountsDownToItsStart() {
        cameraView.setCaptureDelay(2_000);
        cameraView.startRecording(new File("countdown.mp4"));
        assertEquals("2", countdown().getText());
        advance(1_999);
        assertEquals("the recording waits for the count to end", 0, heard.taken);
        assertFalse(cameraView.isRecording());
        advance(1);
        assertEquals(List.of(2_000L, 1_000L), heard.countdown);
        assertEquals("the recording was started at the end of the count", 1, heard.taken);

        cameraView.startRecording(new File("countdown.mp4"));
        cameraView.stopRecording();
        assertEquals(1, heard.cancelled);
        advance(2_000);
        assertEquals(1, heard.taken);
    }

    /**
     * A picture asked for with a listener of its own counts down too, and the listener hears
     * nothing until the picture is taken, then hears it once.
     */
    @Test
    public void aDelayedPictureReportsToItsListenerOnceTaken() {
        List<CaptureResult> results = new ArrayList<>();
        cameraView.setCaptureDelay(2_000);
        cameraView.takePicture(file, results::add);
        advance(1_999);
        assertTrue("nothing is reported while it counts", results.isEmpty());
        advance(1);
        idle();
        assertEquals(1, heard.taken);
        assertEquals(1, results.size());
    }

    /**
     * A cancelled count is a cancelled capture to the listener it was asked for with, which hears
     * it once, for a picture and for a recording alike.
     */
    @Test
    public void aCancelledCountFailsTheCapturesListener() {
        List<CaptureResult> picture = new ArrayList<>();
        cameraView.setCaptureDelay(3_000);
        cameraView.takePicture(file, picture::add);
        cameraView.cancelCapture();
        assertCancelled();
        assertEquals(1, picture.size());
        assertTrue(isCancelled(picture.get(0)));

        List<CaptureResult> recording = new ArrayList<>();
        cameraView.startRecording(new File("countdown.mp4"), recording::add);
        cameraView.stopRecording();
        advance(3_000);
        assertEquals(1, recording.size());
        assertTrue(isCancelled(recording.get(0)));
        assertEquals(0, heard.taken);
    }

    /**
     * Asking again while it counts stops the count, and the second call, which takes nothing
     * either, is reported to its own listener as cancelled too.
     */
    @Test
    public void askingAgainFailsBothListeners() {
        List<CaptureResult> first = new ArrayList<>();
        List<CaptureResult> second = new ArrayList<>();
        cameraView.setCaptureDelay(3_000);
        cameraView.takePicture(file, first::add);
        cameraView.takePicture(file, second::add);
        assertCancelled();
        assertEquals(1, first.size());
        assertTrue(isCancelled(first.get(0)));
        assertEquals(1, second.size());
        assertTrue(isCancelled(second.get(0)));
    }

    /** The delay comes from a layout and survives a configuration change; it is never negative. */
    @Test
    public void theDelayIsReadFromALayoutAndSurvivesARestore() {
        CameraView fromLayout = new CameraView(context, Robolectric.buildAttributeSet()
                .addAttribute(R.attr.captureDelay, "3000")
                .addAttribute(R.attr.countdownTextAppearance,
                        "@android:style/TextAppearance.Large.Inverse")
                .build());
        assertEquals(3_000, fromLayout.getCaptureDelay());
        fromLayout.setId(2);

        SparseArray<Parcelable> state = new SparseArray<>();
        fromLayout.saveHierarchyState(state);
        CameraView restored = new CameraView(context);
        restored.setId(2);
        restored.restoreHierarchyState(state);
        assertEquals(3_000, restored.getCaptureDelay());

        restored.setCaptureDelay(-5);
        assertEquals(0, restored.getCaptureDelay());
    }

    /** The number is formatted for the locale. */
    @Test
    public void theNumberIsFormattedForTheLocale() {
        Locale before = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"));
            CountdownView countdown = new CountdownView(context);
            countdown.show(3);
            assertEquals("٣", countdown.getText());
        } finally {
            Locale.setDefault(before);
        }
    }

    /**
     * A number is drawn in the middle of the preview in its colour as it shows, and has gone by
     * the time the next one is due.
     */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void aNumberIsDrawnThenFades() {
        CountdownView countdown = new CountdownView(context);
        countdown.layout(0, 0, 400, 400);
        countdown.setTextAppearance(android.R.style.TextAppearance_Large_Inverse);
        countdown.show(8);
        countdown.freezeAt(CountdownView.NUMBER_MILLIS / 4);
        Bitmap bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888);
        countdown.draw(new Canvas(bitmap));
        assertTrue("nothing was drawn in the middle", inked(bitmap));

        countdown.freezeAt(CountdownView.NUMBER_MILLIS);
        bitmap.eraseColor(Color.TRANSPARENT);
        countdown.draw(new Canvas(bitmap));
        assertFalse("the number is still there when the next is due", inked(bitmap));

        countdown.clear();
        assertNull(countdown.getText());
    }

    /** Whether anything opaque was drawn near the middle. */
    private static boolean inked(Bitmap bitmap) {
        for (int y = 150; y < 250; y += 2) {
            for (int x = 150; x < 250; x += 2) {
                if (Color.alpha(bitmap.getPixel(x, y)) > 128) {
                    return true;
                }
            }
        }
        return false;
    }

    private void assertCancelled() {
        assertEquals(1, heard.cancelled);
        assertFalse(cameraView.isCountingDown());
        assertNull(countdown().getText());
        advance(5_000);
        assertEquals("a cancelled count takes nothing", 0, heard.taken);
    }

    private static boolean isCancelled(CaptureResult result) {
        return result instanceof CaptureResult.Failure
                && ((CaptureResult.Failure) result).getError() instanceof CameraError.Cancelled;
    }

    private CountdownView countdown() {
        for (int i = 0; i < cameraView.getChildCount(); i++) {
            if (cameraView.getChildAt(i) instanceof CountdownView) {
                return (CountdownView) cameraView.getChildAt(i);
            }
        }
        throw new AssertionError("CameraView has no countdown");
    }

    private static void advance(long millis) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }
}
