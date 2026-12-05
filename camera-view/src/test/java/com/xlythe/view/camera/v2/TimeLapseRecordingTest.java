package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.media.MediaRecorder;
import android.os.Looper;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.gl.TimeLapse;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowGeotaggingMediaRecorder;
import com.xlythe.view.camera.shadow.ShadowUnavailableEgl;
import com.xlythe.view.camera.v2.VideoSession.RecordingPath;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowMediaRecorder;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;

/**
 * Who keeps a Camera2 time-lapse's frames, and what the recorder is told.
 *
 * <p>Where GL runs, a renderer of the recording's own keeps them and the recorder is told nothing
 * about a time-lapse; where it does not, the camera writes straight into the recorder, which is
 * told to keep them itself. Either way there is no microphone. Which frames a renderer keeps is
 * {@code TimeLapseTest}'s; how long the file plays is asserted on a device.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowCallbackCameraCaptureSession.class,
        ShadowGeotaggingMediaRecorder.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class TimeLapseRecordingTest {
    /** The name Camera2Module gives the render thread a recording has to itself. */
    private static final String RECORDING_RENDERER = "CameraViewCamera2Recorder";

    /** The maximum duration the limit tests record to, in milliseconds of video. */
    private static final int MAX_DURATION_MILLIS = 1_000;

    /** How many times faster than it happened the limit tests' time-lapse plays. */
    private static final int SPEED = 10;

    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    private File output;

    @Before
    public void setUp() {
        ShadowGeotaggingMediaRecorder.forgetEverything();
        Context context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        output = new File(context.getCacheDir(), "time-lapse-test.mp4");
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    /** A time-lapse goes through GL even from the back camera, which keeps nothing else there. */
    @Test
    public void aTimeLapseIsDrawnByARendererOfItsOwn() {
        assertEquals(RecordingPath.RECORDING_RENDERER,
                VideoSession.recordingPath(false, false, true, true, false));
        assertEquals(RecordingPath.EFFECT, VideoSession.recordingPath(true, false, true, true, false));
        assertEquals(RecordingPath.CAMERA, VideoSession.recordingPath(false, false, false, true, false));
    }

    /**
     * A back time-lapse records through a renderer of its own, which keeps the frames, so the
     * recorder is not asked to and is given no microphone.
     */
    @Test
    public void aBackTimeLapseIsKeptByItsRendererWithoutSound() {
        module.setTimeLapseSpeed(10);
        module.open();
        FakeCamera2.idleMainLooper();

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue("the recording should have started", module.isRecording());
        assertEquals(RecordingPath.RECORDING_RENDERER, recordingSession().getRecordingPath());
        assertTrue("its renderer keeps the frames", recordingRendererIsRunning());
        assertNotNull("and is handed a time-lapse to keep them by", recordingTimeLapse());
        assertNull("the recorder records what it is given",
                ShadowGeotaggingMediaRecorder.getLastCaptureRate());
        assertNull("a time-lapse has no sound", ShadowGeotaggingMediaRecorder.getLastAudioSource());
        assertFalse("a back recording is not mirrored", module.isFrontVideoMirrored());
    }

    /**
     * A time-lapse a renderer draws pauses its schedule, not its recorder: the recorder would take
     * the time paused off frames stamped on a compressed schedule, putting them behind the ones
     * before it. It pauses before API 30 too, since it has no sound, and the recording in
     * progress answers for itself.
     */
    @Test
    public void aTimeLapsePausesItsScheduleNotItsRecorder() {
        module.setTimeLapseSpeed(SPEED);
        module.open();
        FakeCamera2.idleMainLooper();
        assertTrue("the next recording is a time-lapse, which pauses",
                module.isRecordingPauseSupported());

        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        module.setTimeLapseSpeed(1);
        assertTrue("the running time-lapse answers", module.isRecordingPauseSupported());
        module.pauseRecording();
        FakeCamera2.idleMainLooper();

        assertTrue(module.isRecording());
        assertTrue(module.isRecordingPaused());
        assertTrue("the schedule is paused",
                (boolean) field(TimeLapse.class, recordingTimeLapse(), "mPaused"));
        ShadowGeotaggingMediaRecorder recorder =
                Shadow.extract(ShadowGeotaggingMediaRecorder.getLastRecorder());
        assertEquals("the recorder records on", 0, recorder.getPauseCount());

        module.resumeRecording();
        FakeCamera2.idleMainLooper();

        assertFalse(module.isRecordingPaused());
        assertFalse((boolean) field(TimeLapse.class, recordingTimeLapse(), "mPaused"));
        assertEquals(0, recorder.getResumeCount());
        module.stopRecording();
        FakeCamera2.idleMainLooper();
    }

    /**
     * Where GL will not run, MediaRecorder keeps a time-lapse's frames itself, so it is the
     * recorder that pauses, as for any recording: it takes the time paused off them on the
     * time-lapse's own scale.
     */
    @Test
    @Config(sdk = 37, shadows = {ShadowUnavailableEgl.class})
    public void aTimeLapseTheCameraWritesPausesItsRecorder() {
        module.setTimeLapseSpeed(SPEED);
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertEquals(RecordingPath.CAMERA, recordingSession().getRecordingPath());
        ShadowGeotaggingMediaRecorder recorder =
                Shadow.extract(ShadowGeotaggingMediaRecorder.getLastRecorder());

        module.pauseRecording();
        FakeCamera2.idleMainLooper();
        assertTrue(module.isRecordingPaused());
        assertEquals(1, recorder.getPauseCount());
        module.resumeRecording();
        FakeCamera2.idleMainLooper();

        assertFalse(module.isRecordingPaused());
        assertEquals(1, recorder.getResumeCount());
        module.stopRecording();
        FakeCamera2.idleMainLooper();
    }

    /**
     * Before API 30 a recording with sound still doesn't pause, nor does a time-lapse the camera
     * writes into MediaRecorder where GL will not run: it pauses the recorder, as from API 30.
     */
    @Test
    @Config(sdk = 29, shadows = {ShadowUnavailableEgl.class})
    public void beforeApi30OnlyATimeLapseARendererDrawsPauses() {
        module.open();
        FakeCamera2.idleMainLooper();
        assertFalse("a recording with sound", module.isRecordingPauseSupported());
        module.setTimeLapseSpeed(SPEED);

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertEquals(RecordingPath.CAMERA, recordingSession().getRecordingPath());
        assertFalse("a time-lapse the camera writes", module.isRecordingPauseSupported());
        module.pauseRecording();
        assertFalse(module.isRecordingPaused());
        module.stopRecording();
        FakeCamera2.idleMainLooper();
    }

    /**
     * On Android 8 to 11, the session's countdown to a time-lapse's maximum duration stands
     * still while it is paused, as the time-lapse's schedule does.
     */
    @Test
    @Config(sdk = 29)
    public void aPausedTimeLapsesMaximumDurationWaits() {
        startATimeLapseWithAMaximumDuration();
        idleFor(MAX_DURATION_MILLIS * SPEED / 2);
        module.pauseRecording();
        FakeCamera2.idleMainLooper();

        idleFor(MAX_DURATION_MILLIS * SPEED);
        assertTrue("a pause does not count against the limit", module.isRecording());
        module.resumeRecording();
        FakeCamera2.idleMainLooper();
        idleFor(MAX_DURATION_MILLIS * SPEED / 2 - 100);
        assertTrue("half the limit was left", module.isRecording());

        idleFor(200);

        assertFalse("and then the recording ends", module.isRecording());
    }

    /** Where GL will not run, the recorder keeps a time-lapse's frames itself. */
    @Test
    @Config(shadows = {ShadowUnavailableEgl.class})
    public void whereGlWillNotRunTheRecorderKeepsTheFrames() {
        module.setTimeLapseSpeed(10);
        module.open();
        FakeCamera2.idleMainLooper();

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue("the recording should have gone ahead without GL", module.isRecording());
        assertEquals(RecordingPath.CAMERA, recordingSession().getRecordingPath());
        Double captureRate = ShadowGeotaggingMediaRecorder.getLastCaptureRate();
        assertNotNull("the recorder is told to keep one frame in ten", captureRate);
        assertEquals("three frames a second, played at thirty", 3.0, captureRate, 1e-9);
        assertNull(recordingTimeLapse());
        assertNull(ShadowGeotaggingMediaRecorder.getLastAudioSource());
    }

    /**
     * On Android 8 to 11, the session ends a time-lapse at its maximum duration instead of the
     * recorder, whose own stop there can crash mediaserver, and its renderer keeps no frame past
     * the limit.
     */
    @Test
    @Config(sdk = 29)
    public void onAndroid8To11TheSessionEndsATimeLapseAtItsMaximumDuration() {
        startATimeLapseWithAMaximumDuration();

        assertTrue("the recorder is given no limit", recorderMaxDuration() <= 0);
        assertEquals("the renderer keeps no frame past it", MAX_DURATION_MILLIS * 1_000_000L,
                (long) field(recordingTimeLapse().getClass(), recordingTimeLapse(), "mLimitNanos"));
        idleFor(MAX_DURATION_MILLIS * SPEED - 100);
        assertTrue("a second of video takes ten seconds to record", module.isRecording());

        idleFor(200);

        assertFalse("and then the recording ends", module.isRecording());
    }

    /** Where GL will not run, the session still ends a time-lapse on Android 8 to 11. */
    @Test
    @Config(sdk = 29, shadows = {ShadowUnavailableEgl.class})
    public void onAndroid8To11ATimeLapseWithoutARendererEndsToo() {
        startATimeLapseWithAMaximumDuration();
        assertEquals(RecordingPath.CAMERA, recordingSession().getRecordingPath());
        assertTrue("the recorder is given no limit", recorderMaxDuration() <= 0);

        idleFor(MAX_DURATION_MILLIS * SPEED + 100);

        assertFalse(module.isRecording());
    }

    /** From Android 12, the recorder ends a time-lapse at its maximum duration, as any other. */
    @Test
    @Config(sdk = 37)
    public void fromAndroid12TheRecorderEndsATimeLapseAtItsMaximumDuration() {
        startATimeLapseWithAMaximumDuration();

        assertEquals(MAX_DURATION_MILLIS, recorderMaxDuration());
        assertEquals("and the renderer keeps every frame it schedules", 0L,
                (long) field(recordingTimeLapse().getClass(), recordingTimeLapse(), "mLimitNanos"));
        idleFor(MAX_DURATION_MILLIS * SPEED * 2);
        assertTrue("the session leaves the recorder to stop", module.isRecording());
    }

    /**
     * Only a time-lapse on Android 8 to 11 has its maximum duration kept by the session: before
     * Android 8, stop() hands the encoder no stop time, and from Android 12 it checks the encoder
     * is still there.
     */
    @Test
    public void theSessionKeepsTheLimitOnlyForATimeLapseOnAndroid8To11() {
        assertEquals(0, VideoSession.VideoSurface.sessionDurationLimitMillis(10, 1_000, 25));
        assertEquals(1_000, VideoSession.VideoSurface.sessionDurationLimitMillis(10, 1_000, 26));
        assertEquals(1_000, VideoSession.VideoSurface.sessionDurationLimitMillis(10, 1_000, 30));
        assertEquals(0, VideoSession.VideoSurface.sessionDurationLimitMillis(10, 1_000, 31));
        assertEquals("a normal recording", 0,
                VideoSession.VideoSurface.sessionDurationLimitMillis(1, 1_000, 28));
        assertEquals("no limit", 0, VideoSession.VideoSurface.sessionDurationLimitMillis(
                10, CameraView.INDEFINITE_VIDEO_DURATION, 28));
    }

    /** A recording at normal speed still has its sound, and the recorder keeps every frame. */
    @Test
    public void aNormalRecordingKeepsItsSound() {
        module.open();
        FakeCamera2.idleMainLooper();

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertEquals(Integer.valueOf(MediaRecorder.AudioSource.CAMCORDER),
                ShadowGeotaggingMediaRecorder.getLastAudioSource());
        assertNull(ShadowGeotaggingMediaRecorder.getLastCaptureRate());
        assertNull(recordingTimeLapse());
    }

    /** The speed is read when a recording starts, so changing it mid-recording changes nothing. */
    @Test
    public void theSpeedIsReadWhenARecordingStarts() {
        module.setLensFacing(CameraView.LensFacing.FRONT);
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        module.setTimeLapseSpeed(10);

        assertNull("the recording under way keeps every frame", recordingTimeLapse());
    }

    /**
     * A time-lapse shows a moment for a speed's worth less time than it took, so the motion
     * recorded with it is spread over that much less of the movie.
     */
    @Test
    public void aTimeLapsesMotionIsTimedAtItsSpeed() throws ReflectiveOperationException {
        module.setTimeLapseSpeed(10);
        module.open();
        FakeCamera2.idleMainLooper();

        Method startMotion = ICameraModule.class.getDeclaredMethod("startRecordingMotion");
        startMotion.setAccessible(true);
        startMotion.invoke(module);

        Object motion = field(ICameraModule.class, module, "mMotion");
        try {
            assertEquals(0.1, (double) field(motion.getClass(), motion, "mTimeScale"), 1e-9);
        } finally {
            Method discard = motion.getClass().getDeclaredMethod("discard");
            discard.setAccessible(true);
            discard.invoke(motion);
        }
    }

    /** Starts a time-lapse at {@link #SPEED} with a maximum of {@link #MAX_DURATION_MILLIS}. */
    private void startATimeLapseWithAMaximumDuration() {
        module.setTimeLapseSpeed(SPEED);
        module.setMaxVideoDuration(MAX_DURATION_MILLIS);
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertTrue("the recording should have started", module.isRecording());
    }

    /** The maximum duration the last recorder was given, 0 or less for none. */
    private static int recorderMaxDuration() {
        MediaRecorder recorder = ShadowGeotaggingMediaRecorder.getLastRecorder();
        assertNotNull("a recorder should have been set up", recorder);
        ShadowMediaRecorder shadow = Shadow.extract(recorder);
        return shadow.getMaxDuration();
    }

    /** Runs the main looper's clock this far ahead, running what comes due. */
    private static void idleFor(long millis) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }

    /** The session the module is recording through. */
    private VideoSession recordingSession() {
        Object session = field(Camera2Module.class, module, "mActiveSession");
        assertTrue("expected a VideoSession, not " + session, session instanceof VideoSession);
        return (VideoSession) session;
    }

    /** The time-lapse the recording's renderer keeps its frames by, or null for none. */
    private Object recordingTimeLapse() {
        Object surface = field(VideoSession.class, recordingSession(), "mVideoSurface");
        return field(surface.getClass(), surface, "mTimeLapse");
    }

    private static Object field(Class<?> owner, Object instance, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(instance);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    private static boolean recordingRendererIsRunning() {
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (RECORDING_RENDERER.equals(thread.getName()) && thread.isAlive()) {
                return true;
            }
        }
        return false;
    }
}
