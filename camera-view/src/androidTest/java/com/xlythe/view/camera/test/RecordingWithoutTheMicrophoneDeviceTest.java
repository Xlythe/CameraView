package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraError;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A recording asked for without the microphone permission, on every backend: the camera stays
 * open and goes on taking pictures (#529). Camera2 and the old API refuse the recording, saying
 * which permission is missing. CameraX records the picture alone.
 *
 * <p>Runs only with the permission revoked, which a test can't do to its own running process:
 * {@code adb shell pm revoke com.xlythe.view.camera.test android.permission.RECORD_AUDIO} after
 * the install. Otherwise it skips.</p>
 */
@RunWith(Parameterized.class)
public final class RecordingWithoutTheMicrophoneDeviceTest {
    private static final String TAG = "NoMicrophoneDeviceTest";

    /** How long the camera has to open, and a capture to be reported. */
    private static final long TIMEOUT_SECONDS = 30;

    /** How long a recording CameraX makes runs before it is stopped. */
    private static final long RECORD_MILLIS = 2_000;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(
                CameraView.Backend.CAMERA2,
                CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions =
            GrantPermissionRule.grant(Manifest.permission.CAMERA);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend backend;

    public RecordingWithoutTheMicrophoneDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue("runs with RECORD_AUDIO revoked",
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED);
        DeviceState.assumeATestableCamera();
        DeviceState.assumeTheBackendCanRecord(backend);
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void theCameraStaysOpenAndTakesPictures() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File video = File.createTempFile("nomic", ".mp4", context.getCacheDir());
        File picture = File.createTempFile("nomic", ".jpg", context.getCacheDir());
        AtomicInteger closes = new AtomicInteger();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario, closes);
            try {
                CaptureResult recording = record(camera, video);
                Log.i(TAG, backend + " recording: " + recording);
                if (backend == CameraView.Backend.CAMERA_X) {
                    assertTrue("CameraX records the picture alone: " + recording,
                            recording instanceof CaptureResult.Success
                                    || isEmptyOnAnEmulator(recording));
                } else {
                    assertTrue(backend + " refuses the recording: " + recording,
                            recording instanceof CaptureResult.Failure);
                    CameraError error = ((CaptureResult.Failure) recording).getError();
                    assertTrue(backend + " says why: " + error,
                            error instanceof CameraError.PermissionDenied);
                    assertEquals(Manifest.permission.RECORD_AUDIO,
                            ((CameraError.PermissionDenied) error).getPermission());
                }

                assertTrue(backend + " stays open", onMain(camera::isOpen));
                CaptureResult taken = takePicture(camera, picture);
                Log.i(TAG, backend + " picture after: " + taken);
                assertTrue(backend + " takes a picture after: " + taken,
                        taken instanceof CaptureResult.Success);
                assertEquals(backend + " never closed", 0, closes.get());
            } finally {
                scenario.onActivity(activity -> activity.getCameraView().close());
            }
        } finally {
            video.delete();
            picture.delete();
        }
    }

    /** Starts a recording, stops it after a while if it is still going, and returns its report. */
    @NonNull
    private CaptureResult record(@NonNull CameraView camera, @NonNull File file)
            throws Exception {
        CountDownLatch reported = new CountDownLatch(1);
        AtomicReference<CaptureResult> result = new AtomicReference<>();
        onMain(() -> camera.startRecording(file, captured -> {
            result.set(captured);
            reported.countDown();
        }));
        if (!reported.await(RECORD_MILLIS, TimeUnit.MILLISECONDS)) {
            onMain(() -> {
                if (camera.isRecording()) {
                    camera.stopRecording();
                }
            });
        }
        assertTrue(backend + " never reported the recording",
                reported.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        CaptureResult captured = result.get();
        assertNotNull(captured);
        return captured;
    }

    /** Takes a picture and returns its report. */
    @NonNull
    private CaptureResult takePicture(@NonNull CameraView camera, @NonNull File file)
            throws Exception {
        CountDownLatch reported = new CountDownLatch(1);
        AtomicReference<CaptureResult> result = new AtomicReference<>();
        onMain(() -> camera.takePicture(file, captured -> {
            result.set(captured);
            reported.countDown();
        }));
        assertTrue(backend + " never reported the picture",
                reported.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        CaptureResult captured = result.get();
        assertNotNull(captured);
        return captured;
    }

    /**
     * Whether an emulator's software encoder gave CameraX nothing to write, which is the
     * encoder's limit rather than the library's, as in RecordingLimitDeviceTest.
     */
    private boolean isEmptyOnAnEmulator(@NonNull CaptureResult result) {
        if (!DeviceState.isEmulator() || !(result instanceof CaptureResult.Failure)) {
            return false;
        }
        String error = String.valueOf(((CaptureResult.Failure) result).getError());
        return error.contains("error 8") || error.contains("no file");
    }

    /**
     * Opens the activity's camera on the backend under test, waits until it is usable, and
     * counts each close from then on.
     */
    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull AtomicInteger closes) throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
            camera.setShutterSoundEnabled(false);
            camera.setImageConfirmationEnabled(false);
            camera.setVideoConfirmationEnabled(false);
            camera.setOnCameraStateChangedListener(
                    new CameraView.OnCameraStateChangedListener() {
                        @Override public void onCameraOpened() {
                            opened.countDown();
                        }

                        @Override public void onCameraClosed() {
                            if (opened.getCount() == 0) {
                                closes.incrementAndGet();
                            }
                        }
                    });
            if (camera.isOpen()) {
                opened.countDown();
            } else {
                camera.open();
            }
        });
        assertTrue("the " + backend + " backend did not open "
                        + DeviceState.whyTheCameraMightNotOpen(),
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        CameraView camera = held.get();
        assertNotNull(camera);
        DeviceState.turnTheFlashOff(camera);
        return camera;
    }
}
