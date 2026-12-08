package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.hardware.display.DisplayManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A recording cropped to the view comes out as its preview showed it, with the device held each
 * of the four ways round, from either lens, and steadied or not.
 *
 * <p>A frame of the recording, shown the way its file says to show it, must have the preview's
 * shape, and must look more like the preview than like the preview mirrored or turned half way
 * round, by the same coarse correlation {@link FrontRecordingMirrorDeviceTest} uses. A quarter
 * turn would change the shape. A scene that looks much the same every way decides nothing, and
 * the case is skipped rather than passed.</p>
 *
 * <p>On CameraX these recordings are drawn through the library's own render thread rather than
 * CameraX's processor, so this is where that thread's turning, cropping and mirroring are held to
 * what the preview shows.</p>
 */
@RunWith(Parameterized.class)
public final class RecordingOrientationDeviceTest {
    /** The logcat tag each case's shapes and correlations are logged under. */
    private static final String TAG = "RecordingOrientation";

    /** How long to wait for the camera, a recording, or the activity to turn. */
    private static final long TIMEOUT_SECONDS = 30;

    /** Long enough for exposure and white balance to settle before anything is compared. */
    private static final long SETTLE_MILLIS = 1_500;

    /** How far into the recording the preview is captured, and the frame read back. */
    private static final long COMPARED_AT_MILLIS = 1_500;

    /** The grid the frames are compared at, coarse enough that two captures of a scene agree. */
    private static final int GRID = 16;

    /** How much better the closest must correlate than the next before the scene decides. */
    private static final double DECISIVE_MARGIN = 0.15;

    /** How well the closest must correlate before they count as the same scene. */
    private static final double SAME_SCENE = 0.5;

    /** How far the recording's shape may be from the preview's, long side over short. */
    private static final float SHAPE_TOLERANCE = 0.04f;

