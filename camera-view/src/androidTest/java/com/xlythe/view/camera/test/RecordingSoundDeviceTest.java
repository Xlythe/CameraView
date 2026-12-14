package com.xlythe.view.camera.test;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.HdrDeviceEvidence;

import org.junit.After;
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
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * Every recording in a process has its sound and lets the microphone go, and its sound and
 * pictures keep time with each other and with the clock.
 *
 * <p>CameraX's own processor can stick closing a recording's output, and a recording drawn through
 * it then keeps its encoder and its microphone for good (#521). So the test records one after
 * another in one activity, the way an app goes back and forth between pictures and video. Each
 * file must have sound, and once it is written the process must hold no more audio sessions than
 * it did before the first recording: a microphone kept open holds one. Two recordings by default;
 * {@code -e recordingCycles 20} makes the run long enough to show the stuck close, which comes
 * about once in four through CameraX's processor on the API 37 emulator.</p>
 *
 * <p>Each backend records once as it is and once through a caller's renderer that draws the
 * camera frame. On CAMERA_X, one effect on the preview and the recording made CameraX copy the
 * renderer's output into the encoder through that same processor, and a recording through it
 * kept the microphone the same way (#635).</p>
 *
 * <p>On LEGACY, a MediaRecorder stopped but not released keeps the microphone and its buffers,
 * and the recordings after it come out nearly silent or fail (#528). Its microphone is held by
 * the media server rather than this process, so the audio session count doesn't see it; the
 * sound and the timing of the recordings that follow do.</p>
 *
 * <p>Each recording's timing is logged, for {@code adb logcat -s RecordingSound}: frames, how
 * many look lost, the longest gap, where sound starts and ends against the pictures, and the
 * file's length against the wall clock.</p>
 */
@RunWith(Parameterized.class)
public final class RecordingSoundDeviceTest {
    /** The logcat tag each recording's timing is logged under. */
    private static final String TAG = "RecordingSound";

    /** How long to wait for the camera or a recording. */
    private static final long TIMEOUT_MILLIS = 30_000;

    /**
     * How long each recording runs: long enough that the emulator's camera, which can take a
     * couple of seconds to stream to a new recording's session, gives it frames.
     */
    private static final long RECORDING_MILLIS = 4_000;

    /** How long the camera is given to settle once it opens, before the first recording. */
    private static final long SETTLE_MILLIS = 2_000;

    /**
     * How far sound may start from the pictures, in milliseconds. Every backend starts its file
     * at the first frame and drops the sound before it, so the two start together; further than
     * this has lost its sync.
     */
    private static final long START_TOLERANCE_MILLIS = 500;

    /**
     * How far sound may end from the pictures, in milliseconds: looser than the start, because
     * each encoder stops on its own schedule. The API 37 emulator's camera gives about ten frames
     * a second under load. CameraX's encoder stops short of the stop when frames come that slowly,
     * and its files part by up to about a second at the end. MediaRecorder on that camera ends the
     * sound half a second to 0.9 s before the pictures. Sound that ends further from the pictures
     * than this stopped early, as it does in a recording the microphone is taken from.
     */
    private static final long END_TOLERANCE_MILLIS = 1_250;

    /** How long a written recording is given to let the microphone go. */
    private static final long RELEASE_MILLIS = 5_000;

    @Parameterized.Parameters(name = "{0}, renderer {1}")
    public static Collection<Object[]> backends() {
        List<Object[]> cases = new ArrayList<>();
        for (CameraView.Backend backend : Arrays.asList(CameraView.Backend.CAMERA2,
                CameraView.Backend.CAMERA_X, CameraView.Backend.LEGACY)) {
            cases.add(new Object[] {backend, false});
            cases.add(new Object[] {backend, true});
        }
        return cases;
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend backend;

    /** Whether the frames go through a caller's renderer, which draws the camera frame. */
    private final boolean drawn;

    public RecordingSoundDeviceTest(@NonNull CameraView.Backend backend, boolean drawn) {
        this.backend = backend;
        this.drawn = drawn;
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

    @Test
    public void everyRecordingHasSoundAndLetsTheMicrophoneGo() throws Exception {
        int cycles = Integer.parseInt(InstrumentationRegistry.getArguments()
                .getString("recordingCycles", "2"));
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setFlash(CameraView.Flash.OFF);
                camera.setShutterSoundEnabled(false);
                camera.setVideoConfirmationEnabled(false);
                // Cropped to the view, as CameraX's own processor was asked to crop it.
                camera.setAspectRatio(CameraView.AspectRatio.VIEW);
                if (drawn) {
                    camera.setFrameRenderer(frame -> {
                        frame.drawCameraFrame();
                        return true;
                    });
                }
                if (!camera.isOpen()) {
                    camera.open();
                }
            });
            assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                    waitFor(scenario, activity -> activity.getCameraView().isOpen()));
            SystemClock.sleep(SETTLE_MILLIS);
            int sessionsBefore = audioSessions();
            // Both are held to account once every recording is in, so that one file does not hide
            // what the ones after it did.
            List<String> keptMicrophone = new ArrayList<>();
            List<String> offTime = new ArrayList<>();
            for (int cycle = 1; cycle <= cycles; cycle++) {
                String what = String.format(Locale.US, "%s recording %d of %d%s", backend,
                        cycle, cycles, drawn ? " through a renderer" : "");
                assertTrue("the camera did not open for " + what,
                        waitFor(scenario, activity -> activity.getCameraView().isOpen()
                                && !activity.getCameraView().isRecording()));
                long[] wallMillis = new long[1];
                File file = record(scenario, cycle, wallMillis);
                Tracks tracks = Tracks.of(file);
                Log.i(TAG, what + ": " + tracks.describe(wallMillis[0]));
                assertTrue(what + " has no sound: " + tracks.describe(wallMillis[0]),
                        tracks.audio.length > 0);
                assertTrue(what + " has no pictures", tracks.video.length >= 2);
                long videoStart = tracks.video[0] / 1000;
                long videoEnd = tracks.video[tracks.video.length - 1] / 1000;
                long audioStart = tracks.audio[0] / 1000;
                long audioEnd = tracks.audio[tracks.audio.length - 1] / 1000;
                if (Math.abs(audioStart - videoStart) > START_TOLERANCE_MILLIS) {
                    offTime.add(what + ": sound starts " + (audioStart - videoStart)
                            + " ms from the pictures");
                }
                if (Math.abs(audioEnd - videoEnd) > END_TOLERANCE_MILLIS) {
                    offTime.add(what + ": sound ends " + (audioEnd - videoEnd)
                            + " ms from the pictures");
                }
                // Frames on the camera's own clock span no more time than passed recording.
                if (videoEnd - videoStart > wallMillis[0] + 500) {
                    offTime.add(what + ": " + (videoEnd - videoStart) + " ms of pictures from a"
                            + " recording that ran " + wallMillis[0] + " ms");
                }
                assertTrue(file.delete() || !file.exists());
                int sessions = awaitAudioSessionsAtMost(sessionsBefore);
                Log.i(TAG, what + ": " + sessions + " audio sessions held, " + sessionsBefore
                        + " before the first");
                if (sessions > sessionsBefore) {
                    keptMicrophone.add(what + " kept the microphone: " + sessions
                            + " audio sessions, " + sessionsBefore + " before the first");
                }
            }
            assertTrue(String.join("; ", keptMicrophone), keptMicrophone.isEmpty());
            assertTrue(String.join("; ", offTime), offTime.isEmpty());
        }
    }

    /**
     * Waits for this process to hold no more audio sessions than the given number, and returns
     * how many it holds, which is more than that if it never comes down.
     */
    private static int awaitAudioSessionsAtMost(int most) throws Exception {
        long deadline = SystemClock.uptimeMillis() + RELEASE_MILLIS;
        int sessions = audioSessions();
        while (sessions > most && SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(250);
            sessions = audioSessions();
        }
        return sessions;
    }

    /**
     * How many audio sessions this process holds, from the audio server's own list. An
     * {@code AudioRecord} that is never released keeps one.
     */
    private static int audioSessions() throws Exception {
        String pid = Integer.toString(Process.myPid());
        int count = 0;
        boolean inList = false;
        for (String line : HdrDeviceEvidence.shell("dumpsys media.audio_flinger").split("\n")) {
            if (line.startsWith("Global session refs:")) {
                inList = true;
                continue;
            }
            if (!inList) {
                continue;
            }
            // "  session  cnt     pid    uid  name", then one row per session.
            String[] columns = line.trim().split("\\s+");
            if (columns.length >= 3 && columns[0].equals("session")) {
                continue;
            }
            if (columns.length < 3 || !columns[0].matches("\\d+")) {
                break;
            }
            if (columns[2].equals(pid)) {
                count++;
            }
        }
        return count;
    }

    /** Records one file, and how long it ran by the wall clock into {@code wallMillis[0]}. */
    @NonNull
    private File record(@NonNull ActivityScenario<CameraTestActivity> scenario, int cycle,
            @NonNull long[] wallMillis) throws Exception {
        File file = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getCacheDir(), String.format(Locale.US, "sound-%s-%d.mp4",
                backend.name().toLowerCase(Locale.US), cycle));
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> saved = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                @Override public void onVideoConfirmation() {}

                @Override public void onVideoCaptured(File captured) {
                    saved.set(captured);
                    finished.countDown();
                }

                @Override public void onFailure() {
                    finished.countDown();
                }
            });
            camera.startRecording(file);
        });
        long startedAt = SystemClock.elapsedRealtime();
        assertTrue("the recording did not start",
                waitFor(scenario, activity -> activity.getCameraView().isRecording()));
        SystemClock.sleep(RECORDING_MILLIS);
        scenario.onActivity(activity -> activity.getCameraView().stopRecording());
        wallMillis[0] = SystemClock.elapsedRealtime() - startedAt;
        assertTrue("the recording never finished",
                finished.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
        assertNotNull(backend + " failed to record", saved.get());
        return saved.get();
    }

    private static boolean waitFor(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull Predicate<CameraTestActivity> condition) throws InterruptedException {
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS;
        while (SystemClock.uptimeMillis() < deadline) {
            AtomicBoolean met = new AtomicBoolean();
            scenario.onActivity(activity -> met.set(condition.test(activity)));
            if (met.get()) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    /** Every sample's time in a file's video and audio tracks, sorted, in microseconds. */
    private static final class Tracks {
        /** The video samples' times. */
        final long[] video;
        /** The audio samples' times; none without sound. */
        final long[] audio;

        private Tracks(@NonNull long[] video, @NonNull long[] audio) {
            this.video = video;
            this.audio = audio;
        }

        @NonNull
        static Tracks of(@NonNull File file) throws Exception {
            return new Tracks(times(file, "video/"), times(file, "audio/"));
        }

        /** The times of the first track whose type starts with the prefix, or none. */
        @NonNull
        private static long[] times(@NonNull File file, @NonNull String prefix) throws Exception {
            MediaExtractor extractor = new MediaExtractor();
            try {
                extractor.setDataSource(file.getAbsolutePath());
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith(prefix)) {
                        extractor.selectTrack(i);
                        long[] times = new long[256];
                        int count = 0;
                        long time;
                        while ((time = extractor.getSampleTime()) >= 0) {
                            if (count == times.length) {
                                times = Arrays.copyOf(times, count * 2);
                            }
                            times[count++] = time;
                            extractor.advance();
                        }
                        long[] sorted = Arrays.copyOf(times, count);
                        Arrays.sort(sorted);
                        return sorted;
                    }
                }
                return new long[0];
            } finally {
                extractor.release();
            }
        }

        /** Frames, the ones that look lost, the longest gap, and sound against pictures. */
        @NonNull
        String describe(long wallMillis) {
            if (video.length < 2) {
                return video.length + " frames, " + audio.length + " sound samples";
            }
            long[] intervals = new long[video.length - 1];
            for (int i = 1; i < video.length; i++) {
                intervals[i - 1] = video[i] - video[i - 1];
            }
            long[] byLength = intervals.clone();
            Arrays.sort(byLength);
            long median = Math.max(1, byLength[byLength.length / 2]);
            long lost = 0;
            for (long interval : intervals) {
                lost += Math.max(0, Math.round((double) interval / median) - 1);
            }
            long spanMillis = (video[video.length - 1] - video[0]) / 1000;
            String sound = audio.length == 0 ? "no sound"
                    : String.format(Locale.US, "sound from %+d ms to %+d ms of the pictures",
                            (audio[0] - video[0]) / 1000,
                            (audio[audio.length - 1] - video[video.length - 1]) / 1000);
            return String.format(Locale.US, "%d frames over %d ms (%.1f fps), about %d lost,"
                            + " longest gap %d ms, %s, %d sound samples, %d ms of wall clock",
                    video.length, spanMillis, (video.length - 1) * 1000f / Math.max(1, spanMillis),
                    lost, byLength[byLength.length - 1] / 1000, sound, audio.length, wallMillis);
        }
    }
}
