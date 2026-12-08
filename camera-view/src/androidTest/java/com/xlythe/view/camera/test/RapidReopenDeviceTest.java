package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.content.pm.PackageManager;
import android.graphics.BitmapFactory;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResult;
import com.xlythe.view.camera.HdrDeviceEvidence;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The camera closed and opened again in quick succession, on every backend: by the app calling
 * {@code close()} and {@code open()} back to back, 50 ms apart and 300 ms apart, and by the user
 * leaving the app and coming straight back.
 *
 * <p>Each run is close, open, close, open, and once the last open has landed the camera must
 * work: preview frames arrive, a picture is saved, and a 2 s recording is written with its sound.
 * After the last run the camera is closed for good, and the camera service must show no client of
 * this process. No capture may fail along the way.</p>
 *
 * <p>Three runs a test by default; {@code -e reopenCycles 20} runs twenty. {@code -e reopenSound
 * false} is for a phone that has to stay quiet: the microphone permission isn't granted, so CameraX
 * records the picture alone, and Camera2 and LEGACY, which record only with the microphone (#529),
 * make no recording.</p>
 */
@RunWith(Parameterized.class)
public final class RapidReopenDeviceTest {
    /** The logcat tag each run is logged under. */
    private static final String TAG = "RapidReopen";

    /** How long to wait for the camera to open, frames to arrive, or a capture to finish. */
    private static final long TIMEOUT_MILLIS = 30_000;

    /** How many preview frames, as histograms, show the preview is running. */
    private static final int PREVIEW_FRAMES = 2;

    /**
     * How long each recording runs once the recorder starts writing its file. The emulator's
     * camera can take a couple of seconds to stream to a recording's session, and a recording
     * stopped before then has nothing in it, which says nothing about reopening.
     */
    private static final long RECORDING_MILLIS = 2_000;

    /** How long a recording is given to start writing its file. */
    private static final long RECORDING_START_MILLIS = 10_000;

    /** What the library logs when the camera fails. */
    private static final String CAMERA_ERROR_LINE = "Camera operation failed";

    /** How long a closed camera is given to leave the camera service's list of clients. */
    private static final long RELEASE_MILLIS = 5_000;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    /** The camera, and the microphone unless the run is quiet. */
    @Rule
    public final GrantPermissionRule permissions = withSound()
            ? GrantPermissionRule.grant(Manifest.permission.CAMERA,
                    Manifest.permission.RECORD_AUDIO)
            : GrantPermissionRule.grant(Manifest.permission.CAMERA);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend backend;

    /** Every failure heard during the test, as "what: how", from any thread. */
    private final List<String> failures = new CopyOnWriteArrayList<>();

    /** When the test started, in epoch milliseconds, to read the log from. */
    private long startedAt;

    public RapidReopenDeviceTest(@NonNull CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeTheBackendCanRecord(backend);
        if (!withSound()) {
            assertEquals("a quiet run must not hold the microphone permission",
                    PackageManager.PERMISSION_DENIED,
                    ContextCompat.checkSelfPermission(ApplicationProvider.getApplicationContext(),
                            Manifest.permission.RECORD_AUDIO));
        }
        CameraView.setDefaultBackend(backend);
        startedAt = System.currentTimeMillis();
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** close(), open(), close(), open(), with nothing between them. */
    @Test
    public void closeAndOpenBackToBack() throws Exception {
        reopenByCalls(0);
    }

    /** close(), open(), close(), open(), 50 ms apart. */
    @Test
    public void closeAndOpenFiftyMillisecondsApart() throws Exception {
        reopenByCalls(50);
    }

    /** close(), open(), close(), open(), 300 ms apart. */
    @Test
    public void closeAndOpenThreeHundredMillisecondsApart() throws Exception {
        reopenByCalls(300);
    }

    /**
     * The user leaves the app and comes straight back, twice a run, the way a quick app switch
     * stops and restarts the activity. The activity closes the camera when it stops, and opens it
     * when it starts, as an app does.
     */
    @Test
    public void leaveAndComeBackQuickly() throws Exception {
        Application application = ApplicationProvider.getApplicationContext();
        Application.ActivityLifecycleCallbacks opener = new OpenOnStart();
        application.registerActivityLifecycleCallbacks(opener);
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = setUp(scenario);
            for (int run = 1; run <= cycles(); run++) {
                String what = String.format(Locale.US, "%s app switch %d of %d", backend, run,
                        cycles());
                scenario.moveToState(Lifecycle.State.CREATED);
                scenario.moveToState(Lifecycle.State.RESUMED);
                scenario.moveToState(Lifecycle.State.CREATED);
                scenario.moveToState(Lifecycle.State.RESUMED);
                checkItWorks(camera, what);
            }
            closeForGood(camera);
        } finally {
            application.unregisterActivityLifecycleCallbacks(opener);
        }
        assertNothingFailed();
    }

    /** Runs close, open, close, open on the main thread, the given time apart, and checks each. */
    private void reopenByCalls(long gapMillis) throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = setUp(scenario);
            for (int run = 1; run <= cycles(); run++) {
                String what = String.format(Locale.US, "%s, %d ms apart, run %d of %d", backend,
                        gapMillis, run, cycles());
                if (gapMillis == 0) {
                    DeviceState.onMain(() -> {
                        camera.close();
                        camera.open();
                        camera.close();
                        camera.open();
                    });
                } else {
                    DeviceState.onMain(camera::close);
                    SystemClock.sleep(gapMillis);
                    DeviceState.onMain(camera::open);
                    SystemClock.sleep(gapMillis);
                    DeviceState.onMain(camera::close);
                    SystemClock.sleep(gapMillis);
                    DeviceState.onMain(camera::open);
                }
                checkItWorks(camera, what);
            }
            closeForGood(camera);
        }
        assertNothingFailed();
    }

    /**
     * No capture failed, and the camera never failed: a camera error reaches an app only as the
     * failure of a capture asked for while it lasts, so the library's log is read for it too.
     */
    private void assertNothingFailed() throws Exception {
        long errorAt = DeviceState.lastLibraryLogSince(CAMERA_ERROR_LINE, startedAt);
        if (errorAt != 0) {
            failures.add(backend + ": the camera failed, at " + errorAt);
        }
        assertTrue(String.join("; ", failures), failures.isEmpty());
    }

    /** Opens the camera quietly and listens for failed captures; returns its view. */
    @NonNull
    private CameraView setUp(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws Exception {
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> held.set(activity.getCameraView()));
        CameraView camera = held.get();
        DeviceState.turnTheFlashOff(camera);
        FailureWatch watch = new FailureWatch();
        DeviceState.onMain(() -> {
            camera.setOnImageCapturedListener(watch);
            camera.setOnVideoCapturedListener(watch);
            camera.setShutterSoundEnabled(false);
            camera.setImageConfirmationEnabled(false);
            camera.setVideoConfirmationEnabled(false);
            if (!camera.isOpen()) {
                camera.open();
            }
        });
        awaitOpen(camera, backend + " at the start");
        return camera;
    }

    /**
     * Once the last open lands: preview frames arrive, a picture is saved, and a 2 s recording is
     * written, with its sound unless the run is quiet.
     */
    private void checkItWorks(@NonNull CameraView camera, @NonNull String what) throws Exception {
        long started = SystemClock.elapsedRealtime();
        awaitOpen(camera, what);
        awaitPreviewFrames(camera, what);
        takePicture(camera, what);
        record(camera, what);
        Log.i(TAG, what + ": worked " + (SystemClock.elapsedRealtime() - started)
                + " ms after the last open");
    }

    private void awaitOpen(@NonNull CameraView camera, @NonNull String what) {
        long deadline = SystemClock.elapsedRealtime() + TIMEOUT_MILLIS;
        while (!DeviceState.onMain(camera::isOpen)) {
            assertTrue(what + ": the camera did not open "
                    + DeviceState.whyTheCameraMightNotOpen(),
                    SystemClock.elapsedRealtime() < deadline);
            SystemClock.sleep(20);
        }
    }

    /** Waits for the preview's histogram, which is only made from frames the camera sends. */
    private void awaitPreviewFrames(@NonNull CameraView camera, @NonNull String what)
            throws InterruptedException {
        CountDownLatch frames = new CountDownLatch(PREVIEW_FRAMES);
        DeviceState.onMain(() -> camera.setOnHistogramListener(histogram -> frames.countDown()));
        try {
            assertTrue(what + ": no preview frames arrived",
                    frames.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
        } finally {
            DeviceState.onMain(() -> camera.setOnHistogramListener(null));
        }
    }

    private void takePicture(@NonNull CameraView camera, @NonNull String what) throws Exception {
        File file = File.createTempFile("reopen", ".jpg",
                ApplicationProvider.getApplicationContext().getCacheDir());
        Result result = new Result();
        // Checked before every picture, so a reopen that loses the flash setting can't fire it.
        assertEquals(what + ": the flash after reopening", CameraView.Flash.OFF,
                DeviceState.onMain(camera::getFlash));
        DeviceState.onMain(() -> camera.takePicture(file, result));
        try {
            if (!result.succeeded(what + ": the picture")) {
                return;
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            assertTrue(what + ": the picture does not decode",
                    bounds.outWidth > 0 && bounds.outHeight > 0);
        } finally {
            assertTrue(file.delete() || !file.exists());
        }
    }

    /**
     * Records until 2 s after the recorder starts writing the file, then reads the file back.
     * CameraX writes nothing until frames arrive, and MediaRecorder writes its header once it
     * starts.
     */
    private void record(@NonNull CameraView camera, @NonNull String what) throws Exception {
        if (!withSound() && backend != CameraView.Backend.CAMERA_X) {
            // Asking anyway is refused, and fails the camera too (#529).
            Log.i(TAG, what + ": no recording, as a quiet run has no microphone");
            return;
        }
        File file = File.createTempFile("reopen", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        assertTrue(file.delete());
        Result result = new Result();
        DeviceState.onMain(() -> camera.startRecording(file, result));
        long deadline = SystemClock.elapsedRealtime() + RECORDING_START_MILLIS;
        while (file.length() == 0 && !result.isFinished()
                && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(20);
        }
        SystemClock.sleep(RECORDING_MILLIS);
        DeviceState.onMain(() -> {
            if (camera.isRecording()) {
                camera.stopRecording();
            }
        });
        try {
            if (!result.succeeded(what + ": the recording")) {
                return;
            }
            int[] samples = samples(file);
            Log.i(TAG, what + ": recorded " + samples[0] + " frames and " + samples[1]
                    + " sound samples");
            assertTrue(what + ": the recording has " + samples[0] + " frames", samples[0] >= 2);
            if (withSound()) {
                assertTrue(what + ": the recording has no sound", samples[1] > 0);
            }
        } finally {
            assertTrue(file.delete() || !file.exists());
        }
    }

    /**
     * Closes the camera for the last time, and waits for the camera service to list no client of
     * this process.
     */
    private void closeForGood(@NonNull CameraView camera) throws Exception {
        DeviceState.onMain(camera::close);
        long deadline = SystemClock.elapsedRealtime() + RELEASE_MILLIS;
        String clients = cameraClientsOfThisProcess();
        while (!clients.isEmpty() && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(100);
            clients = cameraClientsOfThisProcess();
        }
        assertTrue(backend + ": the camera service still lists this process after the last"
                + " close: " + clients, clients.isEmpty());
    }

    /**
     * The camera service's active clients that belong to this process, from {@code dumpsys
     * media.camera}, or an empty string for none.
     */
    @NonNull
    private static String cameraClientsOfThisProcess() throws Exception {
        String dump = HdrDeviceEvidence.shell("dumpsys media.camera");
        assertTrue("dumpsys media.camera lists no camera clients: " + dump,
                dump.contains("Active Camera Clients:"));
        String pid = "PID: " + Process.myPid() + ",";
        StringBuilder ours = new StringBuilder();
        boolean inClients = false;
        for (String line : dump.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("Active Camera Clients:")) {
                inClients = true;
            } else if (inClients && trimmed.startsWith("]")) {
                break;
            } else if (inClients && trimmed.contains(pid)) {
                ours.append(trimmed);
            }
        }
        return ours.toString();
    }

    /** The recording's frames and sound samples. */
    @NonNull
    private static int[] samples(@NonNull File file) throws Exception {
        int[] counts = new int[2];
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            ByteBuffer buffer = ByteBuffer.allocate(4 * 1024 * 1024);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                int slot = mime == null ? -1 : mime.startsWith("video/") ? 0
                        : mime.startsWith("audio/") ? 1 : -1;
                if (slot < 0) {
                    continue;
                }
                extractor.selectTrack(i);
                while (extractor.readSampleData(buffer, 0) >= 0) {
                    counts[slot]++;
                    extractor.advance();
                }
                extractor.unselectTrack(i);
            }
        } finally {
            extractor.release();
        }
        return counts;
    }

    private static int cycles() {
        return Integer.parseInt(InstrumentationRegistry.getArguments()
                .getString("reopenCycles", "3"));
    }

    /** Whether recordings are made with the microphone; false for a phone that stays quiet. */
    private static boolean withSound() {
        return !"false".equals(InstrumentationRegistry.getArguments().getString("reopenSound"));
    }

    /** Opens the test activity's camera whenever the activity starts, as an app does. */
    private static final class OpenOnStart implements Application.ActivityLifecycleCallbacks {
        @MainThread
        @Override public void onActivityStarted(@NonNull Activity activity) {
            if (activity instanceof CameraTestActivity) {
                ((CameraTestActivity) activity).getCameraView().open();
            }
        }

        @Override public void onActivityCreated(@NonNull Activity activity,
                @Nullable Bundle savedInstanceState) {}

        @Override public void onActivityResumed(@NonNull Activity activity) {}

        @Override public void onActivityPaused(@NonNull Activity activity) {}

        @Override public void onActivityStopped(@NonNull Activity activity) {}

        @Override public void onActivitySaveInstanceState(@NonNull Activity activity,
                @NonNull Bundle outState) {}

        @Override public void onActivityDestroyed(@NonNull Activity activity) {}
    }

    /** Hears how one capture turned out. */
    private final class Result implements CameraView.OnCaptureResultListener {
        /** Counted down once the capture reports, either way. */
        private final CountDownLatch finished = new CountDownLatch(1);
        /** What the capture reported, once it has. */
        private final AtomicReference<CaptureResult> result = new AtomicReference<>();

        @MainThread
        @Override
        public void onCaptureResult(@NonNull CaptureResult captured) {
            if (!result.compareAndSet(null, captured)) {
                failures.add(backend + ": a capture reported twice, the second time " + captured);
            }
            finished.countDown();
        }

        boolean isFinished() {
            return finished.getCount() == 0;
        }

        /** Waits for the capture; a failure is noted, and false returned. */
        boolean succeeded(@NonNull String what) throws InterruptedException {
            assertTrue(what + " never reported",
                    finished.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
            if (result.get() instanceof CaptureResult.Failure) {
                failures.add(what + " failed: "
                        + ((CaptureResult.Failure) result.get()).getError());
                return false;
            }
            return true;
        }
    }

    /**
     * Notes every failure the view reports to an app's capture listeners, the error callback an
     * app hears.
     */
    private final class FailureWatch implements CameraView.OnImageCapturedListener,
            CameraView.OnVideoCapturedListener {
        @Override
        public void onImageConfirmation() {}

        @Override
        public void onVideoConfirmation() {}

        @MainThread
        @SuppressWarnings("deprecation")
        @Override
        public void onFailure() {
            failures.add(backend + ": a capture listener heard onFailure()");
        }
    }
}
