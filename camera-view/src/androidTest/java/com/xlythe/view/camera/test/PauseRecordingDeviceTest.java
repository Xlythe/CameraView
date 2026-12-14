package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.MotionAccess;
import com.xlythe.view.camera.gl.ColorFilter;
import com.xlythe.view.camera.gl.ColorMatrix;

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
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pausing a recording and resuming it leaves one file that plays straight through.
 *
 * <p>Each test records through the real pipeline and reads the file back with the platform's
 * demuxer: every gap between frames and between sound samples, and each track's length, which
 * together say whether a pause left a hole, or left the sound running on while the picture
 * stopped.</p>
 */
@RunWith(Parameterized.class)
public final class PauseRecordingDeviceTest {
    private static final String TAG = "PauseRecordingDevice";

    /** Long enough for a camera to open, converge and deliver. */
    private static final long TIMEOUT_SECONDS = 30;

    /** How long each stretch of recording runs. */
    private static final long RECORD_MILLIS = 1_500;

    /** How long each pause lasts: long enough that a hole it left could not hide in jitter. */
    private static final long PAUSE_MILLIS = 1_500;

    /** How many times one recording is paused. */
    private static final int PAUSES = 3;

    /**
     * How long the pause before a stop lasts, beyond the time the recording took to start.
     * Counted in the file, it would outrun that start and the largest gap between frames together.
     */
    private static final long STOP_PAUSE_MILLIS = 3_000;

    /** The instrumentation argument that keeps the recordings, on an emulator's synthetic scene. */
    private static final String KEEP_ARGUMENT = "keepRecordings";

    /**
     * How long after a pause was asked for a recorder may still keep frames, in nanoseconds: a
     * fifth of a second. CameraX's Recorder handles the pause on its own thread, which was 112 ms
     * late on an API 28 emulator.
     */
    private static final long KEPT_AFTER_PAUSE_NS = 200_000_000L;

    /**
     * The longest gap allowed between two frames or two sound samples, in microseconds. A slow
     * emulator drops frames now and then, which leaves gaps of a few frames; a pause left in the
     * file would be a gap of the whole pause.
     */
    private static final long MAX_GAP_US = 500_000;

    // Allow a loaded emulator to miss frames, but never a whole pause. Leave the
    // sound, preview and single-pause checks at their original tighter limits.
    private static final long MULTI_PAUSE_VIDEO_GAP_US = PAUSE_MILLIS * 1_000 / 2;

    /**
     * How far apart the picture and the sound may end, in microseconds. Each track's last sample
     * lands within a frame or an audio buffer of the other's in a recording with no drift; sound
     * that ran on through a pause would be a pause longer.
     */
    private static final long MAX_DRIFT_US = 300_000;

    /** How many times faster than it happened the time-lapse plays. */
    private static final int TIME_LAPSE_SPEED = 10;

    /** How long each stretch of the time-lapse runs. */
    private static final long TIME_LAPSE_STRETCH_MILLIS = 4_000;

    /** How long the time-lapse is paused for. */
    private static final long TIME_LAPSE_PAUSE_MILLIS = 4_000;

    /**
     * The longest gap allowed between two of the time-lapse's frames, in microseconds. Its frames
     * play a frame apart, 33 ms at 30 frames a second, and a camera that stalls leaves a gap of a
     * few; the pause left in would be a gap of the pause at the time-lapse's speed, 400 ms.
     */
    private static final long MAX_TIME_LAPSE_GAP_US = 150_000;

    /** How long the recording runs on either side of the pause the motion is measured across. */
    private static final long MOTION_RECORD_MILLIS = 4_000;

    /** How long the recording whose motion is measured pauses. */
    private static final long MOTION_PAUSE_MILLIS = 2_000;

    /** How much of the start and of the end of a track or a movie is matched: a second. */
    private static final long STRETCH_NS = 1_000_000_000L;

    /**
     * The fewest frames a stretch of the movie holds, however long they take: the old camera
     * API records an emulator's scene at about eight frames a second.
     */
    private static final int MIN_STRETCH_FRAMES = 24;

    /** The fewest of a stretch's times that must land on the clock for a fit to count. */
    private static final int MIN_MATCHED = 6;

    /** How many of a stretch's first telling times each offset tried lands on a clock time. */
    private static final int MATCH_SEEDS = 3;

    /**
     * The fewest gyroscope samples with motion in them a stretch must have for the test to tell
     * its events apart.
     */
    private static final int MIN_TELLING = 20;

    /**
     * How fast the device must turn, in radians a second, for a gyroscope sample to tell its
     * event from another. An emulator's virtual device reads exactly nothing at rest.
     */
    private static final double MIN_SPEED = 1e-6;

    /**
     * How close a sample must land to a gyroscope event to match it: 2 us. The track keeps each
     * sample's time from its event to the microsecond.
     */
    private static final long SAMPLE_TOLERANCE_NS = 2_000;

    /**
     * How close a frame must land to a frame heard of to match it, tightest first: 30 us, and
     * where that matches nothing clearly, 300 us. A movie keeps its frames' times on a 90 kHz
     * clock. A camera that stamps frames on the monotonic clock has them put on the
     * elapsed-realtime clock by two clock reads, which a busy emulator can hold apart for tens of
     * microseconds; its frames come milliseconds unevenly, so the looser fit still tells them
     * apart.
     */
    private static final long[] FRAME_TOLERANCES_NS = {30_000, 300_000};

    /**
     * How far the motion may start from the video's first frame, as a share of the frame
     * interval: a quarter. A track timed from another frame starts a whole frame out. One timed
     * from the right frame sits within a millisecond or two of it: on an API 28 emulator whose
     * camera HAL stalled, one measured 1.4 ms out, with only 14 of the movie's first 24 frames
     * landing within 30 us of a capture.
     */
    private static final double MAX_START_FRAMES = 0.25;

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

    /** The recordings this test made, deleted after it. */
    private final List<File> mFiles = new ArrayList<>();

    public PauseRecordingDeviceTest(CameraView.Backend backend) {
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

    /** Deletes every recording a test made, which is measured where it is and goes no further. */
    @After
    public void deleteTheRecordings() {
        for (File file : mFiles) {
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Unable to delete " + file);
            }
        }
        mFiles.clear();
    }