    @Parameterized.Parameters(name = "{0} {1} {2}")
    public static Collection<Object[]> cases() {
        List<Object[]> cases = new ArrayList<>();
        for (CameraView.Backend backend : new CameraView.Backend[] {
                CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X}) {
            for (String orientation : new String[] {
                    "PORTRAIT", "LANDSCAPE", "REVERSE_PORTRAIT", "REVERSE_LANDSCAPE"}) {
                for (CameraView.LensFacing lens : new CameraView.LensFacing[] {
                        CameraView.LensFacing.BACK, CameraView.LensFacing.FRONT}) {
                    cases.add(new Object[] {backend, orientation, lens});
                }
            }
        }
        return cases;
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend backend;
    /** The way round the activity is held, as an {@link ActivityInfo} orientation's name. */
    private final String orientation;
    /** The lens recorded from. */
    private final CameraView.LensFacing lens;

    public RecordingOrientationDeviceTest(@NonNull CameraView.Backend backend,
            @NonNull String orientation, @NonNull CameraView.LensFacing lens) {
        this.backend = backend;
        this.orientation = orientation;
        this.lens = lens;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeTheBackendCanRecord(backend);
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void aRecordingIsShownAsItsPreviewWas() throws Exception {
        assertLooksLikeItsPreview(record(false), "");
    }

    @Test
    public void aSteadiedRecordingIsShownAsItsPreviewWas() throws Exception {
        assertLooksLikeItsPreview(record(true), " steadied");
    }

    private void assertLooksLikeItsPreview(@NonNull Recording recording, @NonNull String how) {
        String what = String.format(Locale.US, "%s %s %s%s at %d degrees", backend, orientation,
                lens, how, recording.rotation);
        Bitmap preview = recording.preview;
        float previewShape = shape(preview.getWidth(), preview.getHeight());
        float recordedShape = shape(recording.frame.getWidth(), recording.frame.getHeight());
        Log.i(TAG, String.format(Locale.US, "%s: preview %dx%d, recording shown %dx%d", what,
                preview.getWidth(), preview.getHeight(), recording.frame.getWidth(),
                recording.frame.getHeight()));
        assertEquals(what + ": the recording is turned a quarter from its preview",
                preview.getWidth() > preview.getHeight(),
                recording.frame.getWidth() > recording.frame.getHeight());
        assertEquals(what + ": the recording is not cut to its preview's shape", previewShape,
                recordedShape, SHAPE_TOLERANCE * previewShape);

        Bitmap frame = ShownFrames.centredTo(
                recording.frame, preview.getWidth(), preview.getHeight());
        float[] shown = ShownFrames.brightness(preview, GRID, GRID);
        float[] recorded = ShownFrames.brightness(frame, GRID, GRID);
        double same = ShownFrames.correlation(recorded, shown);
        double mirrored = ShownFrames.correlation(
                recorded, ShownFrames.mirrored(shown, GRID, GRID));
        double halfTurned = ShownFrames.correlation(recorded, halfTurned(shown));
        String scores = String.format(Locale.US, "(correlation with the preview %.2f, with its"
                + " mirror image %.2f, turned half way %.2f)", same, mirrored, halfTurned);
        Log.i(TAG, what + " " + scores);
        double other = Math.max(mirrored, halfTurned);
        Assume.assumeTrue("the scene looks much the same every way, so it cannot say how the"
                        + " recording is turned " + scores,
                Math.abs(same - other) > DECISIVE_MARGIN && Math.max(same, other) > SAME_SCENE);
        assertTrue(what + ": the recording is not shown as its preview was " + scores,
                same > other);
    }

    /** A grid turned half way round, which is the grid read backwards. */
    @NonNull
    private static float[] halfTurned(@NonNull float[] grid) {
        float[] turned = new float[grid.length];
        for (int i = 0; i < grid.length; i++) {
            turned[i] = grid[grid.length - 1 - i];
        }
        return turned;
    }

    /** The long side over the short. */
    private static float shape(int width, int height) {
        return (float) Math.max(width, height) / Math.min(width, height);
    }

    /** What one recording left behind, and what was on screen while it was made. */
    private static final class Recording {
        /** The preview on screen during the recording. */
        Bitmap preview;
        /** A frame of the recording, shown as its file says. */
        Bitmap frame;
        /** The screen's rotation while recording, in degrees. */
        int rotation;
    }

    @NonNull
    private Recording record(boolean steadied) throws Exception {
        File file = File.createTempFile("orientation", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        Recording recording = new Recording();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            int requested = requestedOrientation();
            scenario.onActivity(activity -> activity.setRequestedOrientation(requested));
            recording.rotation = awaitRotation();
            SystemClock.sleep(SETTLE_MILLIS);

            CountDownLatch opened = new CountDownLatch(1);
            CountDownLatch finished = new CountDownLatch(1);
            AtomicReference<CameraView> held = new AtomicReference<>();
            AtomicReference<File> saved = new AtomicReference<>();
            // After the turn, which can make the activity again.
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                held.set(camera);
                camera.setLensFacing(lens);
                camera.setFlash(CameraView.Flash.OFF);
                camera.setShutterSoundEnabled(false);
                camera.setVideoConfirmationEnabled(false);
                camera.setAspectRatio(CameraView.AspectRatio.VIEW);
                camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                    @Override public void onVideoConfirmation() {}

                    @Override public void onVideoCaptured(File captured) {
                        saved.set(captured);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                });
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override public void onCameraClosed() {}
                        });
                if (camera.isOpen()) {
                    opened.countDown();
                } else {
                    camera.open();
                }
            });
            assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                    opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            CameraView camera = held.get();
            assertNotNull(camera);
            // Asked once the camera is open, because CameraX knows its lenses only then.
            AtomicBoolean ready = new AtomicBoolean();
            scenario.onActivity(activity -> {
                CameraView view = activity.getCameraView();
                ready.set(view.getLensFacing() == lens
                        && (!steadied || view.isStabilizationSupported()));
                if (steadied && ready.get()) {
                    view.setStabilizationEnabled(true);
                }
            });
            Assume.assumeTrue("this device has no " + lens + " camera"
                    + (steadied ? " it can steady" : ""), ready.get());
            SystemClock.sleep(SETTLE_MILLIS);

            scenario.onActivity(activity -> activity.getCameraView().startRecording(file));
            SystemClock.sleep(COMPARED_AT_MILLIS);
            recording.preview = ShownFrames.onScreen(camera);
            SystemClock.sleep(COMPARED_AT_MILLIS);
            scenario.onActivity(activity -> activity.getCameraView().stopRecording());
            assertTrue("the recording never reported",
                    finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertNotNull(backend + " failed to record", saved.get());
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
        Assume.assumeTrue("this device's encoder produced no video", file.length() > 0);
        recording.frame = ShownFrames.ofRecording(file, COMPARED_AT_MILLIS * 1_000);
        assertTrue(file.delete() || !file.exists());
        Assume.assumeTrue("no frame could be decoded from the recording", recording.frame != null);
        return recording;
    }

    /** The {@link ActivityInfo} orientation this case holds the activity in. */
    private int requestedOrientation() {
        switch (orientation) {
            case "LANDSCAPE": return ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
            case "REVERSE_PORTRAIT": return ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT;
            case "REVERSE_LANDSCAPE": return ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE;
            case "PORTRAIT":
            default: return ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        }
    }

    /**
     * Waits for the screen to settle the way this case holds it, and returns its rotation, or
     * skips where the device will not turn that way.
     */
    private int awaitRotation() {
        Display display = InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        boolean portrait = orientation.endsWith("PORTRAIT");
        boolean reverse = orientation.startsWith("REVERSE");
        long deadline = SystemClock.elapsedRealtime() + TIMEOUT_SECONDS * 1000;
        while (SystemClock.elapsedRealtime() < deadline) {
            int degrees = display.getRotation() * 90;
            boolean upright = degrees % 180 == 0;
            // A phone's natural orientation is portrait, so portrait is 0 and 180 degrees, and
            // reverse landscape is the other of 90 and 270 from landscape's 90.
            boolean reached = portrait
                    ? upright && (degrees == 180) == reverse
                    : !upright && (degrees == 270) == reverse;
            if (reached) {
                return degrees;
            }
            SystemClock.sleep(100);
        }
        Assume.assumeTrue("the screen did not turn to " + orientation, false);
        return 0;
    }
}
