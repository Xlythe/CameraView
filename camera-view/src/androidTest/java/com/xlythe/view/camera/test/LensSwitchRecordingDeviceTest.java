package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.pm.ActivityInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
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
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A lens switch asked for during a recording, through the real pipeline. Where the view says it
 * can, the recording carries on into the same file on the other camera; elsewhere the switch
 * waits for the recording to be reported. Each is then put through a reopen, the app going to
 * the background, and a turn of the screen.
 *
 * <p>The recordings are read back with the platform's demuxer and deleted: nothing they show is
 * kept.</p>
 */
@RunWith(Parameterized.class)
public final class LensSwitchRecordingDeviceTest {
    private static final String TAG = "LensSwitchRecording";

    /** Long enough for a camera to open, converge and deliver, or to switch lens. */
    private static final long TIMEOUT_SECONDS = 30;

    /** How long each camera records for. */
    private static final long RECORD_MILLIS = 2_500;

    /**
     * The longest gap allowed between two frames of a recording carried through a switch on a
     * phone, in microseconds: the time the other camera takes to open and stream, which CameraX
     * took 0.8 to 0.9 s for on a Galaxy S25 Ultra.
     */
    private static final long MAX_SWITCH_GAP_US = 2_500_000;

    /**
     * The same on an emulator, whose emulated cameras open slowly: CameraX's switch left gaps of
     * 3.2 and 3.3 s on the API 37 emulator. A file with no frames after the switch fails the
     * length check whatever the gap.
     */
    private static final long MAX_EMULATOR_SWITCH_GAP_US = 5_000_000;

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

    /** The backend under test. */
    private final CameraView.Backend mBackend;

    /** The recordings this test made, deleted after it. */
    private final List<File> mFiles = new ArrayList<>();

    public LensSwitchRecordingDeviceTest(@NonNull CameraView.Backend backend) {
        mBackend = backend;
    }

