package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.camera.camera2.compat.quirk.DeviceQuirks;
import androidx.camera.camera2.compat.quirk.ExtraSupportedSurfaceCombinationsQuirk;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FrameStream;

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
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Frame analysis started during a recording, through the real pipeline, on each backend and lens.
 * The frames come while the recording runs, and the recording goes on into one file, at its size
 * and frame rate, for as long as it ran, with no gap in its frames longer than a lens switch
 * leaves. On Camera2 and CameraX the analysis used to wait for the recording to end (#745).
 * CameraX still waits on a device it holds the frames beside a recording on only by sharing a
 * stream, which it can't start under a running recording; there the recording goes on untouched
 * and the frames come once it ends. A recording in a shape of its own, which the back camera
 * writes straight into the recorder, is checked as well as one in the view's.
 *
 * <p>The recordings are read back with the platform's demuxer and deleted: nothing they show is
 * kept.</p>
 */
@RunWith(Parameterized.class)
public final class AnalysisDuringRecordingDeviceTest {
    private static final String TAG = "AnalysisDuringRecording";

    /** Long enough for a camera to open, converge and deliver, or a recording to report. */
    private static final long TIMEOUT_SECONDS = 30;

    /** How long the recording runs before and after the analysis is asked for. */
    private static final long RECORD_MILLIS = 2_500;

    /**
     * How long the first frames may take to come on a phone: the camera's session is built again
     * beside the recording, which takes about as long as a lens switch, 0.8 to 0.9 s for CameraX on
     * a Galaxy S25 Ultra.
     */
    private static final long FRAMES_MILLIS = 5_000;

    /** The same on an emulator, whose emulated cameras configure slowly. */
    private static final long EMULATOR_FRAMES_MILLIS = 10_000;

    /** How many frames count as the analysis running, rather than one frame left over. */
    private static final int FRAMES = 10;

    /**
     * The least share of a recording's frame rate without analysis that one beside it keeps: a
     * camera may drop to 24 fps in dim light, which is not a frame lost to the analysis.
     */
    private static final double MIN_FRAME_RATE_SHARE = 0.75;

    /**
     * The longest gap allowed between two of the recording's frames on a phone, in microseconds:
     * a lens switch's, which builds the camera's session again under the recording as the
     * analysis does (LensSwitchRecordingDeviceTest).
     */
    private static final long MAX_GAP_US = 2_500_000;

    /** The same on an emulator, whose emulated cameras open slowly. */
    private static final long MAX_EMULATOR_GAP_US = 5_000_000;

    /**
     * How far into a recording its frame rate is measured from, in microseconds: a camera's
     * first frames into an encoder can come unevenly while it settles.
     */
    private static final long SETTLE_US = 500_000;

    /**
     * How much shorter than the time it ran a recording's frames may span on a phone, in
     * microseconds: the camera's first frame comes a little after the file has its first bytes,
     * and its last a frame before the stop.
     */
    private static final long MAX_SHORTFALL_US = 1_000_000;

    /** The same on an emulator, whose emulated cameras deliver their first frames slowly. */
    private static final long MAX_EMULATOR_SHORTFALL_US = 2_000_000;

    @Parameterized.Parameters(name = "{0}-{1}")
    public static Collection<Object[]> backendsAndLenses() {
        List<Object[]> parameters = new ArrayList<>();
        for (CameraView.Backend backend : new CameraView.Backend[] {CameraView.Backend.CAMERA2,
                CameraView.Backend.CAMERA_X, CameraView.Backend.LEGACY}) {
            for (CameraView.LensFacing lens : new CameraView.LensFacing[] {
                    CameraView.LensFacing.BACK, CameraView.LensFacing.FRONT}) {
                parameters.add(new Object[] {backend, lens});
            }
        }
        return parameters;
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend mBackend;

    /** The lens recorded with. */
    private final CameraView.LensFacing mLens;

    /** The recordings this test made, deleted after it. */
    private final List<File> mFiles = new ArrayList<>();

    public AnalysisDuringRecordingDeviceTest(@NonNull CameraView.Backend backend,
            @NonNull CameraView.LensFacing lens) {
        mBackend = backend;
        mLens = lens;
    }

    @Before
    public void setUp() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeTheBackendCanRecord(mBackend);
        DeviceState.assumeYuvBuffersWork();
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
     * Frames asked for during a recording come while it runs, and the recording runs on through
     * the frames joining it into one file that plays from its start to past the analysis, at the
     * size a recording without them has and the frame rate it had before them.
     */
    @Test
    public void framesAskedForDuringARecordingComeWhileItRuns() throws Exception {
        askForFramesDuringARecording(null);
    }

    /**
     * The same in a shape of the recording's own, which on the back lens has the camera write the
     * recording straight into the recorder on Camera2 and CameraX, so nothing of ours draws it.
     */
    @Test
    public void framesAskedForDuringARecordingInAShapeOfItsOwnComeWhileItRuns() throws Exception {
        askForFramesDuringARecording(CameraView.AspectRatio.RATIO_16_9);
    }

    /**
     * Records alone, then records again and asks for frames partway, and checks they come while
     * the recording runs on unchanged.
     *
     * @param aspectRatio the recording's shape, or null for the view's
     */
    private void askForFramesDuringARecording(@Nullable CameraView.AspectRatio aspectRatio)
            throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            Session session = open(scenario);
            if (aspectRatio != null) {
                onMain(() -> session.camera.setAspectRatio(aspectRatio));
                assertTrue(name() + " never opened in " + aspectRatio,
                        waitFor(session.camera::isOpen));
            }
            Tracks alone = record(session);
            startRecording(session);
            SystemClock.sleep(RECORD_MILLIS);

            Frames frames = new Frames();
            long askedAt = SystemClock.elapsedRealtime();
            assertTrue(name() + " would not analyze frames during the recording",
                    onMain(() -> session.camera.startFrameAnalysis(frames, params())));
            long allowed = DeviceState.isEmulator() ? EMULATOR_FRAMES_MILLIS : FRAMES_MILLIS;
            if (framesWaitForTheRecording()) {
                SystemClock.sleep(RECORD_MILLIS);
                assertTrue(name() + " stopped recording for the frames",
                        onMain(session.camera::isRecording));
                assertEquals(name() + " analyzed frames during the recording, which it holds"
                        + " beside one only shared", 0, frames.count.get());
                File saved = stop(session);
                long stoppedAt = SystemClock.elapsedRealtime();
                assertTrue(name() + " analyzed " + frames.count.get() + " frames in the " + allowed
                        + " ms after the recording ended", frames.await(FRAMES, allowed));
                long firstMillis = frames.firstAt.get() - stoppedAt;
                onMain(session.camera::stopFrameAnalysis);
                onMain(session.camera::close);

                Tracks tracks = Tracks.of(saved);
                Log.i(TAG, String.format(Locale.US, "PROOF %s waited firstFrameAfterStopMs=%d %s",
                        name(), firstMillis, tracks));
                assertTrue(name() + " recorded no frames: " + tracks,
                        tracks.frames.size() > FRAMES);
                long maxGap = DeviceState.isEmulator() ? MAX_EMULATOR_GAP_US : MAX_GAP_US;
                assertTrue(name() + " left a " + tracks.largestGap() / 1_000 + " ms gap: "
                        + tracks, tracks.largestGap() <= maxGap);
                return;
            }
            boolean came = frames.await(FRAMES, allowed);
            boolean recording = onMain(session.camera::isRecording);
            long firstMillis = frames.firstAt.get() == 0 ? -1 : frames.firstAt.get() - askedAt;
            assertTrue(name() + " stopped recording for the frames", recording);
            assertTrue(name() + " analyzed " + frames.count.get() + " frames in the " + allowed
                    + " ms after they were asked for during a recording", came);

            SystemClock.sleep(RECORD_MILLIS);
            assertTrue(name() + " stopped recording", onMain(session.camera::isRecording));
            int during = frames.count.get();
            long recordedUs = (SystemClock.elapsedRealtime() - session.startedAt) * 1_000;
            File saved = stop(session);
            onMain(session.camera::stopFrameAnalysis);
            onMain(session.camera::close);

            Tracks tracks = Tracks.of(saved);
            long askedAtUs = (askedAt - session.startedAt) * 1_000;
            long firstFrameUs = (frames.firstAt.get() - session.startedAt) * 1_000;
            double before = tracks.framesPerSecondBetween(SETTLE_US, askedAtUs);
            double beside = tracks.framesPerSecondBetween(firstFrameUs, Long.MAX_VALUE);
            long maxGap = DeviceState.isEmulator() ? MAX_EMULATOR_GAP_US : MAX_GAP_US;
            // The frames the file would hold at the rate it had before the analysis, over the
            // time it covers less the one gap a session built again under it may leave.
            double expectedFrames = before * Math.max(0, tracks.end()
                    - Math.min(tracks.largestGap(), maxGap)) / 1e6;
            Log.i(TAG, String.format(Locale.US, "PROOF %s shape=%s firstFrameMs=%d analyzed=%d"
                            + " askedAtMs=%d gapAtAskMs=%d fpsBefore=%.1f fpsBeside=%.1f"
                            + " recordedMs=%d expectedFrames=%.0f alone=[%s] %s",
                    name(), aspectRatio == null ? "view" : aspectRatio, firstMillis, during,
                    askedAtUs / 1_000, tracks.largestGapAfter(askedAtUs - 1_000_000) / 1_000,
                    before, beside, recordedUs / 1_000, expectedFrames, alone, tracks));
            // The file runs as long as the recording did, rather than ending where the frames
            // joined it with the recording still running.
            long shortfall = DeviceState.isEmulator()
                    ? MAX_EMULATOR_SHORTFALL_US : MAX_SHORTFALL_US;
            assertTrue(name() + " recorded " + tracks.end() / 1_000 + " ms of the "
                            + recordedUs / 1_000 + " ms it ran: " + tracks,
                    tracks.end() >= recordedUs - shortfall);
            assertTrue(name() + " kept " + tracks.frames.size() + " of the "
                            + String.format(Locale.US, "%.0f", expectedFrames)
                            + " frames it had time for: " + tracks,
                    tracks.frames.size() >= expectedFrames * MIN_FRAME_RATE_SHARE);
            assertEquals(name() + " recorded frames of another size beside the analysis",
                    alone.width + "x" + alone.height, tracks.width + "x" + tracks.height);
            assertTrue(name() + " recorded " + String.format(Locale.US, "%.1f", beside)
                            + " fps beside the analysis, against " + String.format(Locale.US,
                            "%.1f", before) + " before it: " + tracks,
                    beside >= before * MIN_FRAME_RATE_SHARE);
            assertTrue(name() + " recorded no frames: " + tracks, tracks.frames.size() > FRAMES);
            assertTrue(name() + " left a " + tracks.largestGap() / 1_000 + " ms gap: " + tracks,
                    tracks.largestGap() <= maxGap);
            // One recording from start to end, rather than one started over the file as the
            // frames joined: it runs past the frames, and half the time recorded after them.
            assertTrue(name() + " ended the recording at " + tracks.end() / 1_000 + " ms, short"
                            + " of " + (askedAtUs / 1_000 + RECORD_MILLIS / 2) + ": " + tracks,
                    tracks.end() >= askedAtUs + RECORD_MILLIS * 1_000 / 2);
        }
    }

    /**
     * A recording with frames analyzed beside it keeps the frame size and rate of one without, on
     * the same camera before and after it. Its bytes are logged, not judged: they follow what the
     * camera sees, and on a still, dark scene they fall to a tenth from one recording to the next
     * with no analysis at all. On Camera2 and CameraX a recording wrote about half the bytes a
     * second while frames were analyzed (#749); these show whether frames went missing or the
     * frames shrank.
     */
    @Test
    public void aRecordingBesideAnalysisKeepsItsSizeAndFrameRate() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            Session session = open(scenario);
            Tracks alone = record(session);

            Frames frames = new Frames();
            assertTrue(onMain(() -> session.camera.startFrameAnalysis(frames, params())));
            assertTrue(name() + " analyzed no frames",
                    frames.await(FRAMES, TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS)));
            int before = frames.count.get();
            Tracks beside = record(session);
            int analyzed = frames.count.get() - before;
            onMain(session.camera::stopFrameAnalysis);

            Tracks after = record(session);
            onMain(session.camera::close);

            Log.i(TAG, "MEASURE " + name() + " alone " + alone.measures());
            Log.i(TAG, "MEASURE " + name() + " beside " + analyzed + " analyzed "
                    + beside.measures());
            Log.i(TAG, "MEASURE " + name() + " after " + after.measures());
            assertEquals(name() + " recorded frames of another size beside the analysis",
                    alone.width + "x" + alone.height, beside.width + "x" + beside.height);
            assertTrue(name() + " dropped frames beside the analysis: " + beside + ", against "
                            + alone + " without",
                    beside.framesPerSecond() >= alone.framesPerSecond() * MIN_FRAME_RATE_SHARE);
        }
    }

    /** Records for twice {@link #RECORD_MILLIS}, and reads the recording back. */
    @NonNull
    private Tracks record(@NonNull Session session) throws Exception {
        startRecording(session);
        SystemClock.sleep(2 * RECORD_MILLIS);
        return Tracks.of(stop(session));
    }

    /** What the analysis asks for: a small YUV frame, as a detector does. */
    @NonNull
    private static FrameStream.Params params() {
        return new FrameStream.Params().setMaxSize(new Size(640, 480));
    }

    /**
     * Whether frames asked for during a recording wait for it to end: on CameraX, on a device it
     * adds no combination of a preview, a recording and frames to analyze for, which it then
     * holds only by sharing a stream between the preview and the recording.
     */
    private boolean framesWaitForTheRecording() {
        return mBackend == CameraView.Backend.CAMERA_X
                && DeviceQuirks.INSTANCE.get(ExtraSupportedSurfaceCombinationsQuirk.class) == null;
    }

    /** The backend and lens, for messages. */
    @NonNull
    private String name() {
        return mBackend + "-" + mLens;
    }

    /** Launches the camera on the lens under test and waits for it to open. */
    @NonNull
    private Session open(@NonNull ActivityScenario<CameraTestActivity> scenario) {
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> held.set(activity.getCameraView()));
        Session session = new Session(held.get());
        onMain(() -> {
            CameraView camera = session.camera;
            // The flash would light the room for every recording.
            DeviceState.turnTheFlashOff(camera);
            // A recording's start and stop tones, where the law does not require them.
            camera.setShutterSoundEnabled(false);
            camera.setOnVideoCapturedListener(session);
            if (!camera.isOpen()) {
                camera.open();
            }
        });
        assertTrue(name() + " never opened: " + DeviceState.whyTheCameraMightNotOpen(),
                waitFor(session.camera::isOpen));
        Assume.assumeTrue("this device has no " + mLens + " camera",
                onMain(() -> session.camera.hasCamera(mLens)));
        onMain(() -> session.camera.setLensFacing(mLens));
        assertTrue(name() + " never went to the lens", waitFor(() ->
                session.camera.isOpen() && session.camera.getLensFacing() == mLens));
        return session;
    }

    /** Starts a recording into a new file, and waits for its first bytes. */
    private void startRecording(@NonNull Session session) throws Exception {
        File file = File.createTempFile("analyzed", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        mFiles.add(file);
        session.reset();
        onMain(() -> session.camera.startRecording(file));
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (file.length() == 0 && SystemClock.uptimeMillis() < deadline) {
            assertTrue(name() + " stopped recording before writing anything",
                    onMain(session.camera::isRecording));
            Thread.sleep(50);
        }
        assertTrue(name() + " never wrote the recording", file.length() > 0);
        session.startedAt = SystemClock.elapsedRealtime();
    }

    /** Stops the recording and returns the file it reported. */
    @NonNull
    private File stop(@NonNull Session session) throws Exception {
        onMain(session.camera::stopRecording);
        assertTrue(name() + " never reported the recording",
                session.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        File saved = session.saved.get();
        assertNotNull(name() + " reported a failure for the recording", saved);
        return saved;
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

    /** The camera on screen, and what it has reported of the latest recording. */
    private static final class Session implements CameraView.OnVideoCapturedListener {
        /** The camera on screen. */
        final CameraView camera;
        /** Counted down once the latest recording has reported, either way. */
        volatile CountDownLatch finished = new CountDownLatch(1);
        /** The file the latest recording reported, or null for a failure. */
        final AtomicReference<File> saved = new AtomicReference<>();
        /**
         * When the latest recording's file was first written to, on the elapsed-realtime clock:
         * about when its clock starts.
         */
        long startedAt;

        Session(@NonNull CameraView camera) {
            this.camera = camera;
        }

        /** Forgets the last recording's report, for a new one. */
        void reset() {
            finished = new CountDownLatch(1);
            saved.set(null);
        }

        @Override public void onVideoConfirmation() {}

        @Override public void onVideoCaptured(File file) {
            saved.set(file);
            finished.countDown();
        }

        @Override public void onFailure() {
            finished.countDown();
        }
    }

    /** Counts the frames analyzed, and when the first came. */
    private static final class Frames implements FrameStream.Analyzer {
        /** How many frames have been analyzed. */
        final AtomicInteger count = new AtomicInteger();
        /** When the first came, on the elapsed-realtime clock, or 0 before it has. */
        final AtomicLong firstAt = new AtomicLong();

        @Override
        public void onFrame(@NonNull FrameStream.Frame frame) {
            // Reading a plane is what fails on a buffer that cannot be locked.
            frame.getImage().getPlanes()[0].getBuffer().get(0);
            firstAt.compareAndSet(0, SystemClock.elapsedRealtime());
            count.incrementAndGet();
        }

        /** Waits for this many frames, for up to the time given, and says whether they came. */
        boolean await(int frames, long millis) {
            long deadline = SystemClock.uptimeMillis() + millis;
            while (count.get() < frames && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(20);
            }
            return count.get() >= frames;
        }
    }

    /** A recording's video track: its frames' times and sizes, and its format. */
    private static final class Tracks {
        /** Each frame's time, in microseconds, in order. */
        final List<Long> frames = new ArrayList<>();
        /** The encoded bytes of every frame together. */
        long frameBytes;
        /** How many frames are sync frames. */
        int syncFrames;
        /** The frames' size, as the track's format gives it. */
        int width;
        /** The frames' height. */
        int height;
        /** The bit rate the track's format gives, or -1 where it gives none. */
        int formatBitRate = -1;
        /** The whole file's size. */
        long fileBytes;

        @NonNull
        static Tracks of(@NonNull File file) throws Exception {
            Tracks tracks = new Tracks();
            tracks.fileBytes = file.length();
            MediaExtractor extractor = new MediaExtractor();
            try {
                extractor.setDataSource(file.getAbsolutePath());
                int videoTracks = 0;
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    MediaFormat format = extractor.getTrackFormat(i);
                    String mime = format.getString(MediaFormat.KEY_MIME);
                    if (mime == null || !mime.startsWith("video/")) {
                        continue;
                    }
                    videoTracks++;
                    tracks.width = format.getInteger(MediaFormat.KEY_WIDTH);
                    tracks.height = format.getInteger(MediaFormat.KEY_HEIGHT);
                    if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        tracks.formatBitRate = format.getInteger(MediaFormat.KEY_BIT_RATE);
                    }
                    extractor.selectTrack(i);
                    extractor.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                    while (extractor.getSampleTime() >= 0) {
                        tracks.frames.add(extractor.getSampleTime());
                        tracks.frameBytes += Math.max(extractor.getSampleSize(), 0);
                        if ((extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            tracks.syncFrames++;
                        }
                        extractor.advance();
                    }
                    extractor.unselectTrack(i);
                }
                assertEquals("one video track", 1, videoTracks);
            } finally {
                extractor.release();
            }
            Collections.sort(tracks.frames);
            return tracks;
        }

        /** The longest time between two frames. */
        long largestGap() {
            return largestGapAfter(Long.MIN_VALUE);
        }

        /** The longest time between two frames, the later of them timed after the time given. */
        long largestGapAfter(long fromUs) {
            long gap = 0;
            for (int i = 1; i < frames.size(); i++) {
                if (frames.get(i) >= fromUs) {
                    gap = Math.max(gap, frames.get(i) - frames.get(i - 1));
                }
            }
            return gap;
        }

        /** The time from the first frame to the last. */
        long end() {
            return frames.isEmpty() ? 0 : frames.get(frames.size() - 1) - frames.get(0);
        }

        /** The frames recorded each second, from the first frame to the last. */
        double framesPerSecond() {
            return frames.size() < 2 ? 0 : (frames.size() - 1) / (Math.max(end(), 1) / 1e6);
        }

        /**
         * The frames recorded each second from one time to another, in microseconds from the
         * first frame, measured from the first frame in that time to the last.
         */
        double framesPerSecondBetween(long fromUs, long toUs) {
            if (frames.isEmpty()) {
                return 0;
            }
            long start = frames.get(0);
            long first = -1;
            long last = -1;
            int count = 0;
            for (long frame : frames) {
                long at = frame - start;
                if (at >= fromUs && at < toUs) {
                    if (first < 0) {
                        first = at;
                    }
                    last = at;
                    count++;
                }
            }
            return count < 2 ? 0 : (count - 1) / (Math.max(last - first, 1) / 1e6);
        }

        /** Every measure, for the log. */
        @NonNull
        String measures() {
            double seconds = Math.max(end(), 1) / 1e6;
            return String.format(Locale.US, "size=%dx%d frames=%d lengthMs=%d fps=%.1f"
                            + " largestGapMs=%d syncFrames=%d videoBytes=%d bytesPerFrame=%d"
                            + " videoKbps=%d fileBytes=%d formatBitRate=%d",
                    width, height, frames.size(), end() / 1_000, framesPerSecond(),
                    largestGap() / 1_000, syncFrames, frameBytes,
                    frames.isEmpty() ? 0 : frameBytes / frames.size(),
                    Math.round(frameBytes * 8 / seconds / 1_000), fileBytes, formatBitRate);
        }

        @NonNull
        @Override
        public String toString() {
            return String.format(Locale.US, "%dx%d, %d frames over %d ms, largest gap %d ms",
                    width, height, frames.size(), end() / 1_000, largestGap() / 1_000);
        }
    }
}
