package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.media.MediaMetadataRetriever;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A recording that ends at {@link CameraView#setMaxVideoDuration}, and one stopped before it,
 * on every backend: each is reported as a success only with a file that plays.
 *
 * <p>On Android 8 to 11, MediaRecorder recording from a surface crashed mediaserver at its own
 * duration limit, and the file it left had no movie header, yet it was reported as a success.</p>
 */
@RunWith(Parameterized.class)
public final class RecordingLimitDeviceTest {
    private static final String TAG = "RecordingLimitDeviceTest";

    /** How long the camera has to open. */
    private static final long OPEN_SECONDS = 30;

    /** The limit set: as long as the one the crash was seen at. */
    private static final long MAX_MILLIS = 10_000;

    /** How long a recording stopped by hand runs, well short of {@link #MAX_MILLIS}. */
    private static final long STOPPED_AFTER_MILLIS = 4_000;

    /** How long past the limit a recording may take to be reported. */
    private static final long REPORT_SECONDS = 30;

    /**
     * How far short of the limit a recording that reached it may play. The first frames reach
     * the encoder some time after the recording starts, more so behind a software-rendered
     * surface.
     */
    private static final long SHORT_OF_MAX_MILLIS = 3_000;

    /** How far past the limit a recording that reached it may play. */
    private static final long PAST_MAX_MILLIS = 1_500;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(
                CameraView.Backend.CAMERA2,
                CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend backend;

    public RecordingLimitDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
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

    /** A recording that reaches its maximum duration ends there, as a file that plays. */
    @Test
    public void aRecordingThatReachesTheMaximumPlays() throws Exception {
        long started = SystemClock.elapsedRealtime();
        CaptureResult result = record(MAX_MILLIS, 0);
        long reportedAfter = SystemClock.elapsedRealtime() - started;
        File file = successfulFile(result);
        long duration = playableDurationMillis(file);
        Log.i(TAG, backend + " stopped at the limit after " + reportedAfter + " ms: "
                + file.length() + " bytes, " + duration + " ms");
        assertTrue(backend + " played for " + duration + " ms against a limit of " + MAX_MILLIS,
                duration > MAX_MILLIS - SHORT_OF_MAX_MILLIS
                        && duration < MAX_MILLIS + PAST_MAX_MILLIS);
    }

    /** A recording stopped before its maximum duration ends at the stop, as a file that plays. */
    @Test
    public void aRecordingStoppedBeforeTheMaximumPlays() throws Exception {
        CaptureResult result = record(MAX_MILLIS, STOPPED_AFTER_MILLIS);
        File file = successfulFile(result);
        long duration = playableDurationMillis(file);
        Log.i(TAG, backend + " stopped by hand: " + file.length() + " bytes, " + duration
                + " ms");
        assertTrue(backend + " played for " + duration + " ms after a stop at "
                + STOPPED_AFTER_MILLIS + " ms", duration < MAX_MILLIS - SHORT_OF_MAX_MILLIS);
    }

    /** The file a result says was written, failing the test if it says the capture failed. */
    @NonNull
    private File successfulFile(@NonNull CaptureResult result) {
        if (result instanceof CaptureResult.Failure) {
            throw new AssertionError(backend + " reported a failure: "
                    + ((CaptureResult.Failure) result).getError());
        }
        File file = ((CaptureResult.Success) result).getFile();
        assertNotNull(backend + " reported no file", file);
        return file;
    }

    /**
     * How long a file plays for, as a player reads it, failing the test if it has no duration:
     * a file without its movie header has none.
     */
    private long playableDurationMillis(@NonNull File file) throws Exception {
        MediaMetadataRetriever reader = new MediaMetadataRetriever();
        try {
            reader.setDataSource(file.getAbsolutePath());
            String duration =
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            assertNotNull(backend + " reported a file with no duration", duration);
            long millis = Long.parseLong(duration);
            assertTrue(backend + " reported a file that plays for " + millis + " ms",
                    millis > 0);
            return millis;
        } catch (RuntimeException unreadable) {
            throw new AssertionError(backend + " reported a file no player can open: "
                    + file.length() + " bytes", unreadable);
        } finally {
            reader.release();
        }
    }

    /**
     * Records with a maximum duration, stopping by hand after a while unless that is 0, and
     * returns how the recording was reported.
     */
    @NonNull
    private CaptureResult record(long maxMillis, long stopAfterMillis) throws Exception {
        File file = File.createTempFile("limit", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        file.deleteOnExit();
        CountDownLatch reported = new CountDownLatch(1);
        AtomicReference<CaptureResult> result = new AtomicReference<>();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            try {
                onMain(() -> {
                    camera.setMaxVideoDuration(maxMillis);
                    camera.startRecording(file, captured -> {
                        result.set(captured);
                        reported.countDown();
                    });
                });
                if (stopAfterMillis > 0) {
                    Thread.sleep(stopAfterMillis);
                    onMain(camera::stopRecording);
                }
                assertTrue(backend + " never reported the recording",
                        reported.await(maxMillis / 1000 + REPORT_SECONDS, TimeUnit.SECONDS));
            } finally {
                scenario.onActivity(activity -> activity.getCameraView().close());
            }
        }
        CaptureResult captured = result.get();
        assertNotNull(captured);
        Assume.assumeFalse(backend + " recorded nothing on this device's encoder",
                isEmptyOnAnEmulator(captured));
        return captured;
    }

    /**
     * Whether an emulator's software encoder gave CameraX nothing to write, which is the
     * encoder's limit rather than the library's, as in BackendMatrixDeviceTest.
     */
    private boolean isEmptyOnAnEmulator(@Nullable CaptureResult result) {
        if (!DeviceState.isEmulator() || backend != CameraView.Backend.CAMERA_X
                || !(result instanceof CaptureResult.Failure)) {
            return false;
        }
        String error = String.valueOf(((CaptureResult.Failure) result).getError());
        return error.contains("error 8") || error.contains("no file");
    }

    /** Opens the activity's camera on the backend under test and waits until it is usable. */
    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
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
        assertTrue("the " + backend + " backend did not open "
                        + DeviceState.whyTheCameraMightNotOpen(),
                opened.await(OPEN_SECONDS, TimeUnit.SECONDS));
        CameraView camera = held.get();
        assertNotNull(camera);
        DeviceState.turnTheFlashOff(camera);
        return camera;
    }
}
