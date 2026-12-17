package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.graphics.Bitmap;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.Lifecycle;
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
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A slow-motion recording plays back as many times slower than it was taken as its frame rate is
 * over thirty, without sound, on every backend whose camera records one - read back out of the
 * file rather than taken on trust - and a camera that cannot says so and refuses.
 *
 * <p>Each recording runs for a fixed time on the wall clock and the file is set against it: its
 * duration against the wall time times the slowdown, its frames stamped a thirtieth of a second
 * apart, and as many of them as the camera takes at its rate in that time. Startup is not instant,
 * so a file may come out somewhat short; what it may not do is come out near the wall time, which
 * is what a recording at the normal rate would do.</p>
 */
@RunWith(Parameterized.class)
public final class SlowMotionDeviceTest {
    private static final String TAG = "SlowMotionDeviceTest";

    /** The directory under the package's external files that recordings are kept in. */
    private static final String KEPT = "slowmo";

    /** How many recordings this run has kept, which numbers their names. */
    private static int sKept;

    /** Long enough for a camera to open, converge and deliver. */
    private static final long TIMEOUT_SECONDS = 30;

    /** How long each slow-motion recording runs on the wall clock. */
    private static final long RECORD_MILLIS = 3_000;

    /** How long a recording runs before the lifecycle event under test arrives. */
    private static final long BEFORE_EVENT_MILLIS = 2_000;

    /** The maximum duration the limit case sets, which is that much video. */
    private static final long MAX_DURATION_MILLIS = 4_000;

    /**
     * How long the normal recording after each case runs, which has to outlast CameraX taking
     * three seconds to start one on the emulator.
     */
    private static final long NORMAL_RECORDING_MILLIS = 5_000;

    /**
     * How many times faster the recording after each case plays where the microphone isn't
     * granted: a time-lapse, which needs no sound.
     */
    private static final int SILENT_TIME_LAPSE_SPEED = 2;

    /** How soon after starting a recording the early-stop case stops it. */
    private static final long STOP_EARLY_MILLIS = 300;

    /**
     * Further moments the early-stop case stops a recording at, as the camera builds its session,
     * starts it, and runs it, which vary between runs: stopped once the S25 Ultra's session was
     * built but before its first batch came back, a slow-motion encoder let go of too soon left
     * the camera refusing every session after.
     */
    private static final long[] STOP_LATER_MILLIS = {450, 600};

    /** The frame rate a slow-motion file plays back at. */
    private static final int PLAYBACK_FRAME_RATE = 30;

    /** The least of the expected length a file may have, since recording starts late. */
    private static final double SHORTEST = 0.6;

    /** The most of the expected length a file may have. */
    private static final double LONGEST = 1.25;

    /** How far a frame may be from one interval after the last and still count as on time. */
    private static final double INTERVAL_TOLERANCE = 0.2;

    /** The share of frames that have to be on time. */
    private static final double ON_TIME_SHARE = 0.9;

    /** The grid the frames are compared at, coarse enough that two captures of a scene agree. */
    private static final int GRID = 16;

    /** How much better the closer of the two must correlate before the scene decides anything. */
    private static final double DECISIVE_MARGIN = 0.15;