    /**
     * Three pauses leave one file whose frames and sound run on without a hole, ending together,
     * and as long as the time recorded rather than the time that passed.
     */
    @Test
    public void threePausesLeaveOneContinuousFile() throws Exception {
        File file = newFile();
        Recording recording = new Recording();
        long startMillis;
        long recordedMillis = 0;
        long pausedMillis = 0;
        try (ActivityScenario<CameraTestActivity> scenario = open(recording)) {
            CameraView camera = recording.camera;
            boolean supported = onMain(camera::isRecordingPauseSupported);
            Assume.assumeTrue(backend + " cannot pause a recording on this device", supported);
            startMillis = startRecording(camera, file);
            long origin = SystemClock.uptimeMillis();
            for (int i = 0; i < PAUSES; i++) {
                recordedMillis += hold(RECORD_MILLIS);
                recording.marks.add(SystemClock.uptimeMillis() - origin);
                onMain(camera::pauseRecording);
                assertTrue("pause " + (i + 1) + " did not take on " + backend,
                        onMain(camera::isRecordingPaused));
                assertTrue("a paused recording is still recording",
                        onMain(camera::isRecording));
                pausedMillis += hold(PAUSE_MILLIS);
                recording.marks.add(SystemClock.uptimeMillis() - origin);
                onMain(camera::resumeRecording);
                assertFalse("resume " + (i + 1) + " did not take on " + backend,
                        onMain(camera::isRecordingPaused));
            }
            recordedMillis += hold(RECORD_MILLIS);
            onMain(camera::stopRecording);
            assertTrue("the recording never reported on " + backend,
                    recording.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertFalse(onMain(camera::isRecordingPaused));
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
        File saved = recording.saved.get();
        assertNotNull(backend + " reported a failure for a paused recording", saved);
        keep(saved, "three-pauses");

        Tracks tracks = Tracks.of(saved);
        Log.i(TAG, String.format(Locale.US, "%s: started in %d ms, recorded %d ms, paused %d ms;"
                + " %s", backend, startMillis, recordedMillis, pausedMillis, tracks));
        Log.i(TAG, backend + " pauses and resumes at " + recording.marks);
        assertTrue(backend + " recorded no frames", tracks.video.size() > 1);
        assertTrue(backend + " recorded no sound", tracks.audio.size() > 1);
        assertTrue(backend + " left a hole in the picture: " + tracks,
                tracks.largestGap(tracks.video) <= MULTI_PAUSE_VIDEO_GAP_US);
        assertTrue(backend + " left a hole in the sound: " + tracks,
                tracks.largestGap(tracks.audio) <= MAX_GAP_US);
        long drift = Math.abs(tracks.end(tracks.video) - tracks.end(tracks.audio));
        assertTrue(backend + " picture and sound drifted apart: " + tracks,
                drift <= MAX_DRIFT_US);
        // Longer than the stretches recorded would be a pause in the file. The first stretch can
        // run longer by the time the recording took to start, since the file starts at its first
        // frame; recording starts a moment after the request, so the file can be a little
        // shorter than them.
        long durationMillis = tracks.end(tracks.video) / 1000;
        assertTrue(backend + " is " + durationMillis + " ms long after starting in " + startMillis
                        + " ms, " + recordedMillis + " ms recorded and " + pausedMillis
                        + " ms paused",
                durationMillis < startMillis + recordedMillis + PAUSE_MILLIS / 2
                        && durationMillis > recordedMillis - RECORD_MILLIS);
    }

    /**
     * A paused time-lapse plays straight through, as long as the time recorded at its speed,
     * with nothing of the pause in it: its frames are a frame apart either side of the pause.
     */
    @Test
    public void aPausedTimeLapsePlaysStraightThrough() throws Exception {
        File file = newFile();
        Recording recording = new Recording();
        long startMillis;
        long recordedMillis = 0;
        try (ActivityScenario<CameraTestActivity> scenario = open(recording)) {
            CameraView camera = recording.camera;
            onMain(() -> camera.setTimeLapseSpeed(TIME_LAPSE_SPEED));
            Assume.assumeTrue(backend + " cannot pause a time-lapse on this device",
                    onMain(camera::isRecordingPauseSupported));
            startMillis = startRecording(camera, file);
            recordedMillis += hold(TIME_LAPSE_STRETCH_MILLIS);
            onMain(camera::pauseRecording);
            assertTrue("the time-lapse did not pause on " + backend,
                    onMain(camera::isRecordingPaused));
            hold(TIME_LAPSE_PAUSE_MILLIS);
            onMain(camera::resumeRecording);
            assertFalse(onMain(camera::isRecordingPaused));
            recordedMillis += hold(TIME_LAPSE_STRETCH_MILLIS);
            onMain(camera::stopRecording);
            assertTrue("the time-lapse never reported on " + backend,
                    recording.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            onMain(() -> camera.setTimeLapseSpeed(1));
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
        File saved = recording.saved.get();
        assertNotNull(backend + " reported a failure for a paused time-lapse", saved);
        keep(saved, "time-lapse");

        Tracks tracks = Tracks.of(saved);
        Log.i(TAG, String.format(Locale.US, "%s time-lapse: started in %d ms, recorded %d ms,"
                + " paused %d ms; %s", backend, startMillis, recordedMillis,
                TIME_LAPSE_PAUSE_MILLIS, tracks));
        assertTrue(backend + " kept no frames of the time-lapse", tracks.video.size() > 2);
        assertTrue("a time-lapse has no sound", tracks.audio.isEmpty());
        assertTrue(backend + " left the pause in the time-lapse: " + tracks,
                tracks.largestGap(tracks.video) <= MAX_TIME_LAPSE_GAP_US);
        // The time recorded at ten times the speed, give or take the start: no longer than the
        // pause would make it, and no shorter than losing a stretch would.
        long durationUs = tracks.end(tracks.video) - tracks.video.get(0);
        long longestUs = (startMillis + recordedMillis + TIME_LAPSE_PAUSE_MILLIS / 2) * 1_000
                / TIME_LAPSE_SPEED;
        long shortestUs = (recordedMillis - TIME_LAPSE_STRETCH_MILLIS / 2) * 1_000
                / TIME_LAPSE_SPEED;
        assertTrue(backend + "'s time-lapse plays " + durationUs + " us after starting in "
                        + startMillis + " ms and recording " + recordedMillis + " ms",
                durationUs < longestUs && durationUs > shortestUs);
    }

    /**
     * A paused HDR recording drawn through a filter, which Camera2 writes through its own HLG
     * recorder, plays straight through with its sound in time, as an SDR one does. Only a camera
     * that streams HLG beside an 8-bit stream records one, from Android 14: none of the
     * emulators.
     */
    @Test
    public void aPausedHdrRecordingThroughAFilterPlaysStraightThrough() throws Exception {
        Assume.assumeTrue("an HDR recording through a filter is Android 14 and up",
                Build.VERSION.SDK_INT >= 34);
        File file = newFile();
        Recording recording = new Recording();
        long startMillis;
        long recordedMillis = 0;
        try (ActivityScenario<CameraTestActivity> scenario = open(recording)) {
            CameraView camera = recording.camera;
            onMain(() -> {
                camera.setFrameRenderer(new ColorFilter(ColorMatrix.identity()));
                camera.setDynamicRange(CameraView.DynamicRange.HDR);
            });
            Thread.sleep(2_000);
            Assume.assumeTrue("no HDR recording through a filter on " + backend,
                    onMain(() -> camera.isDynamicRangeSupported(CameraView.DynamicRange.HDR)));
            Assume.assumeTrue(backend + " cannot pause a recording on this device",
                    onMain(camera::isRecordingPauseSupported));
            startMillis = startRecording(camera, file);
            for (int i = 0; i < 2; i++) {
                recordedMillis += hold(RECORD_MILLIS);
                onMain(camera::pauseRecording);
                assertTrue("pause " + (i + 1) + " did not take on " + backend,
                        onMain(camera::isRecordingPaused));
                hold(PAUSE_MILLIS);
                onMain(camera::resumeRecording);
            }
            recordedMillis += hold(RECORD_MILLIS);
            onMain(camera::stopRecording);
            assertTrue("the recording never reported on " + backend,
                    recording.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            onMain(() -> {
                camera.setDynamicRange(CameraView.DynamicRange.SDR);
                camera.setFrameRenderer(null);
            });
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
        File saved = recording.saved.get();
        assertNotNull(backend + " reported a failure for a paused HDR recording", saved);

        Tracks tracks = Tracks.of(saved);
        Log.i(TAG, String.format(Locale.US, "%s HDR: started in %d ms, recorded %d ms, paused"
                + " %d ms; %s", backend, startMillis, recordedMillis, 2 * PAUSE_MILLIS, tracks));
        assertTrue(backend + " recorded no frames", tracks.video.size() > 1);
        assertTrue(backend + " recorded no sound", tracks.audio.size() > 1);
        assertTrue(backend + " left a hole in the picture: " + tracks,
                tracks.largestGap(tracks.video) <= MAX_GAP_US);
        assertTrue(backend + " left a hole in the sound: " + tracks,
                tracks.largestGap(tracks.audio) <= MAX_GAP_US);
        assertTrue(backend + " picture and sound drifted apart: " + tracks,
                Math.abs(tracks.end(tracks.video) - tracks.end(tracks.audio)) <= MAX_DRIFT_US);
        long durationMillis = tracks.end(tracks.video) / 1000;
        assertTrue(backend + " is " + durationMillis + " ms long after starting in " + startMillis
                        + " ms and recording " + recordedMillis + " ms",
                durationMillis < startMillis + recordedMillis + PAUSE_MILLIS / 2
                        && durationMillis > recordedMillis - RECORD_MILLIS);
    }

    /** A recording stopped while paused is finished, holding what was recorded before it. */
    @Test
    public void aRecordingStoppedWhilePausedIsFinished() throws Exception {
        File file = newFile();
        Recording recording = new Recording();
        long startMillis;
        long recordedMillis;
        try (ActivityScenario<CameraTestActivity> scenario = open(recording)) {
            CameraView camera = recording.camera;
            Assume.assumeTrue(backend + " cannot pause a recording on this device",
                    onMain(camera::isRecordingPauseSupported));
            startMillis = startRecording(camera, file);
            recordedMillis = hold(RECORD_MILLIS);
            onMain(camera::pauseRecording);
            hold(startMillis + STOP_PAUSE_MILLIS);
            onMain(camera::stopRecording);
            assertTrue("the recording never reported on " + backend,
                    recording.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertFalse(onMain(camera::isRecording));
            assertFalse(onMain(camera::isRecordingPaused));
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
        File saved = recording.saved.get();
        assertNotNull(backend + " reported a failure for a recording stopped while paused", saved);
        keep(saved, "stopped-while-paused");
        Tracks tracks = Tracks.of(saved);
        Log.i(TAG, backend + ": stopped while paused after starting in " + startMillis
                + " ms and recording " + recordedMillis + " ms; " + tracks);
        // The file starts at its first frame, so it can run longer than what was recorded by the
        // time the recording took to start. The pause counted in it would add more than that.
        long durationMillis = tracks.end(tracks.video) / 1000;
        assertTrue(backend + " is " + durationMillis + " ms long after starting in " + startMillis
                        + " ms, " + recordedMillis + " ms recorded and a pause",
                durationMillis < startMillis + recordedMillis + PAUSE_MILLIS / 2);
    }

    /**
     * Closing the camera while a recording is paused finishes the file, and the camera opened
     * again records a fresh one that is not paused.
     */
    @Test
    public void closingWhilePausedFinishesTheFileAndTheNextRecordingIsNotPaused()
            throws Exception {
        File first = newFile();
        File second = newFile();
        Recording recording = new Recording();
        try (ActivityScenario<CameraTestActivity> scenario = open(recording)) {
            CameraView camera = recording.camera;
            Assume.assumeTrue(backend + " cannot pause a recording on this device",
                    onMain(camera::isRecordingPauseSupported));
            onMain(() -> camera.startRecording(first));
            awaitFirstBytes(camera, first);
            hold(RECORD_MILLIS);
            onMain(camera::pauseRecording);
            hold(PAUSE_MILLIS / 3);
            onMain(camera::close);
            assertTrue("closing never finished the paused recording on " + backend,
                    recording.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertNotNull(backend + " lost the paused recording to a close", recording.saved.get());
            assertFalse(onMain(camera::isRecordingPaused));

            Recording next = new Recording();
            next.camera = camera;
            reopen(camera, next);
            onMain(() -> camera.startRecording(second));
            awaitFirstBytes(camera, second);
            assertFalse("the next recording started paused on " + backend,
                    onMain(camera::isRecordingPaused));
            hold(RECORD_MILLIS);
            onMain(camera::stopRecording);
            assertTrue("the next recording never reported on " + backend,
                    next.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertNotNull(backend + " failed the next recording", next.saved.get());
            Tracks tracks = Tracks.of(next.saved.get());
            Log.i(TAG, backend + ": the recording after a close while paused: " + tracks);
            assertTrue(backend + " recorded no frames after reopening", tracks.video.size() > 1);
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
    }

    /**
     * The camera's motion lines up with the frames on both sides of a pause: the motion track
     * leaves out what was read while paused, and moves what was read after the resume back as
     * the recorder moves its frames.
     *
     * <p>The file's own times say where everything landed. A gyroscope listener of the test's
     * own hears the same events the track was made from, each at its sensor time, and the
     * backend's frames are heard at the camera's capture times. Matching the track's first and
     * last stretches of samples against the events, and the movie's first and last stretches of
     * frames against the captures, gives how far the motion sits from the frames before the
     * pause and after it. A pause the track kept would put them two seconds apart. Where the
     * motion starts against the frames, the same on both sides, is the track's matching of its
     * first frame, which a pause leaves as it was; it is checked wherever the first frames can
     * be placed, as {@link #assertTheMotionStartsWithTheFirstFrame} says. Frames that come too
     * evenly to place leave only the samples to check.</p>
     *
     * <p>Frames come unevenly enough that their times alone match. An emulator's gyroscope
     * events come exactly evenly, so a sample is matched by what it read as well: how fast the
     * device turned, which the turn into the camera's axes leaves as it was. That takes motion:
     * on an emulator, turn the virtual device over the emulator's controls while this runs.
     * Where the gyroscope reads none, the test is skipped.</p>
     */
    @Test
    public void theMotionLinesUpWithTheFramesOnBothSidesOfAPause() throws Exception {
        SensorManager sensors = (SensorManager) ApplicationProvider.getApplicationContext()
                .getSystemService(Context.SENSOR_SERVICE);
        Sensor gyroscope = sensors == null ? null
                : sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        Assume.assumeTrue("this device has no gyroscope", gyroscope != null);
        GyroscopeLog events = new GyroscopeLog(sensors, gyroscope);
        File file = newFile();
        Recording recording = new Recording();
        long[] heard;
        long paused;
        long resuming;
        try (ActivityScenario<CameraTestActivity> scenario = open(recording)) {
            CameraView camera = recording.camera;
            Assume.assumeTrue(backend + " cannot pause a recording on this device",
                    onMain(camera::isRecordingPauseSupported));
            events.start();
            startRecording(camera, file);
            hold(MOTION_RECORD_MILLIS);
            onMain(camera::pauseRecording);
            paused = SystemClock.elapsedRealtimeNanos();
            assertTrue(onMain(camera::isRecordingPaused));
            hold(MOTION_PAUSE_MILLIS);
            resuming = SystemClock.elapsedRealtimeNanos();
            onMain(camera::resumeRecording);
            hold(MOTION_RECORD_MILLIS);
            onMain(camera::stopRecording);
            assertTrue("the recording never reported on " + backend,
                    recording.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            heard = onMain(() -> MotionAccess.framesHeard(camera));
            scenario.onActivity(activity -> activity.getCameraView().close());
        } finally {
            events.stop();
        }
        File saved = recording.saved.get();
        assertNotNull(backend + " reported a failure for a paused recording", saved);
        keep(saved, "motion");

        MotionFile motion = MotionFile.of(saved);
        long[] frameNs = motion.frameNs;
        long[] sampleNs = motion.sampleNs;
        double[] sampleSpeeds = motion.sampleSpeeds;
        Log.i(TAG, String.format(Locale.US, "%s: %d frames, %d gyroscope samples, %d frames"
                        + " heard, %d gyroscope events; paused by %d ns, resumed from %d ns",
                backend, frameNs.length, sampleNs.length, heard.length, events.size(), paused,
                resuming));
        assertTrue(backend + " wrote too few frames", frameNs.length > 4);
        assertTrue(backend + " wrote too few gyroscope samples", sampleNs.length > 4);

        Match samplesBefore = Match.of(sampleNs, sampleSpeeds, true, 0, events.timesNs,
                events.speeds, SAMPLE_TOLERANCE_NS);
        Match samplesAfter = Match.of(sampleNs, sampleSpeeds, false, 0, events.timesNs,
                events.speeds, SAMPLE_TOLERANCE_NS);
        Match framesBefore = Match.clearest(frameNs, true, MIN_STRETCH_FRAMES, heard,
                FRAME_TOLERANCES_NS);
        // Only the frames from after the pause place it. A slow encoder can write fewer than a
        // stretch's worth of them, and the last stretch would then reach back past the pause.
        long[] afterPause = framesAfter(frameNs, paused - framesBefore.offsetNs);
        Log.i(TAG, String.format(Locale.US, "%s: the movie holds %d frames from after the pause",
                backend, afterPause.length));
        int heardAfter = 0;
        for (long frame : heard) {
            heardAfter += frame >= resuming ? 1 : 0;
        }
        Assume.assumeTrue(String.format(Locale.US, "%s wrote only %d frames after the pause, too"
                        + " few to place it: the camera delivered %d after the resume, of %d in"
                        + " all", backend, afterPause.length, heardAfter, heard.length),
                afterPause.length >= MIN_MATCHED);
        Match framesAfter = Match.clearest(afterPause, false,
                Math.min(MIN_STRETCH_FRAMES, afterPause.length), heard, FRAME_TOLERANCES_NS);
        long frameIntervalNs = medianInterval(frameNs);
        // How much later each sample was read than the frame the movie shows with it was
        // captured.
        long before = samplesBefore.offsetNs - framesBefore.offsetNs;
        long after = samplesAfter.offsetNs - framesAfter.offsetNs;
        // Samples read during the pause, which the recorder kept no frame of. Only a sample with
        // motion in it tells which event it was.
        int duringPause = 0;
        for (int i = 0; i < sampleNs.length; i++) {
            if (sampleSpeeds[i] <= MIN_SPEED) {
                continue;
            }
            long readNs = samplesBefore.clockTime(sampleNs[i], sampleSpeeds[i], events.timesNs,
                    events.speeds);
            if (readNs < 0) {
                readNs = samplesAfter.clockTime(sampleNs[i], sampleSpeeds[i], events.timesNs,
                        events.speeds);
            }
            if (readNs > paused && readNs < resuming) {
                duringPause++;
            }
        }
        Log.i(TAG, String.format(Locale.US, "%s: the motion sits %+.1f ms from the frames before"
                        + " the pause and %+.1f ms after it (a frame is %.1f ms); the track left"
                        + " %.1f ms out at the pause, the movie %.1f ms; %d samples from the pause;"
                        + " samples %s / %s, frames %s / %s",
                backend, before / 1e6, after / 1e6, frameIntervalNs / 1e6,
                (samplesAfter.offsetNs - samplesBefore.offsetNs) / 1e6,
                (framesAfter.offsetNs - framesBefore.offsetNs) / 1e6, duringPause, samplesBefore,
                samplesAfter, framesBefore, framesAfter));

        Assume.assumeTrue("the gyroscope read too little motion to tell its events apart: turn"
                        + " the device while this records",
                samplesBefore.of >= MIN_TELLING && samplesAfter.of >= MIN_TELLING);
        samplesBefore.assertClear(backend + "'s first gyroscope samples");
        samplesAfter.assertClear(backend + "'s last gyroscope samples");
        assertEquals(backend + " kept motion read while paused", 0, duringPause);
        if (framesBefore.isClear()) {
            assertTheMotionStartsWithTheFirstFrame(before, frameIntervalNs);
        }
        // A camera that holds its frame time captures so evenly that its frames fit every offset
        // alike, and then where the movie's frames came from cannot be told.
        Assume.assumeTrue(backend + " kept no motion from the pause, but its frames come too"
                        + " evenly to place: " + framesBefore + " / " + framesAfter,
                framesBefore.isClear() && framesAfter.isClear());
        // An emulator's camera can stop for seconds at a time. Too few frames after the pause
        // then leave where the recorder left it out unplaceable, and that says nothing of the
        // library.
        long stalledNs = longestInterval(heard);
        Assume.assumeTrue(String.format(Locale.US, "%s's motion moved %.1f ms against its frames"
                        + " at the pause, but the camera stopped for %.0f ms, as an emulator's"
                        + " camera does when its HAL stalls", backend, (after - before) / 1e6,
                stalledNs / 1e6),
                Math.abs(after - before) <= frameIntervalNs || stalledNs <= MAX_GAP_US * 1000);
        assertTrue(String.format(Locale.US, "%s's motion moved %.1f ms against its frames at the"
                        + " pause", backend, (after - before) / 1e6),
                Math.abs(after - before) <= frameIntervalNs);
    }

    /**
     * The camera's motion starts with the video's first frame in a recording that never pauses:
     * the track's first readings sit where the movie's first frames sit, to well within a frame.
     *
     * <p>Measured as {@link #theMotionLinesUpWithTheFramesOnBothSidesOfAPause} measures the start
     * of a paused one: the track's first second of samples matched against the gyroscope events a
     * listener of the test's own heard, and the movie's first second of frames against the
     * captures the backend heard. CameraX's recorder can take frames captured before it says it
     * started. This takes motion too: on an emulator, turn the virtual device over the emulator's
     * controls while this runs.</p>
     */
    @Test
    public void theMotionStartsWithTheFirstFrameWithoutAPause() throws Exception {
        SensorManager sensors = (SensorManager) ApplicationProvider.getApplicationContext()
                .getSystemService(Context.SENSOR_SERVICE);
        Sensor gyroscope = sensors == null ? null
                : sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        Assume.assumeTrue("this device has no gyroscope", gyroscope != null);
        GyroscopeLog events = new GyroscopeLog(sensors, gyroscope);
        File file = newFile();
        Recording recording = new Recording();
        long[] heard;
        try (ActivityScenario<CameraTestActivity> scenario = open(recording)) {
            CameraView camera = recording.camera;
            events.start();
            startRecording(camera, file);
            hold(MOTION_RECORD_MILLIS);
            onMain(camera::stopRecording);
            assertTrue("the recording never reported on " + backend,
                    recording.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            heard = onMain(() -> MotionAccess.framesHeard(camera));
            scenario.onActivity(activity -> activity.getCameraView().close());
        } finally {
            events.stop();
        }
        File saved = recording.saved.get();
        assertNotNull(backend + " reported a failure for a recording", saved);
        keep(saved, "motion-start");

        MotionFile motion = MotionFile.of(saved);
        Log.i(TAG, String.format(Locale.US, "%s: %d frames, %d gyroscope samples, %d frames"
                        + " heard, %d gyroscope events, unpaused", backend,
                motion.frameNs.length, motion.sampleNs.length, heard.length, events.size()));
        assertTrue(backend + " wrote too few frames", motion.frameNs.length > 4);
        assertTrue(backend + " wrote too few gyroscope samples", motion.sampleNs.length > 4);

        Match samples = Match.of(motion.sampleNs, motion.sampleSpeeds, true, 0, events.timesNs,
                events.speeds, SAMPLE_TOLERANCE_NS);
        Match frames = Match.clearest(motion.frameNs, true, MIN_STRETCH_FRAMES, heard,
                FRAME_TOLERANCES_NS);
        // How much later each sample was read than the frame the movie shows with it was
        // captured.
        long start = samples.offsetNs - frames.offsetNs;
        Log.i(TAG, String.format(Locale.US, "%s: the motion starts %+.1f ms from the first frame"
                        + " (a frame is %.1f ms); samples %s, frames %s", backend, start / 1e6,
                medianInterval(motion.frameNs) / 1e6, samples, frames));

        Assume.assumeTrue("the gyroscope read too little motion to tell its events apart: turn"
                        + " the device while this records", samples.of >= MIN_TELLING);
        samples.assertClear(backend + "'s first gyroscope samples");
        Assume.assumeTrue(backend + "'s frames come too evenly to place: " + frames,
                frames.isClear());
        assertTheMotionStartsWithTheFirstFrame(start, medianInterval(motion.frameNs));
    }

    /**
     * Fails unless CameraX's motion starts within {@link #MAX_START_FRAMES} of a frame of the
     * video's first frame. The other backends' starts are logged only: each can start a frame early on an
     * emulator, for reasons of its own. The old camera API hears frames only as the preview shows
     * them, so its first frame is counted along the frame interval rather than matched. Camera2's
     * count lands a frame early where its movie holds a frame captured just after the recorder
     * was told to stop, and its frames come within the matching's tolerance of evenly, so every
     * start fits them alike.
     *
     * @param startNs how much later each sample was read than the frame the movie shows with it
     *     was captured, over the first second
     * @param frameIntervalNs the movie's median frame interval, in nanoseconds
     */
    private void assertTheMotionStartsWithTheFirstFrame(long startNs, long frameIntervalNs) {
        if (backend != CameraView.Backend.CAMERA_X) {
            return;
        }
        assertTrue(String.format(Locale.US, "%s's motion starts %.1f ms from its first frame (a"
                        + " frame is %.1f ms)", backend, startNs / 1e6, frameIntervalNs / 1e6),
                Math.abs(startNs) <= MAX_START_FRAMES * frameIntervalNs);
    }

    /** A recording's frame times and gyroscope samples, as its file holds them. */
    private static final class MotionFile {
        /** Where the movie shows each frame, in nanoseconds, rising. */
        final long[] frameNs;
        /** Where the track holds each gyroscope sample, in nanoseconds, rising. */
        final long[] sampleNs;
        /** How fast each gyroscope sample says the device turned, in radians a second. */
        final double[] sampleSpeeds;

        private MotionFile(@NonNull long[] frameNs, @NonNull long[] sampleNs,
                @NonNull double[] sampleSpeeds) {
            this.frameNs = frameNs;
            this.sampleNs = sampleNs;
            this.sampleSpeeds = sampleSpeeds;
        }

        /** Reads the frames and the gyroscope samples a recording holds. */
        @NonNull
        static MotionFile of(@NonNull File saved) throws Exception {
            long[] frameNs = toArray(Tracks.of(saved).video);
            for (int i = 0; i < frameNs.length; i++) {
                frameNs[i] *= 1000;
            }
            List<MediaTags.MotionSample> gyro = new ArrayList<>();
            for (MediaTags.MotionSample sample : MediaTags.open(saved).getMotionSamples()) {
                if (sample.getType() == MediaTags.MotionSample.TYPE_GYROSCOPE) {
                    gyro.add(sample);
                }
            }
            long[] sampleNs = new long[gyro.size()];
            double[] sampleSpeeds = new double[gyro.size()];
            for (int i = 0; i < sampleNs.length; i++) {
                sampleNs[i] = gyro.get(i).getTime(TimeUnit.NANOSECONDS);
                sampleSpeeds[i] = length(gyro.get(i).getValues());
            }
            return new MotionFile(frameNs, sampleNs, sampleSpeeds);
        }
    }

    /** How long a vector is. */
    private static double length(@NonNull double[] values) {
        double sum = 0;
        for (double value : values) {
            sum += value * value;
        }
        return Math.sqrt(sum);
    }

    /** Every gyroscope event a listener of the test's own hears: its sensor time and speed. */
    private static final class GyroscopeLog implements SensorEventListener {
        /** The sensors. */
        private final SensorManager mSensors;
        /** The gyroscope. */
        private final Sensor mGyroscope;
        /** Where the events arrive. */
        private final HandlerThread mThread = new HandlerThread("GyroscopeLog");
        /** Each event's sensor time, in nanoseconds, and how fast it says the device turned. */
        private final List<double[]> mEvents = new ArrayList<>();
        /** Each event's sensor time, in nanoseconds, rising, once stopped. */
        long[] timesNs = new long[0];
        /** How fast each event says the device turned, in radians a second, once stopped. */
        double[] speeds = new double[0];

        GyroscopeLog(@NonNull SensorManager sensors, @NonNull Sensor gyroscope) {
            mSensors = sensors;
            mGyroscope = gyroscope;
        }

        /**
         * Listens as often as the motion recorder does, every 5 ms or as often as the gyroscope
         * goes, so this hears the same events it does.
         */
        void start() {
            mThread.start();
            int periodUs = mGyroscope.getMinDelay() > 0
                    ? Math.max(5_000, mGyroscope.getMinDelay()) : 5_000;
            mSensors.registerListener(this, mGyroscope, periodUs,
                    new Handler(mThread.getLooper()));
        }

        /** Stops listening, and lays out what was heard. */
        void stop() {
            mSensors.unregisterListener(this);
            mThread.quitSafely();
            synchronized (this) {
                timesNs = new long[mEvents.size()];
                speeds = new double[mEvents.size()];
                for (int i = 0; i < timesNs.length; i++) {
                    timesNs[i] = (long) mEvents.get(i)[0];
                    speeds[i] = mEvents.get(i)[1];
                }
            }
        }

        synchronized int size() {
            return mEvents.size();
        }

        @Override
        public synchronized void onSensorChanged(SensorEvent event) {
            double speed = 0;
            for (float value : event.values) {
                speed += (double) value * value;
            }
            // A double holds a timestamp to the nanosecond for over a hundred days of uptime.
            mEvents.add(new double[] {event.timestamp, Math.sqrt(speed)});
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    }

    /**
     * Where a stretch of a file's times lands on a clock: the offset from the file's clock that
     * lands the most of them on times the clock heard, within a tolerance, and on the same speed
     * where both say one.
     */
    private static final class Match {
        /** The clock's time less the file's, in nanoseconds, at the best fit. */
        final long offsetNs;
        /** How many of the stretch's telling times land on the clock's at the best fit. */
        final int matched;
        /** How many land at the next best fit, which is a tolerance or more from the best. */
        final int runnerUp;
        /**
         * How many telling times the stretch has: all of them, or where speeds are compared,
         * those with a speed, which one still moment cannot be told from another by.
         */
        final int of;
        /** How close a time must land to a clock time to match it, in nanoseconds. */
        private final long mToleranceNs;

        private Match(long offsetNs, int matched, int runnerUp, int of, long toleranceNs) {
            this.offsetNs = offsetNs;
            this.matched = matched;
            this.runnerUp = runnerUp;
            this.of = of;
            mToleranceNs = toleranceNs;
        }

        /**
         * Matches the first or the last {@link #STRETCH_NS} of a file's times: tries every offset
         * that lands one of the stretch's first few telling times on a clock time, and keeps the
         * one that lands the most.
         *
         * @param fileNs the file's times, in nanoseconds, rising
         * @param fileSpeeds the speed at each of the file's times, or null to match by time alone
         * @param first whether to match the first stretch, rather than the last
         * @param minCount the fewest of the file's times the stretch holds, however long they take
         * @param clockNs the clock's times, in nanoseconds, rising
         * @param clockSpeeds the speed at each of the clock's times, or null
         */
        @NonNull
        static Match of(@NonNull long[] fileNs, @Nullable double[] fileSpeeds, boolean first,
                int minCount, @NonNull long[] clockNs, @Nullable double[] clockSpeeds,
                long toleranceNs) {
            List<Integer> telling = new ArrayList<>();
            for (int i = 0; i < fileNs.length; i++) {
                boolean inStretch = first
                        ? fileNs[i] - fileNs[0] <= STRETCH_NS || i < minCount
                        : fileNs[fileNs.length - 1] - fileNs[i] <= STRETCH_NS
                                || i >= fileNs.length - minCount;
                if (inStretch && (fileSpeeds == null || fileSpeeds[i] > MIN_SPEED)) {
                    telling.add(i);
                }
            }
            List<long[]> scores = new ArrayList<>();
            for (int seed = 0; seed < Math.min(MATCH_SEEDS, telling.size()); seed++) {
                int at = telling.get(seed);
                for (int k = 0; k < clockNs.length; k++) {
                    if (fileSpeeds != null && clockSpeeds != null
                            && !sameSpeed(fileSpeeds[at], clockSpeeds[k])) {
                        continue;
                    }
                    long offset = clockNs[k] - fileNs[at];
                    int score = 0;
                    for (int i : telling) {
                        if (landing(fileNs[i] + offset, fileSpeeds == null ? 0 : fileSpeeds[i],
                                clockNs, clockSpeeds, toleranceNs) >= 0) {
                            score++;
                        }
                    }
                    scores.add(new long[] {offset, score});
                }
            }
            long best = 0;
            int bestScore = 0;
            for (long[] score : scores) {
                if (score[1] > bestScore) {
                    best = score[0];
                    bestScore = (int) score[1];
                }
            }
            int runnerUp = 0;
            for (long[] score : scores) {
                if (Math.abs(score[0] - best) > toleranceNs * 2) {
                    runnerUp = Math.max(runnerUp, (int) score[1]);
                }
            }
            return new Match(best, bestScore, runnerUp, telling.size(), toleranceNs);
        }

        /**
         * Matches a stretch of a file's times by time alone, at the tightest of the tolerances
         * that matches it clearly, or where none does, at the one that comes closest.
         *
         * @param tolerancesNs how close a time must land to a clock time, tightest first
         */
        @NonNull
        static Match clearest(@NonNull long[] fileNs, boolean first, int minCount,
                @NonNull long[] clockNs, @NonNull long[] tolerancesNs) {
            Match closest = null;
            for (long toleranceNs : tolerancesNs) {
                Match match = of(fileNs, null, first, minCount, clockNs, null, toleranceNs);
                if (match.isClear()) {
                    return match;
                }
                if (closest == null || match.margin() > closest.margin()) {
                    closest = match;
                }
            }
            return closest;
        }

        /** How far the best fit stands above the next best, in times landed. */
        private int margin() {
            return matched - 2 * runnerUp;
        }

        /**
         * Where a file time lands on the clock at this fit, in nanoseconds, or -1 where no clock
         * time with the same speed is there.
         */
        long clockTime(long fileNs, double speed, @NonNull long[] clockNs,
                @NonNull double[] clockSpeeds) {
            long timeNs = fileNs + offsetNs;
            return landing(timeNs, speed, clockNs, clockSpeeds, mToleranceNs) >= 0 ? timeNs : -1;
        }

        /**
         * The index of a clock time within a tolerance of a time, with the same speed where the
         * clock says one, or -1.
         */
        private static int landing(long timeNs, double speed, @NonNull long[] clockNs,
                @Nullable double[] clockSpeeds, long toleranceNs) {
            int at = Arrays.binarySearch(clockNs, timeNs - toleranceNs);
            for (int k = at >= 0 ? at : -at - 1;
                    k < clockNs.length && clockNs[k] <= timeNs + toleranceNs; k++) {
                if (clockSpeeds == null || sameSpeed(speed, clockSpeeds[k])) {
                    return k;
                }
            }
            return -1;
        }

        /**
         * Whether enough of the stretch fits, and fits nowhere else nearly as well. A third will
         * do: the old camera API hears of frames only as the preview shows them, and the preview
         * skips some.
         */
        boolean isClear() {
            return matched >= Math.max(MIN_MATCHED, of / 3) && runnerUp * 2 <= matched;
        }

        /** Fails unless enough of the stretch fits, and fits only here. */
        void assertClear(@NonNull String what) {
            assertTrue(what + " land nowhere clearly: " + this, isClear());
        }

        @NonNull
        @Override
        public String toString() {
            return String.format(Locale.US, "%d/%d at %d ns within %d us (next best %d)",
                    matched, of, offsetNs, mToleranceNs / 1000, runnerUp);
        }

        /**
         * Whether two speeds are one reading: the track keeps a reading as single precision, so
         * they agree to a part in a million or so.
         */
        private static boolean sameSpeed(double a, double b) {
            return Math.abs(a - b) <= 1e-4 * Math.max(Math.abs(a), Math.abs(b)) + 1e-7;
        }
    }

    @NonNull
    private static long[] toArray(@NonNull List<Long> list) {
        long[] array = new long[list.size()];
        for (int i = 0; i < array.length; i++) {
            array[i] = list.get(i);
        }
        return array;
    }

    /** The median gap between neighbouring times, in their unit. */
    /**
     * The movie's frames from after a pause: those it shows over {@link #KEPT_AFTER_PAUSE_NS}
     * later than where the pause began, past any the recorder kept from before it handled it.
     *
     * @param pausedNs where the pause began on the movie's clock, as its frames before it place
     *     the moment it was asked for
     */
    @NonNull
    private static long[] framesAfter(@NonNull long[] frameNs, long pausedNs) {
        int from = 0;
        while (from < frameNs.length && frameNs[from] <= pausedNs + KEPT_AFTER_PAUSE_NS) {
            from++;
        }
        return Arrays.copyOfRange(frameNs, from, frameNs.length);
    }

    /** The longest time between two neighbouring times, rising, or 0 with fewer than two. */
    private static long longestInterval(@NonNull long[] times) {
        long longest = 0;
        for (int i = 1; i < times.length; i++) {
            longest = Math.max(longest, times[i] - times[i - 1]);
        }
        return longest;
    }

    private static long medianInterval(@NonNull long[] times) {
        long[] gaps = new long[times.length - 1];
        for (int i = 1; i < times.length; i++) {
            gaps[i - 1] = times[i] - times[i - 1];
        }
        Arrays.sort(gaps);
        return gaps[gaps.length / 2];
    }

    /** What a test hears from the camera, and the camera it hears it from. */
    private static final class Recording {
        /** The camera on screen. */
        CameraView camera;
        /** Counted down once the camera has opened. */
        final CountDownLatch opened = new CountDownLatch(1);
        /** Counted down once the recording has reported, either way. */
        final CountDownLatch finished = new CountDownLatch(1);
        /** The file the recording reported, or null for a failure. */
        final AtomicReference<File> saved = new AtomicReference<>();
        /**
         * When each pause and resume was asked for, in milliseconds after the first bytes were
         * written, for the log.
         */
        final List<Long> marks = new ArrayList<>();
    }

    /**
     * Keeps a recording where adb can pull it, for the record, when run with
     * {@code -e keepRecordings true}: never on a phone pointed at a room. Not keeping it fails
     * nothing.
     */
    private void keep(@NonNull File recording, @NonNull String name) {
        if (!"true".equals(InstrumentationRegistry.getArguments().getString(KEEP_ARGUMENT))) {
            return;
        }
        File directory = new File(ApplicationProvider.getApplicationContext()
                .getExternalFilesDir(null), "paused");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            return;
        }
        File copy = new File(directory, backend + "_" + name + ".mp4");
        try (FileInputStream in = new FileInputStream(recording);
             FileOutputStream out = new FileOutputStream(copy)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        } catch (IOException error) {
            Log.w(TAG, "Unable to keep " + copy, error);
        }
    }

    @NonNull
    private File newFile() throws Exception {
        File file = File.createTempFile("paused", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        mFiles.add(file);
        return file;
    }

    /** Launches the camera and waits for it to open, reporting to the recording given. */
    @NonNull
    private ActivityScenario<CameraTestActivity> open(@NonNull Recording recording)
            throws InterruptedException {
        ActivityScenario<CameraTestActivity> scenario =
                ActivityScenario.launch(CameraTestActivity.class);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> held.set(activity.getCameraView()));
        recording.camera = held.get();
        reopen(recording.camera, recording);
        return scenario;
    }

    /** Listens on behalf of the recording given, and opens the camera if it is not open. */
    private void reopen(@NonNull CameraView camera, @NonNull Recording recording)
            throws InterruptedException {
        onMain(() -> {
            // The flash would light the room for every recording, and nothing here is about
            // exposure.
            DeviceState.turnTheFlashOff(camera);
            // A recording's start and stop tones, where the law does not require them.
            camera.setShutterSoundEnabled(false);
            camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                @Override public void onVideoConfirmation() {}

                @Override public void onVideoCaptured(File saved) {
                    recording.saved.set(saved);
                    recording.finished.countDown();
                }

                @Override public void onFailure() {
                    recording.finished.countDown();
                }
            });
            camera.setOnCameraStateChangedListener(
                    new CameraView.OnCameraStateChangedListener() {
                        @Override public void onCameraOpened() {
                            recording.opened.countDown();
                        }

                        @Override public void onCameraClosed() {}
                    });
            if (camera.isOpen()) {
                recording.opened.countDown();
            } else {
                camera.open();
            }
        });
        assertTrue("the camera never opened on " + backend + " "
                        + DeviceState.whyTheCameraMightNotOpen(),
                recording.opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    /**
     * Starts recording and waits for the first bytes, returning how long that took in
     * milliseconds. The file starts at its first frame, which comes between the request and the
     * first bytes: CameraX writes nothing until that frame is encoded and both tracks are added,
     * which took up to 2.5 s on an emulator. So the file can hold up to this much more than the
     * time held after its first bytes.
     */
    private long startRecording(@NonNull CameraView camera, @NonNull File file)
            throws InterruptedException {
        long asked = SystemClock.uptimeMillis();
        onMain(() -> camera.startRecording(file));
        awaitFirstBytes(camera, file);
        return SystemClock.uptimeMillis() - asked;
    }

    /**
     * Waits for the recorder to write, which it does only once its session streams to it: a
     * backend reports that it is recording before then, and a pause before the first frame would
     * measure nothing.
     */
    private void awaitFirstBytes(@NonNull CameraView camera, @NonNull File file)
            throws InterruptedException {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (file.length() == 0 && SystemClock.uptimeMillis() < deadline) {
            assertTrue(backend + " stopped recording before writing anything",
                    onMain(camera::isRecording));
            Thread.sleep(50);
        }
        assertTrue(backend + " never wrote the recording", file.length() > 0);
    }

    /** Sleeps, returning how long that took. */
    private static long hold(long millis) throws InterruptedException {
        long start = SystemClock.uptimeMillis();
        Thread.sleep(millis);
        return SystemClock.uptimeMillis() - start;
    }

    /** The presentation times of a file's frames and of its sound, in microseconds. */
    private static final class Tracks {
        /** Each frame's time, in order. */
        final List<Long> video = new ArrayList<>();
        /** Each sound sample's time, in order. */
        final List<Long> audio = new ArrayList<>();
        /** The sound's MIME type, or null for a file without sound. */
        @Nullable String audioMime;

        @NonNull
        static Tracks of(@NonNull File file) throws Exception {
            Tracks tracks = new Tracks();
            MediaExtractor extractor = new MediaExtractor();
            try {
                extractor.setDataSource(file.getAbsolutePath());
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("audio/")) {
                        tracks.audioMime = mime;
                    }
                    List<Long> times = mime == null ? null : mime.startsWith("video/")
                            ? tracks.video : mime.startsWith("audio/") ? tracks.audio : null;
                    if (times != null) {
                        read(extractor, i, times);
                    }
                }
            } finally {
                extractor.release();
            }
            return tracks;
        }

        /** Reads one track's sample times, sorted, since frames can be stored out of order. */
        private static void read(@NonNull MediaExtractor extractor, int track,
                @NonNull List<Long> times) {
            extractor.selectTrack(track);
            ByteBuffer buffer = ByteBuffer.allocate(4 * 1024 * 1024);
            while (extractor.readSampleData(buffer, 0) >= 0) {
                times.add(extractor.getSampleTime());
                extractor.advance();
            }
            extractor.unselectTrack(track);
            Collections.sort(times);
        }

        /** The longest gap between two neighbouring samples, in microseconds. */
        long largestGap(@NonNull List<Long> times) {
            long largest = 0;
            for (int i = 1; i < times.size(); i++) {
                largest = Math.max(largest, times.get(i) - times.get(i - 1));
            }
            return largest;
        }

        /** When the last sample begins, in microseconds, or 0 for an empty track. */
        long end(@NonNull List<Long> times) {
            return times.isEmpty() ? 0 : times.get(times.size() - 1);
        }

        @Nullable
        private Long first(@NonNull List<Long> times) {
            return times.isEmpty() ? null : times.get(0);
        }

        @NonNull
        @Override
        public String toString() {
            return String.format(Locale.US, "%d frames from %s to %d us, largest gap %d us;"
                            + " %d %s samples from %s to %d us, largest gap %d us",
                    video.size(), first(video), end(video), largestGap(video),
                    audio.size(), audioMime, first(audio), end(audio), largestGap(audio));
        }
    }
}
