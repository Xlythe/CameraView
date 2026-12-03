package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.PalmDetector;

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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The palm detector on a real camera, with MediaPipe's real gesture model: the model loads,
 * reads the camera's frames on each backend fast enough for a timer, and reports nothing while
 * no hand is held up.
 *
 * <p>The model is not in the repository. Push Google's {@code gesture_recognizer.task} to this
 * test app's external files directory first; without it every test here is skipped. The camera
 * an emulator shows has no hand in it, so a palm being reported is not proven here.</p>
 */
@RunWith(Parameterized.class)
public final class PalmDetectorDeviceTest {
    /** Both backends that hand out frames. */
    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X);
    }

    /** The backend under test. */
    @Parameterized.Parameter
    public CameraView.Backend backend;

    /** The log tag, for what this measures. */
    private static final String TAG = "PalmDetectorDevice";
    /** How long a camera is given to open. */
    private static final long TIMEOUT_SECONDS = 30;
    /** How long the detector watches a scene with no hand in it. */
    private static final long WATCH_MILLIS = 20_000;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void useTheBackendUnderTest() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeYuvBuffersWork();
        Assume.assumeTrue("MediaPipe needs API 24 and tasks-vision", PalmDetector.isAvailable());
        Assume.assumeTrue("push gesture_recognizer.task to " + model(), model().isFile());
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /**
     * The real model reads the camera's frames, at a rate logged for the record, and with no hand
     * in the scene it reports no palm.
     */
    @Test
    public void theRealModelWatchesTheCameraWithoutFalseAlarms() throws Exception {
        AtomicInteger palms = new AtomicInteger();
        AtomicInteger frames = new AtomicInteger();
        PalmDetector detector = new PalmDetector(ApplicationProvider.getApplicationContext(),
                model(), palms::incrementAndGet);
        // Counts the frames the detector is handed, without changing what it does with them.
        FrameStream.Analyzer counted = frame -> {
            detector.onFrame(frame);
            frames.incrementAndGet();
        };
        long watched;
        try {
            long start = SystemClock.elapsedRealtime();
            withOpenCamera((scenario, camera) -> {
                AtomicBoolean started = new AtomicBoolean();
                scenario.onActivity(activity -> started.set(activity.getCameraView()
                        .startFrameAnalysis(counted,
                                new FrameStream.Params().setMaxSize(new Size(640, 480)))));
                assertTrue("frame analysis would not start", started.get());
                Thread.sleep(WATCH_MILLIS);
                scenario.onActivity(activity -> activity.getCameraView().stopFrameAnalysis());
            });
            watched = SystemClock.elapsedRealtime() - start;
        } finally {
            detector.close();
        }
        Log.i(TAG, String.format(Locale.US, "%s: %d frames in %d ms (%.1f a second), %d palms",
                backend, frames.get(), WATCH_MILLIS, frames.get() * 1000f / WATCH_MILLIS,
                palms.get()));
        assertTrue("the model read only " + frames.get() + " frames in " + watched + " ms",
                frames.get() >= 10);
        assertEquals("no hand was held up", 0, palms.get());
    }

    /** Where the model is pushed: the test app's external files, which it reads unasked. */
    @NonNull
    private static File model() {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(null);
        return new File(directory == null ? context.getFilesDir() : directory,
                "gesture_recognizer.task");
    }

    /** What a test does with the camera once it is open. */
    private interface CameraAction {
        void run(@NonNull ActivityScenario<CameraTestActivity> scenario,
                @NonNull CameraView camera) throws Exception;
    }

    /** Opens the camera and runs the action. */
    private void withOpenCamera(@NonNull CameraAction action) throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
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
                if (camera.isOpen()) opened.countDown();
                else camera.open();
            });
            assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                    opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            CameraView camera = held.get();
            assertNotNull(camera);
            DeviceState.turnTheFlashOff(camera);
            try {
                action.run(scenario, camera);
            } finally {
                scenario.onActivity(activity -> {
                    CameraView view = activity.getCameraView();
                    view.stopFrameAnalysis();
                    view.close();
                });
            }
        }
    }
}
