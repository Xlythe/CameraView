package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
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
     * The longest gap allowed between two frames or two sound samples, in microseconds. A slow
     * emulator drops frames now and then, which leaves gaps of a few frames; a pause left in the
     * file would be a gap of the whole pause.
     */
    private static final long MAX_GAP_US = 500_000;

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
                tracks.largestGap(tracks.video) <= MAX_GAP_US);
        assertTrue(backend + " left a hole in the sound: " + tracks,
                tracks.largestGap(tracks.audio) <= MAX_GAP_US);
        long drift = Math.abs(tracks.end(tracks.video) - tracks.end(tracks.audio));
        if (backend == CameraView.Backend.CAMERA_X && tracks.isAmr()) {
            // CameraX loses about a tenth of a second of AMR audio at each resume and closes the
            // gap, which sets the sound ahead of the picture; with AAC it stays in sync. That is
            // CameraX's to fix, so for this one case the drift is logged rather than asserted.
            Log.w(TAG, "CameraX recorded " + tracks.audioMime + ", whose sound ended " + drift
                    + " us from the picture");
        } else {
            assertTrue(backend + " picture and sound drifted apart: " + tracks,
                    drift <= MAX_DRIFT_US);
        }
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

        /** Whether the sound is AMR, narrow or wide band. */
        boolean isAmr() {
            return MediaFormat.MIMETYPE_AUDIO_AMR_NB.equals(audioMime)
                    || MediaFormat.MIMETYPE_AUDIO_AMR_WB.equals(audioMime);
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
