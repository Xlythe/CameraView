package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.gl.FrameRenderer;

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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A time-lapse plays back as many times faster than it was recorded as it was asked to, without
 * sound, on every backend - read back out of the file rather than taken on trust.
 *
 * <p>Each recording runs for a fixed time on the wall clock and the file is set against it: its
 * duration, how many frames it holds, how far apart they are stamped, and whether it shows what
 * the preview showed, the same way round. Startup is not instant on any backend, so a file may
 * come out somewhat short of the wall time divided by the speed; what it may not do is come out
 * anywhere near the wall time, which is what a recording that ignored the speed would do.</p>
 *
 * <p>The lifecycle cases are the ones a time-lapse meets because it runs long: the app goes to the
 * background, the phone is turned, and someone stops it a moment after starting it.</p>
 */
@RunWith(Parameterized.class)
public final class TimeLapseDeviceTest {
    private static final String TAG = "TimeLapseDeviceTest";

    /** The directory under the package's external files that recordings are kept in. */
    private static final String KEPT = "timelapse";

    /** How many recordings this run has kept, which numbers their names. */
    private static int sKept;

    /** Long enough for a camera to open, converge and deliver. */
    private static final long TIMEOUT_SECONDS = 30;

    /** How long each time-lapse is recorded for, on the wall clock. */
    private static final long RECORD_MILLIS = 12_000;

    /**
     * How long before the end of a recording the preview is captured, so that the screenshot,
     * which stalls an emulator, is over before the last frames are taken.
     */
    private static final long PREVIEW_BEFORE_END_MILLIS = 3_000;

    /** How long a recording runs before the lifecycle event under test arrives. */
    private static final long BEFORE_EVENT_MILLIS = 6_000;

    /** The maximum duration the limit case sets, which is that much video. */
    private static final long MAX_DURATION_MILLIS = 1_000;

    /** How long the limit case waits for the recording to stop by itself. */
    private static final long LIMIT_WAIT_SECONDS = 60;

    /** How soon after starting a time-lapse the early-stop case stops it. */
    private static final long STOP_EARLY_MILLIS = 300;

    /** How many times faster than it happened each time-lapse plays. */
    private static final int SPEED = 10;

    /**
     * The least of the expected length a file may have. Generous, because each backend takes a
     * moment to start writing after it is asked to.
     */
    private static final double SHORTEST = 0.6;

    /** The most of the expected length a file may have, over a frame for rounding. */
    private static final double LONGEST = 1.25;

    /** How far a gap may be from a whole number of frame intervals and still count as one. */
    private static final double INTERVAL_TOLERANCE = 0.2;

    /**
     * The share of gaps that have to be exactly one frame interval. The rest may be two or more:
     * a camera that delivers nothing for a whole interval of the schedule leaves that place
     * empty rather than slowing the time-lapse down, which an emulator under load does.
     */
    private static final double ON_TIME_SHARE = 0.75;

    /** The fewest frames a second a file plays at, which is the longest frame interval. */
    private static final double SLOWEST_PLAYBACK = 24;

    /** The most frames a second a file plays at, which is the shortest frame interval. */
    private static final double FASTEST_PLAYBACK = 60;

    /** The grid the frames are compared at, coarse enough that two captures of a scene agree. */
    private static final int GRID = 16;

    /** How much better the closer of the two must correlate before the scene decides anything. */
    private static final double DECISIVE_MARGIN = 0.15;

    /** How well the closer of the two must correlate before they count as the same scene. */
    private static final double SAME_SCENE = 0.5;