    @Before
    public void setUp() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeTheBackendCanRecord(mBackend);
        CameraView.setDefaultBackend(mBackend);
    }

    @After
    public void tearDown() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        for (File file : mFiles) {
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Unable to delete " + file);
            }
        }
        mFiles.clear();
    }

    /**
     * A switch during a recording either carries it on into one file that plays through on the
     * other camera, or waits for it and then switches. Closed and opened again, the camera stays
     * on the lens switched to, and records there.
     */
    @Test
    public void aSwitchDuringARecordingAndAReopen() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            Session session = open(scenario);
            boolean live = switchDuringARecording(session);
            File saved = stop(session);
            assertPlays(saved, live);
            awaitLens(session.camera, CameraView.LensFacing.FRONT);

            onMain(session.camera::close);
            session.reopen();
            assertEquals(CameraView.LensFacing.FRONT, onMain(session.camera::getLensFacing));
            startRecording(session);
            SystemClock.sleep(RECORD_MILLIS);
            assertPlays(stop(session), false);
            onMain(session.camera::close);
        }
    }

    /**
     * The app going to the background during a recording reports the recording. A switch that
     * waited for it is dropped with the camera, and one that carried it on stays; either way the
     * camera opens again on its return.
     */
    @Test
    public void theAppGoesToTheBackgroundAfterASwitch() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            Session session = open(scenario);
            boolean live = switchDuringARecording(session);

            scenario.moveToState(Lifecycle.State.CREATED);
            assertTrue(mBackend + " never reported the recording on going to the background",
                    session.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            File saved = session.saved.get();
            if (saved != null) {
                Log.i(TAG, mBackend + " kept the recording cut short by the background: "
                        + Tracks.of(saved));
            }

            scenario.moveToState(Lifecycle.State.RESUMED);
            session.reopen();
            assertEquals(live ? CameraView.LensFacing.FRONT : CameraView.LensFacing.BACK,
                    onMain(session.camera::getLensFacing));
            onMain(session.camera::close);
        }
    }

    /**
     * A turn of the screen during a recording that has switched lens, or that has a switch
     * waiting, leaves the recording running and the switch as it was; the file plays.
     */
    @Test
    public void theScreenTurnsAfterASwitch() throws Exception {
        try (ActivityScenario<TurnInPlaceCameraTestActivity> scenario =
                     ActivityScenario.launch(TurnInPlaceCameraTestActivity.class)) {
            Session session = open(scenario);
            boolean live = switchDuringARecording(session);

            scenario.onActivity(activity -> activity.setRequestedOrientation(
                    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE));
            SystemClock.sleep(RECORD_MILLIS);
            assertTrue(mBackend + " stopped recording as the screen turned",
                    onMain(session.camera::isRecording));
            assertEquals(live ? CameraView.LensFacing.FRONT : CameraView.LensFacing.BACK,
                    onMain(session.camera::getLensFacing));

            assertPlays(stop(session), live);
            awaitLens(session.camera, CameraView.LensFacing.FRONT);
            scenario.onActivity(activity -> activity.setRequestedOrientation(
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED));
            onMain(session.camera::close);
        }
    }

    /**
     * Records on the back camera, and toggles part way through. Returns whether the view said
     * it could carry the recording through the switch, having checked that it did as it said.
     */
    private boolean switchDuringARecording(@NonNull Session session) throws Exception {
        onMain(() -> session.camera.setLensFacing(CameraView.LensFacing.BACK));
        awaitLens(session.camera, CameraView.LensFacing.BACK);
        Assume.assumeTrue("this device has no front camera",
                onMain(() -> session.camera.hasCamera(CameraView.LensFacing.FRONT)));
        boolean promised = onMain(session.camera::isLensSwitchWhileRecordingSupported);
        startRecording(session);
        // CameraX can carry a recording only once its recorder has said it started.
        boolean live = promised && waitFor(session.camera::isLensSwitchWhileRecordingSupported);
        Log.i(TAG, mBackend + " promised a live switch " + promised + ", during the recording "
                + live);
        SystemClock.sleep(RECORD_MILLIS);

        onMain(session.camera::toggleCamera);
        if (live) {
            awaitLens(session.camera, CameraView.LensFacing.FRONT);
        } else {
            SystemClock.sleep(500);
            assertEquals(mBackend + " switched lens without carrying the recording",
                    CameraView.LensFacing.BACK, onMain(session.camera::getLensFacing));
        }
        assertTrue(mBackend + " stopped recording for the switch",
                onMain(session.camera::isRecording));
        SystemClock.sleep(RECORD_MILLIS);
        assertTrue(onMain(session.camera::isRecording));
        return live;
    }

    /** Launches the camera and waits for it to open. */
    @NonNull
    private <A extends CameraTestActivity> Session open(@NonNull ActivityScenario<A> scenario)
            throws Exception {
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> held.set(activity.getCameraView()));
        Session session = new Session(held.get());
        session.reopen();
        return session;
    }

    /** Starts a recording into a new file, and waits for its first bytes. */
    private void startRecording(@NonNull Session session) throws Exception {
        File file = File.createTempFile("switched", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        mFiles.add(file);
        session.reset();
        onMain(() -> session.camera.startRecording(file));
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (file.length() == 0 && SystemClock.uptimeMillis() < deadline) {
            assertTrue(mBackend + " stopped recording before writing anything",
                    onMain(session.camera::isRecording));
            Thread.sleep(50);
        }
        assertTrue(mBackend + " never wrote the recording", file.length() > 0);
    }

    /** Stops the recording and returns the file it reported. */
    @NonNull
    private File stop(@NonNull Session session) throws Exception {
        onMain(session.camera::stopRecording);
        assertTrue(mBackend + " never reported the recording",
                session.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        File saved = session.saved.get();
        assertNotNull(mBackend + " reported a failure for the recording", saved);
        return saved;
    }

    /**
     * Checks that a recording plays: frames from start to end, with no gap longer than a switch
     * takes where it was carried through one.
     */
    private void assertPlays(@NonNull File file, boolean switched) throws Exception {
        Tracks tracks = Tracks.of(file);
        Log.i(TAG, String.format(Locale.US, "%s%s: %s", mBackend,
                switched ? " carried through a switch" : "", tracks));
        assertTrue(mBackend + " recorded no frames", tracks.video.size() > 10);
        long gap = tracks.largestGap();
        long maxGap = DeviceState.isEmulator() ? MAX_EMULATOR_SWITCH_GAP_US : MAX_SWITCH_GAP_US;
        assertTrue(mBackend + " left a " + gap + " us gap: " + tracks, gap <= maxGap);
        if (switched) {
            // Both cameras' stretches are in the one file.
            long durationMillis = tracks.end() / 1000;
            assertTrue(mBackend + " is " + durationMillis + " ms long after recording "
                    + 2 * RECORD_MILLIS + " ms on each side of the switch",
                    durationMillis > 2 * RECORD_MILLIS);
        }
    }

    /** Waits for the camera to be on the lens given. */
    private void awaitLens(@NonNull CameraView camera, @NonNull CameraView.LensFacing lens) {
        assertTrue(mBackend + " never went to " + lens,
                waitFor(() -> camera.isOpen() && camera.getLensFacing() == lens));
    }

    /** Waits, up to the timeout, for the condition to hold on the main thread. */
    private static boolean waitFor(@NonNull Callable<Boolean> condition) {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (SystemClock.uptimeMillis() < deadline) {
            if (onMain(condition)) {
                return true;
            }
            SystemClock.sleep(50);
        }
        return false;
    }

    /** A camera on screen, and what it has reported of the latest recording. */
    private final class Session {
        /** The camera on screen. */
        final CameraView camera;
        /** Counted down once the latest recording has reported, either way. */
        CountDownLatch finished = new CountDownLatch(1);
        /** The file the latest recording reported, or null for a failure. */
        final AtomicReference<File> saved = new AtomicReference<>();

        Session(@NonNull CameraView camera) {
            this.camera = camera;
        }

        /** Forgets the last recording's report, for a new one. */
        void reset() {
            finished = new CountDownLatch(1);
            saved.set(null);
        }

        /** Listens, and opens the camera if it is not open. */
        void reopen() {
            onMain(() -> {
                // The flash would light the room for every recording.
                DeviceState.turnTheFlashOff(camera);
                // A recording's start and stop tones, where the law does not require them.
                camera.setShutterSoundEnabled(false);
                camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                    @Override public void onVideoConfirmation() {}

                    @Override public void onVideoCaptured(File file) {
                        saved.set(file);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                });
                if (!camera.isOpen()) {
                    camera.open();
                }
            });
            assertTrue(mBackend + " never opened: " + DeviceState.whyTheCameraMightNotOpen(),
                    waitFor(camera::isOpen));
        }
    }

    /** The presentation times of a file's frames, in microseconds. */
    private static final class Tracks {
        /** Each frame's time, in order. */
        final List<Long> video = new ArrayList<>();

        @NonNull
        static Tracks of(@NonNull File file) throws Exception {
            Tracks tracks = new Tracks();
            MediaExtractor extractor = new MediaExtractor();
            try {
                extractor.setDataSource(file.getAbsolutePath());
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("video/")) {
                        extractor.selectTrack(i);
                        while (extractor.getSampleTime() >= 0) {
                            tracks.video.add(extractor.getSampleTime());
                            extractor.advance();
                        }
                        break;
                    }
                }
            } finally {
                extractor.release();
            }
            Collections.sort(tracks.video);
            return tracks;
        }

        /** The longest time between two frames. */
        long largestGap() {
            long gap = 0;
            for (int i = 1; i < video.size(); i++) {
                gap = Math.max(gap, video.get(i) - video.get(i - 1));
            }
            return gap;
        }

        /** The last frame's time. */
        long end() {
            return video.isEmpty() ? 0 : video.get(video.size() - 1);
        }

        @NonNull
        @Override
        public String toString() {
            return String.format(Locale.US, "%d frames over %d ms, largest gap %d ms",
                    video.size(), end() / 1000, largestGap() / 1000);
        }
    }
}
