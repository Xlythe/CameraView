package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.hardware.display.DisplayManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResult;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A picture and a recording taken after the screen turns, with the camera left open, come out as
 * the turned preview shows them. That covers a half turn, which keeps the activity and the view's
 * size, and a quarter turn in an activity that handles the turn itself, which resizes the view.
 * An app shouldn't have to close and reopen the camera on a turn to get either right.
 *
 * <p>Each capture is compared, as a person sees it, with the preview on screen while it was
 * taken. It must have the preview's shape, or for a LEGACY recording, which the old camera API
 * makes uncropped, at least the preview's way round. The middle of it must also look more like
 * the middle of the preview than like the preview turned any other quarter of the way round, by
 * the coarse correlation {@link RecordingOrientationDeviceTest} uses. The emulator's camera
 * doesn't move as its screen turns, so a capture still turned as before the turn would match the
 * preview turned a quarter or half way. After a half turn, a capture is also compared with the
 * same capture taken before the turn, which it must match turned half way round. That holds
 * where a capture is framed otherwise than its preview (#527). A scene that looks much the same
 * every way decides nothing, and the case is skipped rather than passed.</p>
 */
@RunWith(Parameterized.class)
public final class TurnedCaptureDeviceTest {
    /** The logcat tag each capture's shapes and correlations are logged under. */
    private static final String TAG = "TurnedCapture";

    /** How long to wait for the camera, the screen to turn, or a capture. */
    private static final long TIMEOUT_SECONDS = 30;

    /** Long enough for the preview, and exposure and white balance, to settle. */
    private static final long SETTLE_MILLIS = 2_000;

    /** How far into the recording the preview is captured, and the frame read back. */
    private static final long COMPARED_AT_MILLIS = 1_500;

    /** The grid the frames are compared at, coarse enough that two captures of a scene agree. */
    private static final int GRID = 16;

    /** How much better the closest must correlate than the next before the scene decides. */
    private static final double DECISIVE_MARGIN = 0.15;

    /** How well the closest must correlate before they count as the same scene. */
    private static final double SAME_SCENE = 0.5;

    /** The share of each side left out of a comparison, where the system's bars are drawn. */
    private static final float EDGE = 0.15f;

    /** How far a capture's shape may be from the preview's, long side over short. */
    private static final float SHAPE_TOLERANCE = 0.04f;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend mBackend;

    public TurnedCaptureDeviceTest(@NonNull CameraView.Backend backend) {
        mBackend = backend;
    }

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Before
    public void setUp() {
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(mBackend);
    }

    @After
    public void tearDown() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void capturesAfterAHalfTurnLookAsThePreviewDoes() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            assertCapturesFollowTheTurn(scenario,
                    ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE, 180, "half turn");
        }
    }

    @Test
    public void capturesAfterAQuarterTurnLookAsThePreviewDoes() throws Exception {
        try (ActivityScenario<TurnInPlaceCameraTestActivity> scenario =
                     ActivityScenario.launch(TurnInPlaceCameraTestActivity.class)) {
            assertCapturesFollowTheTurn(scenario, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, 90,
                    "quarter turn");
        }
    }

    /**
     * Opens the camera in landscape, turns the screen by {@code degrees} to {@code turnTo},
     * checks the turn kept the activity and the camera, then takes a picture and a recording and
     * checks each is turned as the preview is. Before a half turn it takes each once as well.
     */
    private <A extends CameraTestActivity> void assertCapturesFollowTheTurn(
            @NonNull ActivityScenario<A> scenario, int turnTo, int degrees,
            @NonNull String turn) throws Exception {
        holdInLandscape(scenario);
        AtomicInteger closes = new AtomicInteger();
        CountDownLatch opened = new CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        AtomicReference<A> before = new AtomicReference<>();
        scenario.onActivity(activity -> {
            before.set(activity);
            CameraView camera = activity.getCameraView();
            held.set(camera);
            camera.setFlash(CameraView.Flash.OFF);
            camera.setShutterSoundEnabled(false);
            camera.setImageConfirmationEnabled(false);
            camera.setVideoConfirmationEnabled(false);
            camera.setAspectRatio(CameraView.AspectRatio.VIEW);
            camera.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
                @Override public void onCameraOpened() {
                    opened.countDown();
                }

                @Override public void onCameraClosed() {
                    closes.incrementAndGet();
                }
            });
            camera.open();
        });
        assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        CameraView camera = held.get();
        SystemClock.sleep(SETTLE_MILLIS);

        // A half turn changes neither a capture's shape nor the scene, so what was taken before
        // it is the second thing to compare with: right after it, a capture is that turned half
        // way round.
        boolean canRecord = DeviceState.canRecord(mBackend);
        Capture pictureBefore = degrees == 180 ? takePicture(camera) : null;
        Capture recordingBefore = degrees == 180 && canRecord ? record(camera) : null;

        int from = deviceRotation();
        scenario.onActivity(activity -> activity.setRequestedOrientation(turnTo));
        int to = awaitTurn(from, degrees);
        SystemClock.sleep(SETTLE_MILLIS);
        AtomicReference<A> after = new AtomicReference<>();
        scenario.onActivity(after::set);
        String what = String.format(Locale.US, "%s, %s from %d to %d degrees", mBackend, turn,
                from, to);
        assertSame(what + ": the turn kept the activity", before.get(), after.get());
        assertEquals(what + ": the turn kept the camera open", 0, closes.get());

        String label = String.format(Locale.US, "turned-%s-%d", mBackend, degrees);
        assertFollowsTheTurn(takePicture(camera), pictureBefore, false, what + ", picture",
                label + "-picture");
        if (canRecord) {
            // The old camera API records at a size it offers, which a MediaRecorder can't crop.
            assertFollowsTheTurn(record(camera), recordingBefore,
                    mBackend == CameraView.Backend.LEGACY, what + ", recording",
                    label + "-recording");
        } else {
            Log.i(TAG, what + ": no recording, as this device can't record on " + mBackend);
        }
        assertEquals(what + ": the captures kept the camera open", 0, closes.get());
        DeviceState.onMain(camera::close);
    }

    /** What a capture came to, and what the preview showed while it was taken. */
    private static final class Capture {
        /** The preview on screen during the capture. */
        Bitmap preview;
        /** The capture as a person sees it. */
        Bitmap shown;
    }

    @NonNull
    private Capture takePicture(@NonNull CameraView camera) throws Exception {
        File file = File.createTempFile("turned", ".jpg",
                ApplicationProvider.getApplicationContext().getCacheDir());
        Capture capture = new Capture();
        capture.preview = ShownFrames.onScreen(camera);
        CaptureResult result = await(listener -> camera.takePicture(file, listener),
                "the picture");
        assertTrue(mBackend + " failed to take a picture: " + result,
                result instanceof CaptureResult.Success);
        capture.shown = ShownFrames.ofPicture(file);
        assertTrue(file.delete() || !file.exists());
        return capture;
    }

    @NonNull
    private Capture record(@NonNull CameraView camera) throws Exception {
        File file = File.createTempFile("turned", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        Capture capture = new Capture();
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<CaptureResult> result = new AtomicReference<>();
        DeviceState.onMain(() -> camera.startRecording(file, captured -> {
            result.set(captured);
            finished.countDown();
        }));
        SystemClock.sleep(COMPARED_AT_MILLIS);
        capture.preview = ShownFrames.onScreen(camera);
        SystemClock.sleep(COMPARED_AT_MILLIS);
        DeviceState.onMain(camera::stopRecording);
        assertTrue("the recording never reported",
                finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        Assume.assumeFalse(mBackend + " recorded nothing on this emulator's software encoder",
                isEmptyOnAnEmulator(result.get()));
        assertTrue(mBackend + " failed to record: " + result.get(),
                result.get() instanceof CaptureResult.Success);
        Assume.assumeTrue("this device's encoder produced no video", file.length() > 0);
        capture.shown = ShownFrames.ofRecording(file, COMPARED_AT_MILLIS * 1_000);
        assertTrue(file.delete() || !file.exists());
        Assume.assumeTrue("no frame could be decoded from the recording", capture.shown != null);
        return capture;
    }

    /**
     * Whether an emulator's software encoder gave CameraX nothing to write, which is the
     * encoder's limit rather than the library's, as in {@link LocationTaggingDeviceTest}.
     */
    private boolean isEmptyOnAnEmulator(@Nullable CaptureResult result) {
        if (!DeviceState.isEmulator() || mBackend != CameraView.Backend.CAMERA_X
                || !(result instanceof CaptureResult.Failure)) {
            return false;
        }
        String error = String.valueOf(((CaptureResult.Failure) result).getError());
        return error.contains("error 8") || error.contains("no file");
    }

    /** Starts a capture on the main thread and waits for its result. */
    @NonNull
    private static CaptureResult await(@NonNull Starter starter, @NonNull String what)
            throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<CaptureResult> result = new AtomicReference<>();
        DeviceState.onMain(() -> starter.start(captured -> {
            result.set(captured);
            done.countDown();
        }));
        assertTrue(what + " never reported", done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        return result.get();
    }

    /** Starts a capture that reports to a listener. */
    private interface Starter {
        void start(@NonNull CameraView.OnCaptureResultListener listener);
    }

    /**
     * Checks a capture taken after the turn has its preview's shape, unless it is
     * {@code uncropped}, and is turned as the preview is. Of the preview turned each quarter of
     * the way round, it has to look most like the preview as it is; and of {@code before}, the
     * same capture taken before a half turn, most like that turned half way. Either comparison
     * the scene decides is enough, and a case neither decides is skipped. Keeps the frames under
     * {@code label} for a person to look at.
     */
    private static void assertFollowsTheTurn(@NonNull Capture capture, @Nullable Capture before,
            boolean uncropped, @NonNull String what, @NonNull String label) {
        Bitmap preview = capture.preview;
        Bitmap shown = capture.shown;
        Log.i(TAG, String.format(Locale.US, "%s: preview %dx%d, shown %dx%d", what,
                preview.getWidth(), preview.getHeight(), shown.getWidth(), shown.getHeight()));
        ShownFrames.save(preview, label + "-preview");
        ShownFrames.save(shown, label + "-shown");
        assertEquals(what + " is turned a quarter from its preview",
                preview.getWidth() > preview.getHeight(), shown.getWidth() > shown.getHeight());
        if (!uncropped) {
            float previewShape = shape(preview.getWidth(), preview.getHeight());
            assertEquals(what + " is not cut to its preview's shape", previewShape,
                    shape(shown.getWidth(), shown.getHeight()), SHAPE_TOLERANCE * previewShape);
        }

        float[] captured = middleSquare(shown, preview);
        double[] fromPreview = turnedScores(captured, middleSquare(preview, preview));
        int previewTurn = decidedTurn(fromPreview);
        String scores = "(correlation with the preview " + describe(fromPreview);
        int beforeTurn = -1;
        if (before != null) {
            ShownFrames.save(before.shown, label + "-before");
            double[] fromBefore = turnedScores(captured, middleSquare(before.shown, preview));
            beforeTurn = decidedTurn(fromBefore);
            scores += "; with the capture before the turn " + describe(fromBefore);
        }
        scores += ")";
        Log.i(TAG, what + " " + scores);
        Assume.assumeTrue("the scene doesn't say how the capture is turned " + scores,
                previewTurn >= 0 || beforeTurn >= 0);
        if (previewTurn >= 0) {
            assertEquals(what + " is not shown as its preview was " + scores, 0, previewTurn);
        }
        if (beforeTurn >= 0) {
            assertEquals(what + " is not turned half way from before the turn " + scores, 2,
                    beforeTurn);
        }
    }

    /**
     * The brightness grid of the middle of a frame cut to the preview's shape: a square, so it
     * can be turned a quarter, less the edges, where on a screen drawn edge to edge the status
     * bar, the activity's title and the navigation handle sit over the preview.
     */
    @NonNull
    private static float[] middleSquare(@NonNull Bitmap frame, @NonNull Bitmap preview) {
        Bitmap shaped = ShownFrames.centredTo(frame, preview.getWidth(), preview.getHeight());
        int side = Math.round(Math.min(shaped.getWidth(), shaped.getHeight()) * (1 - 2 * EDGE));
        Bitmap middle = Bitmap.createBitmap(shaped, (shaped.getWidth() - side) / 2,
                (shaped.getHeight() - side) / 2, side, side);
        return ShownFrames.brightness(middle, GRID, GRID);
    }

    /**
     * How well a capture's grid correlates with a reference's, as it is and turned one, two and
     * three quarters clockwise.
     */
    @NonNull
    private static double[] turnedScores(@NonNull float[] captured, @NonNull float[] reference) {
        double[] scores = new double[4];
        float[] turned = reference;
        for (int quarters = 0; quarters < 4; quarters++) {
            scores[quarters] = ShownFrames.correlation(captured, turned);
            turned = quarterTurned(turned);
        }
        return scores;
    }

    /**
     * The number of quarter turns the capture best matches, or -1 if it beats the next best by
     * too little, or matches nothing well, for the scene to say.
     */
    private static int decidedTurn(@NonNull double[] scores) {
        int best = 0;
        for (int i = 1; i < scores.length; i++) {
            if (scores[i] > scores[best]) {
                best = i;
            }
        }
        for (int i = 0; i < scores.length; i++) {
            if (i != best && scores[best] - scores[i] <= DECISIVE_MARGIN) {
                return -1;
            }
        }
        return scores[best] > SAME_SCENE ? best : -1;
    }

    /** The four scores, for a failure message. */
    @NonNull
    private static String describe(@NonNull double[] scores) {
        return String.format(Locale.US, "as it is %.2f, turned a quarter %.2f, half way %.2f,"
                + " three quarters %.2f", scores[0], scores[1], scores[2], scores[3]);
    }

    /** A square grid turned a quarter clockwise. */
    @NonNull
    private static float[] quarterTurned(@NonNull float[] grid) {
        float[] turned = new float[grid.length];
        for (int row = 0; row < GRID; row++) {
            for (int column = 0; column < GRID; column++) {
                turned[row * GRID + column] = grid[(GRID - 1 - column) * GRID + row];
            }
        }
        return turned;
    }

    /** The long side over the short. */
    private static float shape(int width, int height) {
        return (float) Math.max(width, height) / Math.min(width, height);
    }

    /** Turns the screen to landscape before the camera opens, and waits for it to settle. */
    private static <A extends Activity> void holdInLandscape(
            @NonNull ActivityScenario<A> scenario) {
        scenario.onActivity(activity -> activity.setRequestedOrientation(
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE));
        long deadline = SystemClock.elapsedRealtime() + TIMEOUT_SECONDS * 1000;
        while (deviceRotation() % 180 == 0 && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(100);
        }
        Assume.assumeTrue("the screen did not turn to landscape", deviceRotation() % 180 != 0);
        SystemClock.sleep(SETTLE_MILLIS);
    }

    /**
     * Waits for the screen to turn by {@code degrees} either way from {@code from}, and returns
     * where it settled; skips where the device won't turn that way.
     */
    private static int awaitTurn(int from, int degrees) {
        long deadline = SystemClock.elapsedRealtime() + TIMEOUT_SECONDS * 1000;
        while (SystemClock.elapsedRealtime() < deadline) {
            int now = deviceRotation();
            int turned = Math.abs(now - from) % 360;
            if (Math.min(turned, 360 - turned) == degrees) {
                return now;
            }
            SystemClock.sleep(100);
        }
        Assume.assumeTrue("the screen did not turn " + degrees + " degrees from " + from, false);
        return from;
    }

    /** The device screen's rotation, in degrees. */
    private static int deviceRotation() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY)
                .getRotation() * 90;
    }
}
