package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResult;
import com.xlythe.view.camera.Suggestion;

import org.junit.After;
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
 * Pictures and recordings asked for just as detections turn on or off, on the real pipeline, on
 * each backend. Turning them on or off rebuilds a camera2 session, to carry the frames they look
 * at or to leave them out, and a capture asked for meanwhile was refused (#390). Each is asked
 * for at several delays after the change, so that some land inside the rebuild, and each must
 * succeed. Every file is deleted once checked.
 */
@RunWith(Parameterized.class)
public final class CapturesAsDetectionsChangeDeviceTest {
    private static final String TAG = "DetectionsChange";

    /** What is turned on: the two that need no model beyond ML Kit's codes. */
    private static final int DETECTIONS = Suggestion.BARCODE | Suggestion.DOCUMENT;

    /** How long after the change each capture is asked for, in ms; 0 is in the same call. */
    private static final long[] DELAYS = {0, 15, 40, 80, 150};

    /**
     * How long each recording runs: long enough for an emulator's software encoder to write
     * something, which it may not in a second.
     */
    private static final long RECORD_MILLIS = 3000;

    /** How long the camera is left between captures, for the last change to settle. */
    private static final long SETTLE_MILLIS = 1500;

    private static final long TIMEOUT_SECONDS = 30;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    public CapturesAsDetectionsChangeDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        // Detections read YUV frames, which take an older emulator's camera down.
        DeviceState.assumeYuvBuffersWork();
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** A picture asked for as detections come on, and as they go off, is taken. */
    @Test
    public void aPictureAskedForAsDetectionsChangeIsTaken() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario = open()) {
            CameraView camera = cameraOf(scenario);
            for (long delay : DELAYS) {
                for (int detections : new int[] {DETECTIONS, 0}) {
                    File file = File.createTempFile("detections", ".jpg",
                            ApplicationProvider.getApplicationContext().getCacheDir());
                    CountDownLatch done = new CountDownLatch(1);
                    AtomicReference<CaptureResult> result = new AtomicReference<>();
                    CameraView.OnCaptureResultListener listener = r -> {
                        result.set(r);
                        done.countDown();
                    };
                    changeThen(camera, detections, delay,
                            () -> camera.takePicture(file, listener));
                    assertTrue(describe(detections, delay) + ": the picture never finished",
                            done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                    Log.i(TAG, backend + " picture " + describe(detections, delay) + ": "
                            + result.get());
                    assertTrue(describe(detections, delay) + ": " + result.get(),
                            result.get() instanceof CaptureResult.Success);
                    file.delete();
                    Thread.sleep(SETTLE_MILLIS);
                }
            }
        }
    }

    /** A recording started as detections come on, and as they go off, records. */
    @Test
    public void aRecordingStartedAsDetectionsChangeRecords() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario = open()) {
            CameraView camera = cameraOf(scenario);
            for (long delay : DELAYS) {
                for (int detections : new int[] {DETECTIONS, 0}) {
                    File file = File.createTempFile("detections", ".mp4",
                            ApplicationProvider.getApplicationContext().getCacheDir());
                    CountDownLatch done = new CountDownLatch(1);
                    AtomicReference<CaptureResult> result = new AtomicReference<>();
                    CameraView.OnCaptureResultListener listener = r -> {
                        result.set(r);
                        done.countDown();
                    };
                    changeThen(camera, detections, delay,
                            () -> camera.startRecording(file, listener));
                    Thread.sleep(RECORD_MILLIS);
                    onMain(camera::stopRecording);
                    assertTrue(describe(detections, delay) + ": the recording never finished",
                            done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                    Log.i(TAG, backend + " recording " + describe(detections, delay) + ": "
                            + result.get());
                    assertTrue(describe(detections, delay) + ": " + result.get(),
                            result.get() instanceof CaptureResult.Success);
                    file.delete();
                    Thread.sleep(SETTLE_MILLIS);
                }
            }
        }
    }

    /** Turns detections to {@code detections}, then asks for the capture {@code delay} ms on. */
    private static void changeThen(@NonNull CameraView camera, int detections, long delay,
            @NonNull Runnable capture) throws InterruptedException {
        if (delay == 0) {
            onMain(() -> {
                camera.setDetections(detections);
                capture.run();
            });
            return;
        }
        onMain(() -> camera.setDetections(detections));
        long until = SystemClock.uptimeMillis() + delay;
        while (SystemClock.uptimeMillis() < until) {
            Thread.sleep(1);
        }
        onMain(capture);
    }

    @NonNull
    private static String describe(int detections, long delay) {
        return (detections == 0 ? "off" : "on") + " +" + delay + " ms";
    }

    /** Launches the camera and waits for it to open. */
    @NonNull
    private ActivityScenario<CameraTestActivity> open() throws InterruptedException {
        ActivityScenario<CameraTestActivity> scenario =
                ActivityScenario.launch(CameraTestActivity.class);
        CameraView camera = cameraOf(scenario);
        CountDownLatch opened = new CountDownLatch(1);
        onMain(() -> {
            DeviceState.turnTheFlashOff(camera);
            // Pictures are taken without a click, as on a shared test phone they must be.
            camera.setShutterSoundEnabled(false);
            camera.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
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
        assertTrue("the camera never opened on " + backend + " "
                        + DeviceState.whyTheCameraMightNotOpen(),
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        return scenario;
    }

    @NonNull
    private static CameraView cameraOf(@NonNull ActivityScenario<CameraTestActivity> scenario) {
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> held.set(activity.getCameraView()));
        assertNotNull(held.get());
        return held.get();
    }
}