    /** How well the closer of the two must correlate before they count as the same scene. */
    private static final double SAME_SCENE = 0.5;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    /**
     * The camera's permission, and the microphone's unless the run is told
     * {@code -e microphone false}, for a phone the camera alone is granted on. The recording made
     * after each case is then a time-lapse, which records no sound.
     */
    @Rule
    public final GrantPermissionRule permissions = withTheMicrophone()
            ? GrantPermissionRule.grant(Manifest.permission.CAMERA,
                    Manifest.permission.RECORD_AUDIO)
            : GrantPermissionRule.grant(Manifest.permission.CAMERA);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    public SlowMotionDeviceTest(CameraView.Backend backend) {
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

    /**
     * What each camera says it records slow motion at: nothing on the old API, nothing from a front
     * camera, and from a back camera rates past twice the playback rate, slowest first.
     */
    @Test
    public void eachCameraSaysWhatItRecords() throws Exception {
        List<Integer> back = supportedRates(CameraView.LensFacing.BACK);
        List<Integer> front = supportedRates(CameraView.LensFacing.FRONT);
        Log.i(TAG, backend + " records slow motion at " + back + " from the back camera and "
                + front + " from the front");

        assertTrue("a front camera's recording could not be mirrored like its preview",
                front.isEmpty());
        if (backend == CameraView.Backend.LEGACY) {
            assertTrue("the old API has no high-speed session", back.isEmpty());
        }
        List<Integer> sorted = new ArrayList<>(back);
        Collections.sort(sorted);
        assertEquals("slowest first", sorted, back);
        for (int rate : back) {
            assertTrue(rate + " is not slow motion", rate > 2 * PLAYBACK_FRAME_RATE);
        }
    }

    /** A rate the camera does not take fails the recording rather than recording it normally. */
    @Test
    public void anUnsupportedRateFailsTheRecording() throws Exception {
        Plan plan = new Plan();
        plan.frameRate = 10_000;
        plan.recordMillis = STOP_EARLY_MILLIS;
        Recording recording = record(plan);

        assertTrue(backend + " recorded at a rate no camera takes", recording.failed);
        assertTrue("the camera recorded nothing afterwards", recording.recordedAfterwards);
    }

    /** Each rate the back camera offers plays back that much slower, without sound. */
    @Test
    public void eachRatePlaysBackSlower() throws Exception {
        List<Integer> rates = supportedRates(CameraView.LensFacing.BACK);
        Assume.assumeFalse(backend + " records no slow motion here", rates.isEmpty());
        for (int rate : rates) {
            Plan plan = new Plan();
            plan.frameRate = rate;
            Recording recording = record(plan);
            assertPlaysSlower(recording);
            assertLooksLikeItsPreview(recording);
        }
    }

    /** A picture during slow motion fails, and the recording carries on. */
    @Test
    public void aPictureDuringSlowMotionFailsAndTheRecordingContinues() throws Exception {
        List<Integer> rates = supportedRates(CameraView.LensFacing.BACK);
        Assume.assumeFalse(backend + " records no slow motion here", rates.isEmpty());
        Plan plan = new Plan();
        plan.frameRate = rates.get(rates.size() - 1);
        plan.pictureMidway = true;
        Recording recording = record(plan);

        assertFalse("a picture was taken during slow motion", recording.pictureTaken);
        assertPlaysSlower(recording);
    }

    /** Frames being drawn refuse slow motion. */
    @Test
    public void aRendererRefusesSlowMotion() throws Exception {
        Assume.assumeTrue("the old API draws no frames", backend != CameraView.Backend.LEGACY);
        List<Integer> rates = supportedRates(CameraView.LensFacing.BACK);
        Assume.assumeFalse(backend + " records no slow motion here", rates.isEmpty());
        Plan plan = new Plan();
        plan.frameRate = rates.get(0);
        plan.drawn = true;
        plan.recordMillis = STOP_EARLY_MILLIS;
        Recording recording = record(plan);

        assertTrue(backend + " recorded slow motion through a renderer", recording.failed);
    }

    /**
     * Sent to the background part way through, a slow-motion recording is kept as far as it got,
     * and the camera records normally once it is back. At each rate, since a rate recorded from a
     * faster session is written by a recorder of the library's own.
     */
    @Test
    public void slowMotionIsKeptWhenTheAppGoesToTheBackground() throws Exception {
        List<Integer> rates = supportedRates(CameraView.LensFacing.BACK);
        Assume.assumeFalse(backend + " records no slow motion here", rates.isEmpty());
        for (int rate : rates) {
            Plan plan = new Plan();
            plan.frameRate = rate;
            plan.background = true;
            Recording recording = record(plan);

            assertPlaysSlower(recording);
            assertTrue("the camera recorded nothing once it came back at " + rate,
                    recording.recordedAfterwards);
        }
    }

    /**
     * A maximum duration is the length of the video rather than the time it took: a four second
     * limit ends a recording at each rate after a fraction of that, by itself.
     */
    @Test
    public void aMaximumDurationIsTheLengthOfTheVideo() throws Exception {
        List<Integer> rates = supportedRates(CameraView.LensFacing.BACK);
        Assume.assumeFalse(backend + " records no slow motion here", rates.isEmpty());
        for (int rate : rates) {
            stopsItselfAtTheLimit(rate);
        }
    }

    /** A recording at a rate with a four second limit stops itself with four seconds of video. */
    private void stopsItselfAtTheLimit(int rate) throws Exception {
        Plan plan = new Plan();
        plan.frameRate = rate;
        plan.maxDurationMillis = MAX_DURATION_MILLIS;
        Recording recording = record(plan);

        assertNotNull(backend + " failed to record slow motion", recording.file);
        long fileMillis = durationMillis(recording.file);
        double slowdown = (double) plan.frameRate / PLAYBACK_FRAME_RATE;
        Log.i(TAG, backend + " at " + plan.frameRate + " fps stopped itself after "
                + recording.wallMillis + " ms of wall clock with " + fileMillis
                + " ms of video, at a limit of " + MAX_DURATION_MILLIS);
        assertTrue(backend + " wrote " + fileMillis + " ms against a limit of "
                        + MAX_DURATION_MILLIS,
                fileMillis <= MAX_DURATION_MILLIS * LONGEST
                        && fileMillis >= MAX_DURATION_MILLIS * SHORTEST);
        assertTrue(backend + " ran for " + recording.wallMillis + " ms, where the limit is"
                        + " reached after about " + Math.round(MAX_DURATION_MILLIS / slowdown),
                recording.wallMillis < MAX_DURATION_MILLIS);
    }

    /**
     * Stopped at once, or soon after, slow motion reports one way or the other at each rate, and
     * the camera records again.
     */
    @Test
    public void slowMotionStoppedAtOnceStillReports() throws Exception {
        List<Integer> rates = supportedRates(CameraView.LensFacing.BACK);
        Assume.assumeFalse(backend + " records no slow motion here", rates.isEmpty());
        List<Long> moments = new ArrayList<>();
        moments.add(STOP_EARLY_MILLIS);
        for (long later : STOP_LATER_MILLIS) {
            moments.add(later);
        }
        for (int rate : rates) {
            for (long moment : moments) {
                Plan plan = new Plan();
                plan.frameRate = rate;
                plan.recordMillis = moment;
                Recording recording = record(plan);

                Log.i(TAG, backend + " at " + rate + " fps stopped after " + recording.wallMillis
                        + " ms: " + (recording.file == null ? "reported a failure"
                                : recording.file.length() + " bytes"));
                assertTrue("the camera recorded nothing after a stop at " + moment + " ms at "
                        + rate, recording.recordedAfterwards);
            }
        }
    }

    private void assertPlaysSlower(@NonNull Recording recording) throws Exception {
        assertNotNull(backend + " failed to record slow motion at " + recording.frameRate,
                recording.file);
        long fileMillis = durationMillis(recording.file);
        List<Long> stamps = videoSampleTimes(recording.file);
        double slowdown = (double) recording.frameRate / PLAYBACK_FRAME_RATE;
        double expectedMillis = recording.wallMillis * slowdown;
        double intervalMicros = 1_000_000.0 / PLAYBACK_FRAME_RATE;
        double onTime = shareOnTime(stamps, intervalMicros);
        // How many frames a second the camera took, from the frames in the file and the time the
        // recording ran for.
        double capturedPerSecond = stamps.size() * 1000.0 / recording.wallMillis;
        Log.i(TAG, String.format(Locale.US,
                "%s at %d fps: recorded for %d ms of wall clock, the file plays for %d ms in %d"
                        + " frames, %.0f%% of them %.1f ms apart, so %.0f frames a second were"
                        + " taken (expected about %.0f ms, %.0fx slower); gaps from frame 10 %s",
                backend, recording.frameRate, recording.wallMillis, fileMillis, stamps.size(),
                onTime * 100, intervalMicros / 1000, capturedPerSecond, expectedMillis,
                slowdown, gapsMillis(stamps, 10, 12)));

        assertEquals("a slow-motion recording has no sound", 0, audioTracks(recording.file));
        double longestMillis =
                Math.max(recording.wallMillis, recording.latestEndMillis) * slowdown;
        assertTrue(backend + " played for " + fileMillis + " ms, more than the "
                        + Math.round(longestMillis) + " it can have",
                fileMillis <= longestMillis * LONGEST);
        assertTrue(backend + " played for only " + fileMillis + " ms of an expected "
                        + Math.round(expectedMillis),
                fileMillis >= expectedMillis * SHORTEST);
        assertTrue(String.format(Locale.US, "only %.0f%% of %s's frames are a thirtieth of a"
                + " second apart", onTime * 100, backend), onTime >= ON_TIME_SHARE);
    }

    private void assertLooksLikeItsPreview(@NonNull Recording recording) throws Exception {
        assertNotNull(recording.file);
        assertNotNull(recording.preview);
        List<Long> stamps = videoSampleTimes(recording.file);
        Bitmap shownFrame = ShownFrames.ofRecording(recording.file, stamps.get(stamps.size() - 1));
        Assume.assumeTrue("no frame could be decoded", shownFrame != null);
        Bitmap preview = recording.preview;
        Bitmap frame = ShownFrames.centredTo(shownFrame, preview.getWidth(), preview.getHeight());
        float[] shown = ShownFrames.brightness(preview, GRID, GRID);
        float[] recorded = ShownFrames.brightness(frame, GRID, GRID);
        double same = ShownFrames.correlation(recorded, shown);
        double mirrored = ShownFrames.correlation(
                recorded, ShownFrames.mirrored(shown, GRID, GRID));
        String scores = String.format(Locale.US,
                "(correlation with the preview %.2f, with its mirror image %.2f)", same, mirrored);
        Log.i(TAG, backend + " at " + recording.frameRate + " fps " + scores);
        Assume.assumeTrue("the scene looks the same either way round " + scores,
                Math.abs(same - mirrored) > DECISIVE_MARGIN
                        && Math.max(same, mirrored) > SAME_SCENE);
        assertTrue("the slow-motion recording is the mirror image of its preview " + scores,
                same > mirrored);
    }

    /** How one recording is made. */
    private static final class Plan {
        /** The slow-motion frame rate asked for. */
        int frameRate;
        /** How long the recording runs when nothing interrupts it. */
        long recordMillis = RECORD_MILLIS;
        /** Whether a picture is asked for half way through. */
        boolean pictureMidway;
        /** Whether a renderer draws every frame. */
        boolean drawn;
        /** Whether the app goes to the background part way through. */
        boolean background;
        /** The maximum duration to set, or 0 to set none and stop the recording by hand. */
        long maxDurationMillis;
    }

    /** What one recording left behind. */
    private static final class Recording {
        /** The frame rate it was asked for at. */
        int frameRate;
        /** The file, or null where it reported a failure. */
        @Nullable File file;
        /** Whether it reported a failure. */
        boolean failed;
        /** How long it ran on the wall clock, at least. */
        long wallMillis;
        /**
         * The longest it can have run: for a recording a lifecycle event ends, the time until it
         * reported, since it ends somewhere between the event and the report. 0 for the rest.
         */
        long latestEndMillis;
        /** The preview as it was on screen just before it stopped. */
        @Nullable Bitmap preview;
        /** Whether a picture asked for during it came out. */
        boolean pictureTaken;
        /** Whether the camera recorded normally after it. */
        boolean recordedAfterwards;
    }

    /** The slow-motion rates the camera facing this way offers once it is open. */
    @NonNull
    private List<Integer> supportedRates(@NonNull CameraView.LensFacing lensFacing)
            throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            open(scenario, lensFacing);
            AtomicReference<List<Integer>> rates = new AtomicReference<>();
            AtomicBoolean facing = new AtomicBoolean();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                facing.set(camera.getLensFacing() == lensFacing);
                rates.set(new ArrayList<>(camera.getSupportedSlowMotionFrameRates()));
                camera.close();
            });
            return facing.get() ? rates.get() : Collections.emptyList();
        }
    }

    @NonNull
    private Recording record(@NonNull Plan plan) throws Exception {
        File file = File.createTempFile("slowmo", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        file.deleteOnExit();
        Recording recording = new Recording();
        recording.frameRate = plan.frameRate;
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> recorded = new AtomicReference<>();
        AtomicBoolean failed = new AtomicBoolean();

        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario, CameraView.LensFacing.BACK);
            DeviceState.turnTheFlashOff(camera);
            scenario.onActivity(activity -> {
                CameraView view = activity.getCameraView();
                if (plan.drawn) {
                    view.setFrameRenderer(frame -> false);
                }
                view.setSlowMotionFrameRate(plan.frameRate);
                view.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                    @Override public void onVideoConfirmation() {}

                    @Override public void onVideoCaptured(File saved) {
                        recorded.set(saved);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        failed.set(true);
                        finished.countDown();
                    }
                });
            });
            if (plan.drawn) {
                Thread.sleep(1_000);
            }
            if (plan.maxDurationMillis > 0) {
                scenario.onActivity(activity ->
                        activity.getCameraView().setMaxVideoDuration(plan.maxDurationMillis));
            }
            long started = SystemClock.elapsedRealtime();
            scenario.onActivity(activity -> activity.getCameraView().startRecording(file));
            if (plan.maxDurationMillis > 0) {
                assertTrue("the recording never stopped at its limit on " + backend,
                        finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                recording.wallMillis = SystemClock.elapsedRealtime() - started;
                scenario.onActivity(activity -> activity.getCameraView().setMaxVideoDuration(
                        CameraView.INDEFINITE_VIDEO_DURATION));
            } else if (plan.background) {
                Thread.sleep(BEFORE_EVENT_MILLIS);
                recording.wallMillis = SystemClock.elapsedRealtime() - started;
                scenario.moveToState(Lifecycle.State.CREATED);
                assertTrue("the recording never reported once the app was in the background",
                        finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                recording.latestEndMillis = SystemClock.elapsedRealtime() - started;
                scenario.moveToState(Lifecycle.State.RESUMED);
            } else {
                if (plan.pictureMidway) {
                    Thread.sleep(plan.recordMillis / 2);
                    recording.pictureTaken = takePicture(scenario);
                    Thread.sleep(plan.recordMillis / 2);
                } else {
                    Thread.sleep(plan.recordMillis);
                }
                if (!failed.get()) {
                    recording.preview = ShownFrames.onScreen(camera);
                }
                scenario.onActivity(activity -> activity.getCameraView().stopRecording());
                recording.wallMillis = SystemClock.elapsedRealtime() - started;
                assertTrue("the recording never reported on " + backend,
                        finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            }
            recording.recordedAfterwards = recordNormally(scenario);
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
        recording.failed = failed.get();
        File saved = recorded.get();
        recording.file = saved != null && saved.length() > 0 ? saved : null;
        if (recording.file != null) {
            keep(recording.file, String.format(Locale.US, "%02d-%s-%dfps%s.mp4", ++sKept,
                    backend, plan.frameRate, plan.background ? "-background"
                            : plan.pictureMidway ? "-picture" : ""));
        }
        return recording;
    }

    /**
     * Keeps a copy of a recording where the run can pull it from, so its frames can be read again
     * off the device. The cache it was written to goes with the package.
     */
    private static void keep(@NonNull File file, @NonNull String name) {
        File directory = ApplicationProvider.getApplicationContext().getExternalFilesDir(KEPT);
        if (directory == null) {
            return;
        }
        try (InputStream in = new FileInputStream(file);
             OutputStream out = new FileOutputStream(new File(directory, name))) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        } catch (IOException error) {
            Log.w(TAG, "Could not keep " + name, error);
        }
    }

    /** Opens the activity's camera facing this way and waits until it has. */
    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull CameraView.LensFacing lensFacing) throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
            camera.setLensFacing(lensFacing);
            camera.setFlash(CameraView.Flash.OFF);
            // Silent, so a run on a phone makes no noise.
            camera.setShutterSoundEnabled(false);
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
        assertTrue("the camera never opened on " + backend + " "
                        + DeviceState.whyTheCameraMightNotOpen(),
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        CameraView camera = held.get();
        assertNotNull(camera);
        return camera;
    }

    /** Asks for a picture and says whether one came out. */
    private boolean takePicture(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws Exception {
        File picture = File.createTempFile("slowmo-picture", ".jpg",
                ApplicationProvider.getApplicationContext().getCacheDir());
        picture.deleteOnExit();
        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean taken = new AtomicBoolean();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                @Override public void onImageConfirmation() {}

                @Override public void onImageCaptured(File file) {
                    taken.set(true);
                    done.countDown();
                }

                @Override public void onFailure() {
                    done.countDown();
                }
            });
            camera.takePicture(picture);
        });
        assertTrue("the picture never reported", done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        return taken.get();
    }

    /** Whether the run grants the microphone, which it does unless told not to. */
    private static boolean withTheMicrophone() {
        return !"false".equals(InstrumentationRegistry.getArguments().getString("microphone"));
    }

    /**
     * Opens the camera if it is closed and records normally, saying whether a file came out:
     * as a time-lapse where the microphone isn't granted.
     */
    private boolean recordNormally(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws Exception {
        open(scenario, CameraView.LensFacing.BACK);
        File again = File.createTempFile("normal", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        again.deleteOnExit();
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> recorded = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            camera.setFrameRenderer(null);
            camera.setSlowMotionFrameRate(0);
            camera.setTimeLapseSpeed(withTheMicrophone() ? 1 : SILENT_TIME_LAPSE_SPEED);
            camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                @Override public void onVideoConfirmation() {}

                @Override public void onVideoCaptured(File saved) {
                    recorded.set(saved);
                    finished.countDown();
                }

                @Override public void onFailure() {
                    finished.countDown();
                }
            });
            camera.startRecording(again);
        });
        Thread.sleep(NORMAL_RECORDING_MILLIS);
        scenario.onActivity(activity -> activity.getCameraView().stopRecording());
        assertTrue("the normal recording never reported",
                finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        scenario.onActivity(activity -> activity.getCameraView().setTimeLapseSpeed(1));
        File file = recorded.get();
        return file != null && file.length() > 0 && durationMillis(file) > 0;
    }

    /** How long the file says it plays for. */
    private static long durationMillis(@NonNull File file) throws Exception {
        MediaMetadataRetriever reader = new MediaMetadataRetriever();
        try {
            reader.setDataSource(file.getAbsolutePath());
            String duration = reader.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION);
            assertNotNull("the file has no duration", duration);
            return Long.parseLong(duration);
        } finally {
            reader.release();
        }
    }

    /** When each frame of the video track is played, in microseconds, in order. */
    @NonNull
    private static List<Long> videoSampleTimes(@NonNull File file) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    extractor.selectTrack(i);
                    List<Long> stamps = new ArrayList<>();
                    while (extractor.getSampleTime() >= 0) {
                        stamps.add(extractor.getSampleTime());
                        extractor.advance();
                    }
                    // In the order they play, which a codec with B-frames does not store them in.
                    Collections.sort(stamps);
                    return stamps;
                }
            }
        } finally {
            extractor.release();
        }
        throw new AssertionError("the recording has no video track");
    }

    /** The gaps after a frame, in milliseconds, for the log: how the frames are spaced. */
    @NonNull
    private static String gapsMillis(@NonNull List<Long> stamps, int from, int count) {
        StringBuilder gaps = new StringBuilder();
        for (int i = from + 1; i < stamps.size() && i <= from + count; i++) {
            gaps.append(String.format(Locale.US, "%s%.1f", gaps.length() == 0 ? "" : " ",
                    (stamps.get(i) - stamps.get(i - 1)) / 1000.0));
        }
        return "[" + gaps + "]";
    }

    /** The share of the gaps between frames that are one interval, give or take the tolerance. */
    private static double shareOnTime(@NonNull List<Long> stamps, double intervalMicros) {
        if (stamps.size() < 2) {
            return 0;
        }
        int onTime = 0;
        for (int i = 1; i < stamps.size(); i++) {
            long gap = stamps.get(i) - stamps.get(i - 1);
            if (Math.abs(gap - intervalMicros) <= intervalMicros * INTERVAL_TOLERANCE) {
                onTime++;
            }
        }
        return (double) onTime / (stamps.size() - 1);
    }

    private static int audioTracks(@NonNull File file) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            int audio = 0;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audio++;
                }
            }
            return audio;
        } finally {
            extractor.release();
        }
    }
}
