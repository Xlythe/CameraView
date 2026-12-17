package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.camera.core.Preview;
import androidx.camera.video.VideoCapture;
import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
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
import java.lang.reflect.Field;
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

    /**
     * How far either side of when a switch was asked for and said done its gap is looked for:
     * the file's clock starts up to about this long after the recording was asked for.
     */
    private static final long SWITCH_WINDOW_MILLIS = 1_500;

    /**
     * How far past the switch an emulator's carried file has to run: see
     * {@link #assertBothStretches}.
     */
    private static final long EMULATOR_PAST_SWITCH_MILLIS = 1_000;

    /** Long enough for exposure and white balance to settle before a stretch is compared. */
    private static final long SETTLE_MILLIS = 1_500;

    /** How far before the end of a stretch its frame is read back, after its preview is taken. */
    private static final long COMPARE_MARGIN_MILLIS = 500;

    /**
     * How many times faster than it happened a carried time-lapse plays: the lowest speed, which
     * keeps the most frames in each camera's stretch to count and compare.
     */
    private static final int TIME_LAPSE_SPEED = 2;

    /** What a carried recording draws into its file, beside its shape. */
    private enum Kind {
        /** Every frame, as the camera took it. */
        PLAIN,
        /** One frame in {@link #TIME_LAPSE_SPEED}, played back that many times as fast. */
        TIME_LAPSE,
        /** Every frame, drawn by a renderer of the app's that leaves the colours as they are. */
        DRAWN,
        /** Every frame, in HDR: HLG, in HEVC Main 10. */
        HDR,
        /** In HDR, drawn by the library's own filter, which draws HLG. */
        HDR_DRAWN,
        /** Every frame, with stabilization on. */
        STEADY,
        /**
         * Every frame, with stabilization on, drawn by CameraX into the library's own encoder, as
         * a recording whose size the other camera can't record is: forced, since this phone's
         * cameras may record alike.
         */
        OWN;

        /** Whether this kind is recorded in HDR. */
        boolean isHdr() {
            return this == HDR || this == HDR_DRAWN;
        }

        /** Whether a renderer draws this kind's frames. */
        boolean isDrawn() {
            return this == DRAWN || this == HDR_DRAWN;
        }
    }

    /** The grid the frames are compared at, coarse enough that two captures of a scene agree. */
    private static final int GRID = 16;

    /** How much better the closer of the two must correlate before the scene decides anything. */
    private static final double DECISIVE_MARGIN = 0.15;

    /** How well the closer of the two must correlate before they count as the same scene. */
    private static final double SAME_SCENE = 0.5;

    /**
     * The longest gap allowed in a carried recording's sound, in microseconds: the microphone
     * runs on through the switch, so its samples keep coming at their own pace.
     */
    private static final long MAX_AUDIO_GAP_US = 200_000;

    /**
     * How much shorter than the time recorded a phone's file may be: its clock starts a little
     * after the file is first written, and the last frames are still on their way at the stop.
     */
    private static final long MAX_SHORTFALL_MILLIS = 1_000;

    /**
     * The share of the frames the time recorded had room for, at the rate before the switch,
     * that a phone's file has to keep, less the gap at the switch. A recording the next camera
     * never fed keeps far fewer.
     */
    private static final double MIN_FRAMES_KEPT = 0.75;

    /**
     * The fewest frames a second a phone's recording of ours may run at on either camera: a 30
     * fps profile's, less a margin for the frames around the switch.
     */
    private static final double MIN_OWN_FPS = 25;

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
            assertPlays(saved, live ? session : null);
            awaitLens(session.camera, CameraView.LensFacing.FRONT);

            onMain(session.camera::close);
            session.reopen();
            assertEquals(CameraView.LensFacing.FRONT, onMain(session.camera::getLensFacing));
            startRecording(session);
            SystemClock.sleep(RECORD_MILLIS);
            assertPlays(stop(session), null);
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

            assertPlays(stop(session), live ? session : null);
            awaitLens(session.camera, CameraView.LensFacing.FRONT);
            scenario.onActivity(activity -> activity.setRequestedOrientation(
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED));
            onMain(session.camera::close);
        }
    }

    /** A recording carried from the back camera to the front, measured: see {@link #carry}. */
    @Test
    public void aRecordingCarriedFromTheBackToTheFront() throws Exception {
        carry(CameraView.LensFacing.BACK, CameraView.LensFacing.FRONT);
    }

    /** And from the front camera to the back. */
    @Test
    public void aRecordingCarriedFromTheFrontToTheBack() throws Exception {
        carry(CameraView.LensFacing.FRONT, CameraView.LensFacing.BACK);
    }

    /**
     * A 16:9 recording carried from the back camera to the front. The back camera's frames need
     * no cut or mirror there, which is where Camera2 used to have the camera write the recorder
     * and then hand it to a renderer at the switch.
     */
    @Test
    public void aRecordingInAShapeOfItsOwnCarriedFromTheBackToTheFront() throws Exception {
        carry(CameraView.LensFacing.BACK, CameraView.LensFacing.FRONT,
                CameraView.AspectRatio.RATIO_16_9);
    }

    /** And from the front camera to the back. */
    @Test
    public void aRecordingInAShapeOfItsOwnCarriedFromTheFrontToTheBack() throws Exception {
        carry(CameraView.LensFacing.FRONT, CameraView.LensFacing.BACK,
                CameraView.AspectRatio.RATIO_16_9);
    }

    /**
     * A time-lapse carried from the back camera to the front: one file, on one schedule, that
     * goes on through the switch at the time-lapse's pace.
     */
    @Test
    public void aTimeLapseCarriedFromTheBackToTheFront() throws Exception {
        carry(CameraView.LensFacing.BACK, CameraView.LensFacing.FRONT, null, Kind.TIME_LAPSE);
    }

    /** And from the front camera to the back. */
    @Test
    public void aTimeLapseCarriedFromTheFrontToTheBack() throws Exception {
        carry(CameraView.LensFacing.FRONT, CameraView.LensFacing.BACK, null, Kind.TIME_LAPSE);
    }

    /** A recording whose frames a renderer draws, carried from the back camera to the front. */
    @Test
    public void aDrawnRecordingCarriedFromTheBackToTheFront() throws Exception {
        carry(CameraView.LensFacing.BACK, CameraView.LensFacing.FRONT, null, Kind.DRAWN);
    }

    /** And from the front camera to the back. */
    @Test
    public void aDrawnRecordingCarriedFromTheFrontToTheBack() throws Exception {
        carry(CameraView.LensFacing.FRONT, CameraView.LensFacing.BACK, null, Kind.DRAWN);
    }

    /** An HDR recording, carried from the back camera to the front, into one HLG file. */
    @Test
    public void anHdrRecordingCarriedFromTheBackToTheFront() throws Exception {
        carry(CameraView.LensFacing.BACK, CameraView.LensFacing.FRONT, null, Kind.HDR);
    }

    /** And from the front camera to the back. */
    @Test
    public void anHdrRecordingCarriedFromTheFrontToTheBack() throws Exception {
        carry(CameraView.LensFacing.FRONT, CameraView.LensFacing.BACK, null, Kind.HDR);
    }

    /** An HDR recording the library's filter draws, carried from the back camera to the front. */
    @Test
    public void aDrawnHdrRecordingCarriedFromTheBackToTheFront() throws Exception {
        carry(CameraView.LensFacing.BACK, CameraView.LensFacing.FRONT, null, Kind.HDR_DRAWN);
    }

    /** And from the front camera to the back. */
    @Test
    public void aDrawnHdrRecordingCarriedFromTheFrontToTheBack() throws Exception {
        carry(CameraView.LensFacing.FRONT, CameraView.LensFacing.BACK, null, Kind.HDR_DRAWN);
    }

    /** A steadied recording, carried from the back camera to the front. */
    @Test
    public void aSteadyRecordingCarriedFromTheBackToTheFront() throws Exception {
        carry(CameraView.LensFacing.BACK, CameraView.LensFacing.FRONT, null, Kind.STEADY);
    }

    /** And from the front camera to the back. */
    @Test
    public void aSteadyRecordingCarriedFromTheFrontToTheBack() throws Exception {
        carry(CameraView.LensFacing.FRONT, CameraView.LensFacing.BACK, null, Kind.STEADY);
    }

    /**
     * On CameraX, a steadied recording drawn into the library's own encoder, carried from the
     * back camera to the front: its PROOF line is compared with the steadied one's.
     */
    @Test
    public void anOwnRecordingCarriedFromTheBackToTheFront() throws Exception {
        carry(CameraView.LensFacing.BACK, CameraView.LensFacing.FRONT, null, Kind.OWN);
    }

    /** And from the front camera to the back. */
    @Test
    public void anOwnRecordingCarriedFromTheFrontToTheBack() throws Exception {
        carry(CameraView.LensFacing.FRONT, CameraView.LensFacing.BACK, null, Kind.OWN);
    }

    /**
     * Records on one camera and switches to the other part way through, where the view says it
     * can carry the recording, and checks the one file it reports: both cameras' stretches in
     * it, the gap at the switch, sound running through it in order, and each stretch shown as
     * its camera's preview showed it, mirrored at the front.
     *
     * <p>The numbers are logged under {@value #TAG} as one PROOF line per run. Each stretch is
     * compared with the preview captured while it was recorded, the way
     * {@code FrontRecordingMirrorDeviceTest} compares a whole recording, less the system bars
     * drawn over the view; a scene that looks the same either way round decides nothing and is
     * logged as undecided.</p>
     *
     * <p>On a phone the file also has to cover the time recorded, and keep most of the frames
     * that time had room for: see {@link #assertKeptThroughout}.</p>
     */
    private void carry(@NonNull CameraView.LensFacing from, @NonNull CameraView.LensFacing to)
            throws Exception {
        carry(from, to, null);
    }

    /**
     * {@link #carry}, in the given shape.
     *
     * @param aspectRatio the recording's shape, or null for the view's
     */
    private void carry(@NonNull CameraView.LensFacing from, @NonNull CameraView.LensFacing to,
            @Nullable CameraView.AspectRatio aspectRatio) throws Exception {
        carry(from, to, aspectRatio, Kind.PLAIN);
    }

    /**
     * {@link #carry}, in the given shape, of the given kind of recording. Where the backend can
     * carry a plain recording, it has to carry a time-lapse and a drawn one too: what the file
     * is drawn with is ours, not the device's, to decide.
     *
     * <p>A time-lapse's file runs {@link #TIME_LAPSE_SPEED} times as fast as the time it
     * recorded, so every time measured in it is compared at that pace, and it has no sound.</p>
     *
     * @param aspectRatio the recording's shape, or null for the view's
     */
    private void carry(@NonNull CameraView.LensFacing from, @NonNull CameraView.LensFacing to,
            @Nullable CameraView.AspectRatio aspectRatio, @NonNull Kind kind) throws Exception {
        if (kind == Kind.OWN) {
            Assume.assumeTrue("only CameraX draws a recording of ours this way",
                    mBackend == CameraView.Backend.CAMERA_X);
            setOwnRecordingForced(true);
        }
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            Session session = open(scenario);
            if (aspectRatio != null) {
                onMain(() -> session.camera.setAspectRatio(aspectRatio));
            }
            Assume.assumeTrue("this device has no " + to + " camera",
                    onMain(() -> session.camera.hasCamera(to)));
            onMain(() -> session.camera.setLensFacing(from));
            awaitLens(session.camera, from);
            // A lens set reopens the camera, and a camera still reopening has nothing to carry
            // a recording on from, so it is asked once settled.
            SystemClock.sleep(SETTLE_MILLIS);
            Assume.assumeTrue(mBackend + " cannot carry a recording through a switch here",
                    onMain(session.camera::isLensSwitchWhileRecordingSupported));
            session.speed = kind == Kind.TIME_LAPSE ? TIME_LAPSE_SPEED : 1;
            if (kind != Kind.PLAIN) {
                onMain(() -> {
                    if (kind == Kind.TIME_LAPSE) {
                        session.camera.setTimeLapseSpeed(TIME_LAPSE_SPEED);
                    }
                    if (kind.isDrawn()) {
                        session.camera.setFrameRenderer(new ColorFilter(ColorMatrix.identity()));
                    }
                    if (kind.isHdr()) {
                        session.camera.setDynamicRange(CameraView.DynamicRange.HDR);
                    }
                    if (kind == Kind.STEADY || kind == Kind.OWN) {
                        session.camera.setStabilizationEnabled(true);
                    }
                });
                // A renderer, or another range, binds the camera again.
                SystemClock.sleep(SETTLE_MILLIS);
                if (kind.isHdr()) {
                    Assume.assumeTrue(mBackend + " records no HDR here",
                            onMain(() -> session.camera.isDynamicRangeSupported(
                                    CameraView.DynamicRange.HDR)));
                }
                boolean carries = onMain(session.camera::isLensSwitchWhileRecordingSupported);
                if (kind == Kind.HDR_DRAWN && mBackend == CameraView.Backend.CAMERA_X) {
                    // Written through CameraX's stream sharing, which loses the video at a
                    // switch (CameraXModule.carriesRange), so CameraX waits for it.
                    assertFalse("CAMERA_X offers to carry a drawn HDR recording", carries);
                    Assume.assumeTrue("CAMERA_X waits for a drawn HDR recording", false);
                }
                assertTrue(mBackend + " carries a plain recording but not a " + kind, carries);
            }
            Rect uncovered = ShownFrames.uncovered(session.camera);

            startRecording(session);
            assertTrue(mBackend + " said it could carry the recording, then not once started",
                    waitFor(session.camera::isLensSwitchWhileRecordingSupported));
            String steadied = onMain(() -> steadied(session.camera));
            if (kind == Kind.OWN) {
                assertTrue("CameraX recorded the forced recording itself: " + steadied,
                        steadied.startsWith("own"));
            }
            SystemClock.sleep(RECORD_MILLIS);
            Bitmap fromPreview = ShownFrames.onScreen(session.camera);
            session.switchedAt = SystemClock.elapsedRealtime();
            // A lens set rather than a toggle, which the old API turns through every camera it
            // lists, a second front camera among them on some phones.
            onMain(() -> session.camera.setLensFacing(to));
            awaitLens(session.camera, to);
            session.switchMillis = SystemClock.elapsedRealtime() - session.switchedAt;
            SystemClock.sleep(switchAllowanceMillis() + RECORD_MILLIS);
            Bitmap toPreview = ShownFrames.onScreen(session.camera);
            SystemClock.sleep(COMPARE_MARGIN_MILLIS);
            assertTrue(mBackend + " stopped recording after the switch",
                    onMain(session.camera::isRecording));
            String steadiedAfter = onMain(() -> steadied(session.camera));
            File saved = stop(session);
            onMain(session.camera::close);

            Tracks tracks = Tracks.of(saved);
            int split = switchIndex(tracks, session);
            int after = tracks.video.size() - split;
            long gapUs = tracks.gapAt(split);
            // The first camera's frame from before both the gap and the switch being asked for,
            // as an emulator's back camera can leave a longer gap of its own after the switch.
            long askedAtUs = (session.switchedAt - session.startedAt) * 1_000 / session.speed;
            long fromAt = split == 0 ? askedAtUs
                    : Math.min(tracks.video.get(split - 1), askedAtUs);
            long marginUs = COMPARE_MARGIN_MILLIS * 1_000 / session.speed;
            String fromMirror = mirrorOf(saved, fromPreview, uncovered, fromAt - marginUs);
            String toMirror = mirrorOf(saved, toPreview, uncovered, tracks.end() - marginUs);
            double fpsBefore = tracks.framesPerSecond(0, split);
            double fpsAfter = tracks.framesPerSecond(split, tracks.video.size());
            Log.i(TAG, String.format(Locale.US, "PROOF %s %s %s>%s shape=%s frames=%d (%d+%d)"
                            + " gapMs=%d gapEndMs=%d askedAtMs=%d largestGapMs=%d"
                            + " switchMs=%d lengthMs=%d recordedMs=%d expectedFrames=%d"
                            + " fpsBefore=%.1f fpsAfter=%.1f audioSamples=%d audioGapMs=%d"
                            + " audioRegressions=%d audioLengthMs=%d %s=%s %s=%s"
                            + " video=%s transfer=%d size=%s bitRate=%d steadied=%s>%s",
                    mBackend, kind, from, to, aspectRatio != null ? aspectRatio : "view",
                    tracks.video.size(), split, after, gapUs / 1000,
                    tracks.video.get(split) / 1000, session.switchedAt - session.startedAt,
                    tracks.largestGap() / 1000,
                    session.switchMillis, tracks.end() / 1000, session.recordedMillis(),
                    expectedFrames(tracks, split, session), fpsBefore, fpsAfter,
                    tracks.audio.size(),
                    tracks.largestAudioGap() / 1000, tracks.audioRegressions(),
                    tracks.audioEnd() / 1000, from, fromMirror, to, toMirror,
                    tracks.videoMime, tracks.transfer, tracks.size, tracks.bitRate(), steadied,
                    steadiedAfter));
            if (kind.isHdr()) {
                assertEquals(mBackend + " wrote no HEVC", MediaFormat.MIMETYPE_VIDEO_HEVC,
                        tracks.videoMime);
                assertEquals(mBackend + " wrote no HLG", MediaFormat.COLOR_TRANSFER_HLG,
                        tracks.transfer);
            }

            long maxGap = (DeviceState.isEmulator() ? MAX_EMULATOR_SWITCH_GAP_US
                    : MAX_SWITCH_GAP_US) / session.speed;
            assertTrue(mBackend + " left a " + tracks.largestGap() + " us gap: " + tracks,
                    tracks.largestGap() <= maxGap);
            assertBothStretches(tracks, session);
            if (!DeviceState.isEmulator()) {
                assertKeptThroughout(tracks, split, session);
                if (kind == Kind.OWN) {
                    // Held to the file's rate, as CameraX's Recorder holds its recordings.
                    assertTrue("a recording of ours ran at " + fpsBefore + " then " + fpsAfter
                            + " fps", fpsBefore >= MIN_OWN_FPS && fpsAfter >= MIN_OWN_FPS);
                }
            }
            // An emulator's microphone has no audio behind it and writes sound at the wrong
            // rate, so the sound is judged on a phone. A time-lapse records none.
            if (!DeviceState.isEmulator() && kind != Kind.TIME_LAPSE) {
                assertFalse(mBackend + " recorded no sound", tracks.audio.isEmpty());
                assertEquals(mBackend + " wrote sound out of order", 0,
                        tracks.audioRegressions());
                assertTrue(mBackend + " left a " + tracks.largestAudioGap()
                                + " us gap in the sound",
                        tracks.largestAudioGap() <= MAX_AUDIO_GAP_US);
                assertTrue(mBackend + " ended the sound at " + tracks.audioEnd() / 1000
                                + " ms of a " + tracks.end() / 1000 + " ms recording",
                        tracks.audioEnd() > tracks.end() - MAX_SWITCH_GAP_US);
            }
            assertFalse(mBackend + " recorded the " + from + " camera backwards: " + fromMirror,
                    fromMirror.startsWith("mirrored"));
            assertFalse(mBackend + " recorded the " + to + " camera backwards: " + toMirror,
                    toMirror.startsWith("mirrored"));
        } finally {
            if (kind == Kind.OWN) {
                setOwnRecordingForced(false);
            }
        }
    }

    /**
     * Has CameraX draw every recording it can into the library's own encoder, through the hook
     * CameraXModule keeps for this, or stops it.
     */
    private static void setOwnRecordingForced(boolean forced) throws Exception {
        Field field = Class.forName("com.xlythe.view.camera.x.CameraXModule")
                .getDeclaredField("sOwnRecordingForced");
        field.setAccessible(true);
        field.setBoolean(null, forced);
    }

    /**
     * How a CameraX recording is being steadied, read from its bind: {@code own} or
     * {@code recorder} for who records it, then whether the preview and the VideoCapture bound
     * are stabilized. Other backends say {@code n/a}.
     */
    @NonNull
    private static String steadied(@NonNull CameraView camera) throws Exception {
        Field moduleField = CameraView.class.getDeclaredField("mCameraModule");
        moduleField.setAccessible(true);
        Object module = moduleField.get(camera);
        if (module == null
                || !module.getClass().getName().equals("com.xlythe.view.camera.x.CameraXModule")) {
            return "n/a";
        }
        Field ownField = module.getClass().getDeclaredField("mOwnRecording");
        ownField.setAccessible(true);
        Field boundField = module.getClass().getDeclaredField("mBoundUseCases");
        boundField.setAccessible(true);
        boolean preview = false;
        boolean video = false;
        for (Object useCase : (List<?>) boundField.get(module)) {
            if (useCase instanceof Preview) {
                preview |= ((Preview) useCase).isPreviewStabilizationEnabled();
            } else if (useCase instanceof VideoCapture) {
                video |= ((VideoCapture<?>) useCase).isVideoStabilizationEnabled();
            }
        }
        return (ownField.get(module) != null ? "own" : "recorder")
                + "/preview:" + preview + "/video:" + video;
    }

    /**
     * Whether a recording's frame near a time is shown as the preview was ("same"), as its
     * mirror image ("mirrored"), or cannot be told ("undecided"), with the two correlations.
     *
     * <p>Only the part of the view no system bar is drawn over is compared: the bars are in the
     * capture of the preview but not in the file, and over a dark scene they are most of what
     * the grid sees, so they can swing the comparison either way.</p>
     *
     * @param uncovered the part of the view no system bar is drawn over, in its pixels
     */
    @NonNull
    private static String mirrorOf(@NonNull File file, @NonNull Bitmap preview,
            @NonNull Rect uncovered, long timeUs) throws Exception {
        Bitmap recorded = ShownFrames.ofRecording(file, Math.max(timeUs, 0));
        if (recorded == null) {
            return "undecided(no-frame)";
        }
        int width = preview.getWidth();
        int height = preview.getHeight();
        Bitmap frame = ShownFrames.partOf(ShownFrames.centredTo(recorded, width, height),
                uncovered, width, height);
        float[] shown = ShownFrames.brightness(ShownFrames.partOf(preview, uncovered, width,
                height), GRID, GRID);
        float[] drawn = ShownFrames.brightness(frame, GRID, GRID);
        double same = ShownFrames.correlation(drawn, shown);
        double mirrored = ShownFrames.correlation(drawn, ShownFrames.mirrored(shown, GRID, GRID));
        String verdict = Math.abs(same - mirrored) <= DECISIVE_MARGIN
                || Math.max(same, mirrored) <= SAME_SCENE ? "undecided"
                : same > mirrored ? "same" : "mirrored";
        return String.format(Locale.US, "%s(%.2f/%.2f)", verdict, same, mirrored);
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

        session.switchedAt = SystemClock.elapsedRealtime();
        onMain(session.camera::toggleCamera);
        if (live) {
            awaitLens(session.camera, CameraView.LensFacing.FRONT);
            session.switchMillis = SystemClock.elapsedRealtime() - session.switchedAt;
            SystemClock.sleep(switchAllowanceMillis());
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
        session.startedAt = SystemClock.elapsedRealtime();
    }

    /** Stops the recording and returns the file it reported. */
    @NonNull
    private File stop(@NonNull Session session) throws Exception {
        session.stoppedAt = SystemClock.elapsedRealtime();
        onMain(session.camera::stopRecording);
        assertTrue(mBackend + " never reported the recording",
                session.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        File saved = session.saved.get();
        assertNotNull(mBackend + " reported a failure for the recording", saved);
        return saved;
    }

    /**
     * Checks that a recording plays: frames from start to end, with no gap longer than a switch
     * takes, and where it was carried through the session's switch, each camera's stretch.
     */
    private void assertPlays(@NonNull File file, @Nullable Session switched) throws Exception {
        Tracks tracks = Tracks.of(file);
        Log.i(TAG, String.format(Locale.US, "%s%s: %s", mBackend,
                switched != null ? " carried through a switch" : "", tracks));
        assertTrue(mBackend + " recorded no frames", tracks.video.size() > 10);
        long gap = tracks.largestGap();
        long maxGap = DeviceState.isEmulator() ? MAX_EMULATOR_SWITCH_GAP_US : MAX_SWITCH_GAP_US;
        assertTrue(mBackend + " left a " + gap + " us gap: " + tracks, gap <= maxGap);
        if (switched != null) {
            assertBothStretches(tracks, switched);
        }
    }

    /**
     * Checks that a file carried through the session's switch holds both cameras' stretches.
     * Its frames run with no gap over the limit, so on a phone a file that runs on past the
     * switch, and half the next camera's stretch after the time the view was given to switch,
     * holds both: a recording started again at the switch, or one the next camera never fed,
     * ends sooner. The switch itself is not found from the frames, as an emulator's back camera
     * leaves gaps as long as a switch's.
     *
     * <p>On an emulator the file only has to run on past the switch. Its back camera on the old
     * API ends a recording seconds early, switch or not: 9 s recorded there kept 7.1 s of
     * frames with the camera writing into the recorder, and 6.7 s with the frames drawn. That
     * the two stretches are one recording is shown on phones, and by the unit tests, which
     * check that the recorder is the same one.</p>
     */
    private void assertBothStretches(@NonNull Tracks tracks, @NonNull Session session) {
        long switched = session.switchedAt - session.startedAt + session.switchMillis;
        long needed = (DeviceState.isEmulator() ? switched + EMULATOR_PAST_SWITCH_MILLIS
                : switched + switchAllowanceMillis() + RECORD_MILLIS / 2) / session.speed;
        assertTrue(mBackend + " ended the recording at " + tracks.end() / 1000 + " ms, short of "
                        + needed + " ms for both cameras' stretches: " + tracks,
                tracks.end() / 1000 >= needed);
    }

    /**
     * Checks that a phone's file covers the time recorded, to within
     * {@link #MAX_SHORTFALL_MILLIS}, and keeps {@link #MIN_FRAMES_KEPT} of the frames that time
     * had room for at the rate the first camera recorded at. A file that ends at the switch, or
     * that the next camera fed only now and then, fails one or the other.
     *
     * <p>An emulator is left out, as {@link #assertBothStretches} says: its back camera on the
     * old API ends a recording seconds early, switch or not.</p>
     */
    private void assertKeptThroughout(@NonNull Tracks tracks, int split,
            @NonNull Session session) {
        long recorded = session.recordedMillis() / session.speed;
        assertTrue(mBackend + " recorded " + tracks.end() / 1000 + " ms of the " + recorded
                        + " ms it ran, at its pace: " + tracks,
                tracks.end() / 1000 >= recorded - MAX_SHORTFALL_MILLIS);
        int expected = expectedFrames(tracks, split, session);
        assertTrue(mBackend + " kept " + tracks.video.size() + " frames of the " + expected
                        + " the time recorded had room for: " + tracks,
                tracks.video.size() >= expected * MIN_FRAMES_KEPT);
    }

    /**
     * How many frames the time recorded had room for at the first camera's rate, less the gap at
     * the switch, which a camera reopening leaves.
     */
    private static int expectedFrames(@NonNull Tracks tracks, int split,
            @NonNull Session session) {
        double fps = tracks.framesPerSecond(0, split);
        long streamingUs = session.recordedMillis() * 1_000 / session.speed - tracks.gapAt(split);
        return (int) (fps * Math.max(0, streamingUs) / 1_000_000);
    }

    /**
     * The index of the first frame after the switch, for the measures logged: the one after the
     * longest gap in the stretch the switch can fall in, from a little before the switch was
     * asked for, as the file's clock starts a little after the recording was, to as long after
     * it as the view took to say it had switched and the camera was then given to stream.
     */
    private static int switchIndex(@NonNull Tracks tracks, @NonNull Session session) {
        long askedAt = session.switchedAt - session.startedAt;
        return tracks.largestGapIndex((askedAt - SWITCH_WINDOW_MILLIS) * 1000 / session.speed,
                (askedAt + session.switchMillis + switchAllowanceMillis() + SWITCH_WINDOW_MILLIS)
                        * 1000 / session.speed);
    }

    /**
     * How long the next camera is given to stream after a backend says it is on that lens, which
     * one says as the switch starts and another once the camera streams: the longest gap a
     * switch may leave, so the second stretch is recorded for {@link #RECORD_MILLIS} either way.
     */
    private static long switchAllowanceMillis() {
        return (DeviceState.isEmulator() ? MAX_EMULATOR_SWITCH_GAP_US : MAX_SWITCH_GAP_US) / 1000;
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
        /**
         * When the latest recording's file was first written to, on the elapsed-realtime
         * clock: about when its clock starts, which for CameraX on an emulator is seconds after
         * the recording was asked for.
         */
        long startedAt;
        /** When a switch during the latest recording was asked for, on the same clock. */
        long switchedAt;
        /** How long the view took to say it was on the lens that switch asked for. */
        long switchMillis;
        /** When the latest recording was asked to stop, on the same clock. */
        long stoppedAt;
        /**
         * How many times faster than it was recorded the latest recording plays: a time-lapse's
         * speed, or 1.
         */
        int speed = 1;

        Session(@NonNull CameraView camera) {
            this.camera = camera;
        }

        /** Forgets the last recording's report, for a new one. */
        void reset() {
            finished = new CountDownLatch(1);
            saved.set(null);
            switchedAt = 0;
            switchMillis = 0;
            stoppedAt = 0;
        }

        /** How long the latest recording ran, from its file's first write to its stop. */
        long recordedMillis() {
            return stoppedAt - startedAt;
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

    /** The presentation times of a file's frames and sound, in microseconds. */
    private static final class Tracks {
        /** Each frame's time, in order. */
        final List<Long> video = new ArrayList<>();
        /** Each sound sample's time, in the order the file holds them. */
        final List<Long> audio = new ArrayList<>();
        /** The video track's type, or null without one. */
        @Nullable String videoMime;
        /** The video track's colour transfer, or 0 where the file says none. */
        int transfer;
        /** The video track's size, as WIDTHxHEIGHT. */
        String size = "?";
        /** How many bytes the video track's samples hold, or -1 where that can't be read. */
        long videoBytes = -1;

        /** The video track's bit rate over its length, in bits a second, or -1. */
        long bitRate() {
            long end = end();
            return videoBytes < 0 || end <= 0 ? -1 : videoBytes * 8 * 1_000_000 / end;
        }

        @NonNull
        static Tracks of(@NonNull File file) throws Exception {
            Tracks tracks = new Tracks();
            MediaExtractor extractor = new MediaExtractor();
            try {
                extractor.setDataSource(file.getAbsolutePath());
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    MediaFormat format = extractor.getTrackFormat(i);
                    String mime = format.getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("video/")) {
                        tracks.videoMime = mime;
                        tracks.size = format.getInteger(MediaFormat.KEY_WIDTH) + "x"
                                + format.getInteger(MediaFormat.KEY_HEIGHT);
                        tracks.videoBytes = videoBytes(extractor, i);
                        if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                            tracks.transfer = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER);
                        }
                        readTrack(extractor, i, tracks.video);
                    } else if (mime != null && mime.startsWith("audio/")) {
                        readTrack(extractor, i, tracks.audio);
                    }
                }
            } finally {
                extractor.release();
            }
            Collections.sort(tracks.video);
            return tracks;
        }

        /** How many bytes a track's samples hold, or -1 before API 28, which can't say. */
        private static long videoBytes(@NonNull MediaExtractor extractor, int track) {
            if (Build.VERSION.SDK_INT < 28) {
                return -1;
            }
            long bytes = 0;
            extractor.selectTrack(track);
            extractor.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            while (extractor.getSampleTime() >= 0) {
                bytes += extractor.getSampleSize();
                extractor.advance();
            }
            extractor.unselectTrack(track);
            return bytes;
        }

        /** Reads one track's sample times, in the order the file holds them. */
        private static void readTrack(@NonNull MediaExtractor extractor, int track,
                @NonNull List<Long> into) {
            extractor.selectTrack(track);
            extractor.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            while (extractor.getSampleTime() >= 0) {
                into.add(extractor.getSampleTime());
                extractor.advance();
            }
            extractor.unselectTrack(track);
        }

        /**
         * The index of the first frame after the longest gap among the frames timed between the
         * two times, or 0 for none there.
         */
        int largestGapIndex(long fromUs, long toUs) {
            int index = 0;
            long gap = -1;
            for (int i = 1; i < video.size(); i++) {
                if (video.get(i) >= fromUs && video.get(i) <= toUs
                        && video.get(i) - video.get(i - 1) > gap) {
                    gap = video.get(i) - video.get(i - 1);
                    index = i;
                }
            }
            return index;
        }

        /** The gap before the frame at the index. */
        long gapAt(int index) {
            return index == 0 ? 0 : video.get(index) - video.get(index - 1);
        }

        /** The longest time between two sound samples. */
        long largestAudioGap() {
            long gap = 0;
            for (int i = 1; i < audio.size(); i++) {
                gap = Math.max(gap, audio.get(i) - audio.get(i - 1));
            }
            return gap;
        }

        /** How many sound samples are stamped before the one ahead of them in the file. */
        int audioRegressions() {
            int regressions = 0;
            for (int i = 1; i < audio.size(); i++) {
                if (audio.get(i) < audio.get(i - 1)) {
                    regressions++;
                }
            }
            return regressions;
        }

        /** The last sound sample's time. */
        long audioEnd() {
            return audio.isEmpty() ? 0 : Collections.max(audio);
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

        /** The rate of the frames from the first index up to the second, or 0 for too few. */
        double framesPerSecond(int from, int to) {
            if (to - from < 2) {
                return 0;
            }
            long span = video.get(to - 1) - video.get(from);
            return span <= 0 ? 0 : (to - from - 1) * 1_000_000.0 / span;
        }

        @NonNull
        @Override
        public String toString() {
            return String.format(Locale.US, "%d frames over %d ms, largest gap %d ms",
                    video.size(), end() / 1000, largestGap() / 1000);
        }
    }
}