    /**
     * The least spread of brightness, out of 255, a recorded frame needs for its correlation with
     * the preview to say anything. A camera facing nothing records a black frame, whose noise of
     * a level or two can still correlate with the controls drawn over the preview.
     */
    private static final float MIN_CONTRAST = 24f;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
    );

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    public TimeLapseDeviceTest(CameraView.Backend backend) {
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
     * A time-lapse from the back camera plays the speed faster than it took, without sound, its
     * frames a frame interval apart, showing what the preview showed.
     */
    @Test
    public void aTimeLapsePlaysFasterThanItWasRecorded() throws Exception {
        Recording recording = record(new Plan());
        assertPlaysAtItsSpeed(recording);
        assertLooksLikeItsPreview(recording);
    }

    /**
     * And so does one drawn through a renderer, which every recording is drawn through once one
     * is set, and which the time-lapse then shares with the preview.
     */
    @Test
    public void aTimeLapseThroughARendererPlaysFasterToo() throws Exception {
        Assume.assumeTrue("the old API draws no frames before API 21",
                backend != CameraView.Backend.LEGACY || Build.VERSION.SDK_INT >= 21);
        Plan plan = new Plan();
        plan.renderer = frame -> false;
        Recording recording = record(plan);
        assertPlaysAtItsSpeed(recording);
        assertLooksLikeItsPreview(recording);
    }

    /** A front time-lapse is mirrored as its preview was, like any front recording. */
    @Test
    public void aFrontTimeLapseIsMirroredLikeItsPreview() throws Exception {
        // Below API 21 the old API hands its buffers straight to the encoder with nowhere to draw
        // them, so its front recordings are unmirrored there, time-lapse or not.
        Assume.assumeTrue("the old API leaves front recordings unmirrored below API 21",
                backend != CameraView.Backend.LEGACY || Build.VERSION.SDK_INT >= 21);
        Plan plan = new Plan();
        plan.lensFacing = CameraView.LensFacing.FRONT;
        Recording recording = record(plan);
        assertPlaysAtItsSpeed(recording);
        assertLooksLikeItsPreview(recording);
    }

    /** One recorded in landscape is the right way up in landscape. */
    @Test
    public void aLandscapeTimeLapseIsTheRightWayUp() throws Exception {
        Plan plan = new Plan();
        plan.orientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
        Recording recording = record(plan);
        assertPlaysAtItsSpeed(recording);
        assertLooksLikeItsPreview(recording);
    }

    /**
     * Sent to the background part way through, a time-lapse is kept as far as it got, at its
     * speed, and the camera records another once it is back.
     */
    @Test
    public void aTimeLapseIsKeptWhenTheAppGoesToTheBackground() throws Exception {
        Plan plan = new Plan();
        plan.event = Event.BACKGROUND;
        Recording recording = record(plan);
        assertPlaysAtItsSpeed(recording);
        assertTrue("the camera recorded nothing once it came back", recording.recordedAfterwards);
    }

    /** Turned part way through, a time-lapse is kept as far as it got, at its speed. */
    @Test
    public void aTimeLapseIsKeptWhenThePhoneTurns() throws Exception {
        Plan plan = new Plan();
        plan.event = Event.ROTATE;
        Recording recording = record(plan);
        assertPlaysAtItsSpeed(recording);
    }

    /**
     * A maximum duration is the length of the video rather than the time it took: a one second
     * limit ends a 10x time-lapse after about ten seconds of recording, by itself.
     */
    @Test
    public void aMaximumDurationIsTheLengthOfTheVideo() throws Exception {
        Plan plan = new Plan();
        plan.maxDurationMillis = MAX_DURATION_MILLIS;
        Recording recording = record(plan);

        assertNotNull(backend + " failed to record a time-lapse", recording.file);
        long fileMillis = durationMillis(recording.file);
        Log.i(TAG, backend + " stopped itself after " + recording.wallMillis + " ms of wall clock"
                + " with " + fileMillis + " ms of video, at a limit of " + MAX_DURATION_MILLIS);
        assertTrue(backend + " wrote " + fileMillis + " ms against a limit of "
                        + MAX_DURATION_MILLIS,
                fileMillis <= MAX_DURATION_MILLIS * LONGEST + 34
                        && fileMillis >= MAX_DURATION_MILLIS * SHORTEST);
        assertTrue(backend + " stopped after " + recording.wallMillis + " ms, where the limit"
                        + " is reached after about " + MAX_DURATION_MILLIS * SPEED,
                recording.wallMillis >= MAX_DURATION_MILLIS * SPEED * SHORTEST);
    }

    /**
     * Stopped a moment after it starts, before it has kept more than a frame or two, a time-lapse
     * reports one way or the other rather than hanging, and the camera records again afterwards.
     */
    @Test
    public void aTimeLapseStoppedAtOnceStillReports() throws Exception {
        Plan plan = new Plan();
        plan.recordMillis = STOP_EARLY_MILLIS;
        plan.mayFail = true;
        Recording recording = record(plan);
        Log.i(TAG, backend + " stopped after " + recording.wallMillis + " ms: "
                + (recording.file == null ? "reported a failure" : recording.file.length()
                + " bytes"));
        if (recording.file != null) {
            assertEquals("a time-lapse has no sound", 0, audioTracks(recording.file));
        }
        assertTrue("the camera recorded nothing after an early stop", recording.recordedAfterwards);
    }

    private void assertPlaysAtItsSpeed(@NonNull Recording recording) throws Exception {
        assertNotNull(backend + " failed to record a time-lapse", recording.file);
        long fileMillis = durationMillis(recording.file);
        List<Long> stamps = videoSampleTimes(recording.file);
        double expectedMillis = (double) recording.wallMillis / SPEED;
        // The frame interval is the gap the frames are most often stamped apart by, read from the
        // file itself: the container does not keep the rate the encoder was set up for.
        long intervalMicros = commonestGap(stamps);
        double onTime = shareOnTime(stamps, intervalMicros);
        boolean onSchedule = allOnSchedule(stamps, intervalMicros);
        Log.i(TAG, String.format(Locale.US,
                "%s%s %s: recorded for %d ms of wall clock, the file plays for %d ms in %d frames,"
                        + " %.0f%% of them one frame interval of %.1f ms apart and the rest%s"
                        + " whole intervals apart (expected about %.0f ms at %dx); gaps %s;"
                        + " format %s",
                backend, recording.throughRenderer ? " through a renderer" : "",
                recording.lensFacing, recording.wallMillis, fileMillis, stamps.size(),
                onTime * 100, intervalMicros / 1000.0, onSchedule ? "" : " not all",
                expectedMillis, SPEED, gaps(stamps), describeFormat(recording.file)));

        assertEquals("a time-lapse has no sound", 0, audioTracks(recording.file));
        long longestMillis = Math.max(recording.wallMillis, recording.latestEndMillis);
        assertTrue(backend + " played for " + fileMillis + " ms, more than "
                        + longestMillis + " / " + SPEED + " allows",
                fileMillis <= (double) longestMillis / SPEED * LONGEST + 34);
        assertTrue(backend + " played for only " + fileMillis + " ms of an expected "
                        + Math.round(expectedMillis),
                fileMillis >= expectedMillis * SHORTEST);
        assertTrue(backend + " stamps frames " + intervalMicros + " us apart, which no file plays"
                        + " at", intervalMicros >= 1_000_000 / FASTEST_PLAYBACK * 0.9
                        && intervalMicros <= 1_000_000 / SLOWEST_PLAYBACK * 1.1);
        assertTrue(String.format(Locale.US, "only %.0f%% of %s's frames are one frame interval"
                + " apart", onTime * 100, backend), onTime >= ON_TIME_SHARE);
        assertTrue(backend + " stamps frames off the schedule: " + gaps(stamps), onSchedule);
    }

    private void assertLooksLikeItsPreview(@NonNull Recording recording) throws Exception {
        assertNotNull(recording.file);
        assertNotNull(recording.preview);
        // The last frame, which is the one taken nearest the moment the preview was captured.
        List<Long> stamps = videoSampleTimes(recording.file);
        Bitmap shownFrame = ShownFrames.ofRecording(recording.file, stamps.get(stamps.size() - 1));
        Assume.assumeTrue("no frame could be decoded from the time-lapse", shownFrame != null);
        Bitmap preview = recording.preview;
        Bitmap frame = ShownFrames.centredTo(shownFrame, preview.getWidth(), preview.getHeight());
        float[] shown = ShownFrames.brightness(preview, GRID, GRID);
        float[] recorded = ShownFrames.brightness(frame, GRID, GRID);
        float darkest = Float.MAX_VALUE;
        float brightest = 0f;
        for (float cell : recorded) {
            darkest = Math.min(darkest, cell);
            brightest = Math.max(brightest, cell);
        }
        Assume.assumeTrue(String.format(Locale.US, "the time-lapse is too dark or too even to"
                        + " compare (brightness %.0f to %.0f of 255)", darkest, brightest),
                brightest - darkest > MIN_CONTRAST);
        double same = ShownFrames.correlation(recorded, shown);
        double mirrored = ShownFrames.correlation(
                recorded, ShownFrames.mirrored(shown, GRID, GRID));
        double upsideDown = ShownFrames.correlation(recorded, upsideDown(shown));
        String scores = String.format(Locale.US, "(correlation with the preview %.2f, with its"
                + " mirror image %.2f, with it upside down %.2f)", same, mirrored, upsideDown);
        Log.i(TAG, backend + " " + recording.lensFacing + " " + scores);

        Assume.assumeTrue("the scene looks the same either way round, so it cannot say which way"
                        + " the time-lapse is " + scores,
                Math.abs(same - mirrored) > DECISIVE_MARGIN
                        && Math.max(same, mirrored) > SAME_SCENE);
        assertTrue("the " + recording.lensFacing + " time-lapse is the mirror image of its"
                + " preview " + scores, same > mirrored);
        assertTrue("the " + recording.lensFacing + " time-lapse is upside down against its"
                + " preview " + scores, same > upsideDown);
    }

    /** The grid turned half a turn, which is how a recording tagged the wrong way shows. */
    @NonNull
    private static float[] upsideDown(@NonNull float[] grid) {
        float[] turned = new float[grid.length];
        for (int i = 0; i < grid.length; i++) {
            turned[i] = grid[grid.length - 1 - i];
        }
        return turned;
    }

    /** What happens part way through a recording. */
    private enum Event {
        /** Nothing: it runs its course and is stopped. */
        NONE,
        /** The app goes to the background, which closes the camera. */
        BACKGROUND,
        /** The activity is turned to landscape, and made again. */
        ROTATE
    }

    /** How one recording is made. */
    private static final class Plan {
        /** Which camera records. */
        CameraView.LensFacing lensFacing = CameraView.LensFacing.BACK;
        /** How the activity is held while it records. */
        int orientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        /** What draws every frame, or null for none. */
        @Nullable FrameRenderer renderer;
        /** What happens part way through. */
        Event event = Event.NONE;
        /** How long the recording runs when nothing interrupts it. */
        long recordMillis = RECORD_MILLIS;
        /** Whether the recording may report a failure, which an early stop may. */
        boolean mayFail;
        /** The maximum duration to set, or 0 to set none and stop the recording by hand. */
        long maxDurationMillis;
    }

    /** What one recording left behind, and how long it took. */
    private static final class Recording {
        /** The file, or null where the recording reported a failure. */
        @Nullable File file;
        /** How long the recording ran on the wall clock, at least. */
        long wallMillis;
        /**
         * The longest it can have run: for a recording a lifecycle event ends, the time until it
         * reported, since it ends somewhere between the event and the report. 0 for the rest.
         */
        long latestEndMillis;
        /** Whether its frames went through a renderer. */
        boolean throughRenderer;
        /** Which camera recorded it. */
        CameraView.LensFacing lensFacing;
        /** The preview as it was on screen just before the recording stopped. */
        @Nullable Bitmap preview;
        /** Whether the camera made a recording after this one, where the plan asks. */
        boolean recordedAfterwards;
    }

    @NonNull
    private Recording record(@NonNull Plan plan) throws Exception {
        File file = File.createTempFile("timelapse", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        file.deleteOnExit();
        Recording recording = new Recording();
        recording.throughRenderer = plan.renderer != null;
        recording.lensFacing = plan.lensFacing;
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> recorded = new AtomicReference<>();

        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> activity.setRequestedOrientation(plan.orientation));
            awaitOrientation(scenario, plan.orientation);
            CameraView camera = open(scenario, plan);
            DeviceState.turnTheFlashOff(camera);
            if (plan.renderer != null) {
                Assume.assumeTrue("frames do not go through GL here",
                        camera.isFrameEffectSupported());
            }
            CameraView.OnVideoCapturedListener listener =
                    new CameraView.OnVideoCapturedListener() {
                        @Override public void onVideoConfirmation() {}

                        @Override public void onVideoCaptured(File saved) {
                            recorded.set(saved);
                            finished.countDown();
                        }

                        @Override public void onFailure() {
                            finished.countDown();
                        }
                    };
            scenario.onActivity(activity ->
                    activity.getCameraView().setOnVideoCapturedListener(listener));
            long started = SystemClock.elapsedRealtime();
            if (plan.maxDurationMillis > 0) {
                scenario.onActivity(activity ->
                        activity.getCameraView().setMaxVideoDuration(plan.maxDurationMillis));
            }
            scenario.onActivity(activity -> activity.getCameraView().startRecording(file));
            if (plan.maxDurationMillis > 0) {
                assertTrue("the time-lapse never stopped at its limit on " + backend,
                        finished.await(LIMIT_WAIT_SECONDS, TimeUnit.SECONDS));
                recording.wallMillis = SystemClock.elapsedRealtime() - started;
                scenario.onActivity(activity -> activity.getCameraView().setMaxVideoDuration(
                        CameraView.INDEFINITE_VIDEO_DURATION));
            } else {
                switch (plan.event) {
                    case BACKGROUND:
                        Thread.sleep(BEFORE_EVENT_MILLIS);
                        // Up to the moment the app leaves, which is when the recording ends.
                        recording.wallMillis = SystemClock.elapsedRealtime() - started;
                        // The test activity closes its camera when it stops, as an app does.
                        scenario.moveToState(Lifecycle.State.CREATED);
                        assertTrue("the time-lapse never reported once the app was in the"
                                        + " background",
                                finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                        recording.latestEndMillis = SystemClock.elapsedRealtime() - started;
                        scenario.moveToState(Lifecycle.State.RESUMED);
                        recording.recordedAfterwards = recordAnother(scenario, plan);
                        break;
                    case ROTATE:
                        Thread.sleep(BEFORE_EVENT_MILLIS);
                        recording.wallMillis = SystemClock.elapsedRealtime() - started;
                        // A new activity, as an app without configChanges gets, so the old one
                        // stops and closes its camera.
                        scenario.onActivity(activity -> activity.setRequestedOrientation(
                                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE));
                        assertTrue("the time-lapse never reported once the phone turned",
                                finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                        recording.latestEndMillis = SystemClock.elapsedRealtime() - started;
                        break;
                    case NONE:
                    default:
                        if (plan.recordMillis > PREVIEW_BEFORE_END_MILLIS) {
                            Thread.sleep(plan.recordMillis - PREVIEW_BEFORE_END_MILLIS);
                            recording.preview = ShownFrames.onScreen(camera);
                            Thread.sleep(Math.max(0, started + plan.recordMillis
                                    - SystemClock.elapsedRealtime()));
                        } else {
                            Thread.sleep(plan.recordMillis);
                        }
                        scenario.onActivity(activity -> activity.getCameraView().stopRecording());
                        recording.wallMillis = SystemClock.elapsedRealtime() - started;
                        assertTrue("the time-lapse never reported on " + backend,
                                finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                        if (plan.mayFail) {
                            recording.recordedAfterwards = recordAnother(scenario, plan);
                        }
                        break;
                }
            }
            scenario.onActivity(activity -> activity.getCameraView().close());
        }

        if (recorded.get() == null) {
            assertTrue(backend + " failed to record a time-lapse", plan.mayFail);
            return recording;
        }
        assertTrue(backend + " wrote an empty time-lapse", recorded.get().length() > 0);
        recording.file = recorded.get();
        keep(recording.file, String.format(Locale.US, "%02d-%s-%s-%s%s.mp4", ++sKept, backend,
                plan.lensFacing, plan.event, plan.renderer != null ? "-drawn" : ""));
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

    /**
     * Opens the activity's camera as the plan says, and waits until it has.
     *
     * @return the camera, open
     */
    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull Plan plan) throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
            camera.setLensFacing(plan.lensFacing);
            camera.setFlash(CameraView.Flash.OFF);
            // Silent, so a run on a phone makes no noise.
            camera.setShutterSoundEnabled(false);
            camera.setTimeLapseSpeed(SPEED);
            if (plan.renderer != null) {
                camera.setFrameRenderer(plan.renderer);
            }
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
        // Asked once the camera is open, because CameraX knows its lenses only then.
        AtomicBoolean hasLens = new AtomicBoolean();
        scenario.onActivity(activity ->
                hasLens.set(activity.getCameraView().getLensFacing() == plan.lensFacing));
        Assume.assumeTrue("this device has no " + plan.lensFacing + " camera", hasLens.get());
        CameraView camera = held.get();
        assertNotNull(camera);
        return camera;
    }

    /**
     * Waits until the camera view is laid out the way round asked for. Turning makes the activity
     * again, which closes a camera opened on the one before it.
     */
    private static void awaitOrientation(@NonNull ActivityScenario<CameraTestActivity> scenario,
            int orientation) throws InterruptedException {
        boolean landscape = orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
        long deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        AtomicBoolean turned = new AtomicBoolean();
        while (true) {
            scenario.onActivity(activity -> {
                CameraView view = activity.getCameraView();
                turned.set(view.getWidth() > 0
                        && (view.getWidth() > view.getHeight()) == landscape);
            });
            if (turned.get()) {
                return;
            }
            assertTrue("the activity never turned", SystemClock.elapsedRealtime() < deadline);
            Thread.sleep(50);
        }
    }

    /** Opens the camera again and records a short time-lapse, saying whether one came out. */
    private boolean recordAnother(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull Plan plan) throws Exception {
        open(scenario, plan);
        File again = File.createTempFile("timelapse-again", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        again.deleteOnExit();
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> recorded = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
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
        Thread.sleep(BEFORE_EVENT_MILLIS);
        scenario.onActivity(activity -> activity.getCameraView().stopRecording());
        assertTrue("the second time-lapse never reported",
                finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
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

    /**
     * What kind of video the file holds: its container, its video track's type, size, profile
     * and stated frame rate, the turn it is tagged with, and its bit rate over its length, so
     * two backends' or two builds' files can be compared.
     */
    @NonNull
    private static String describeFormat(@NonNull File file) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaMetadataRetriever reader = new MediaMetadataRetriever();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            MediaFormat video = extractor.getTrackFormat(videoTrack(extractor));
            reader.setDataSource(file.getAbsolutePath());
            long millis = durationMillis(file);
            return String.format(Locale.US, "%s %s %dx%d profile=%s fps=%s rotation=%s"
                            + " kbps=%d tracks=%d",
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE),
                    video.getString(MediaFormat.KEY_MIME),
                    video.getInteger(MediaFormat.KEY_WIDTH),
                    video.getInteger(MediaFormat.KEY_HEIGHT),
                    Build.VERSION.SDK_INT >= 21 && video.containsKey(MediaFormat.KEY_PROFILE)
                            ? String.valueOf(video.getInteger(MediaFormat.KEY_PROFILE)) : "none",
                    frameRateOf(video),
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION),
                    millis > 0 ? file.length() * 8 / millis : 0,
                    extractor.getTrackCount());
        } finally {
            extractor.release();
            reader.release();
        }
    }

    /** The frame rate a track's format states, which is a whole number or not by muxer. */
    @NonNull
    private static String frameRateOf(@NonNull MediaFormat format) {
        if (!format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            return "none";
        }
        try {
            return String.valueOf(format.getInteger(MediaFormat.KEY_FRAME_RATE));
        } catch (ClassCastException notWhole) {
            return String.valueOf(format.getFloat(MediaFormat.KEY_FRAME_RATE));
        }
    }

    /** When each frame of the video track is played, in microseconds, in order. */
    @NonNull
    private static List<Long> videoSampleTimes(@NonNull File file) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            extractor.selectTrack(videoTrack(extractor));
            List<Long> stamps = new ArrayList<>();
            while (extractor.getSampleTime() >= 0) {
                stamps.add(extractor.getSampleTime());
                extractor.advance();
            }
            // In the order they play, which a codec with B-frames does not store them in.
            Collections.sort(stamps);
            return stamps;
        } finally {
            extractor.release();
        }
    }

    private static int videoTrack(@NonNull MediaExtractor extractor) {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                return i;
            }
        }
        throw new AssertionError("the time-lapse has no video track");
    }

    /** The gap between consecutive frames that comes up most often, to the nearest millisecond. */
    private static long commonestGap(@NonNull List<Long> stamps) {
        Map<Long, Integer> counts = new HashMap<>();
        long commonest = 0;
        int most = 0;
        for (int i = 1; i < stamps.size(); i++) {
            long gap = Math.round((stamps.get(i) - stamps.get(i - 1)) / 1000.0) * 1000;
            int count = counts.containsKey(gap) ? counts.get(gap) + 1 : 1;
            counts.put(gap, count);
            if (count > most) {
                most = count;
                commonest = gap;
            }
        }
        return commonest;
    }

    /** The share of the gaps between frames that are one interval, give or take the tolerance. */
    private static double shareOnTime(@NonNull List<Long> stamps, long intervalMicros) {
        if (stamps.size() < 2 || intervalMicros <= 0) {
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

    /** Whether every gap between frames is a whole number of intervals, give or take. */
    private static boolean allOnSchedule(@NonNull List<Long> stamps, long intervalMicros) {
        if (intervalMicros <= 0) {
            return false;
        }
        for (int i = 1; i < stamps.size(); i++) {
            double intervals = (double) (stamps.get(i) - stamps.get(i - 1)) / intervalMicros;
            if (intervals < 1 - INTERVAL_TOLERANCE
                    || Math.abs(intervals - Math.round(intervals)) > INTERVAL_TOLERANCE) {
                return false;
            }
        }
        return true;
    }

    /** The gaps between frames in milliseconds, for a log line. */
    @NonNull
    private static String gaps(@NonNull List<Long> stamps) {
        StringBuilder gaps = new StringBuilder();
        for (int i = 1; i < stamps.size(); i++) {
            gaps.append(i > 1 ? " " : "").append(
                    Math.round((stamps.get(i) - stamps.get(i - 1)) / 100.0) / 10.0);
        }
        return gaps.toString();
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
