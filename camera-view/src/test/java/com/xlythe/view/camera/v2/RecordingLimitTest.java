package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.media.MediaRecorder;
import android.os.Looper;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowGeotaggingMediaRecorder;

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
import java.time.Duration;

/**
 * Who ends a Camera2 recording at its maximum duration. On Android 8 to 11 the session does,
 * with an ordinary stop: MediaRecorder's own limit there can crash mediaserver and leave the
 * file without its movie header. Elsewhere the recorder does.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 37}, shadows = {
        ShadowCallbackCameraCaptureSession.class,
        ShadowGeotaggingMediaRecorder.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class RecordingLimitTest {
    /** The maximum duration the tests record to, in milliseconds. */
    private static final int MAX_DURATION_MILLIS = 2_000;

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
        output = new File(context.getCacheDir(), "limit-test.mp4");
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

    /** On Android 9 the session ends an ordinary recording at its limit, not the recorder. */
    @Test
    @Config(sdk = 28)
    public void onAndroid9TheSessionEndsARecordingAtItsMaximumDuration() {
        startARecordingWithAMaximumDuration();

        assertTrue("the recorder is given no limit", recorderMaxDuration() <= 0);
        idleFor(MAX_DURATION_MILLIS - 100);
        assertTrue("the recording runs until its limit", module.isRecording());

        idleFor(200);

        assertFalse("and then the recording ends", module.isRecording());
    }

    /** The time paused doesn't count towards the limit the session keeps. */
    @Test
    @Config(sdk = 30)
    public void theTimePausedDoesNotCount() {
        startARecordingWithAMaximumDuration();
        idleFor(MAX_DURATION_MILLIS / 2);
        module.pauseRecording();

        idleFor(MAX_DURATION_MILLIS * 2);
        assertTrue("a paused recording waits", module.isRecording());

        module.resumeRecording();
        idleFor(MAX_DURATION_MILLIS / 2 - 100);
        assertTrue("the rest of the limit is still to run", module.isRecording());
        idleFor(200);
        assertFalse(module.isRecording());
    }

    /** A recording stopped before its limit leaves nothing behind to stop the next one. */
    @Test
    @Config(sdk = 28)
    public void aRecordingStoppedFirstLeavesNoStopBehind() {
        startARecordingWithAMaximumDuration();
        idleFor(MAX_DURATION_MILLIS / 2);
        module.stopRecording();
        FakeCamera2.idleMainLooper();
        assertFalse(module.isRecording());

        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertTrue("the next recording should have started", module.isRecording());
        idleFor(MAX_DURATION_MILLIS / 2 + 100);

        assertTrue("the first recording's limit doesn't end it", module.isRecording());
    }

    /** From Android 12 the recorder ends a recording at its limit, as it always did. */
    @Test
    @Config(sdk = 37)
    public void fromAndroid12TheRecorderEndsARecordingAtItsMaximumDuration() {
        startARecordingWithAMaximumDuration();

        assertEquals(MAX_DURATION_MILLIS, recorderMaxDuration());
        idleFor(MAX_DURATION_MILLIS * 2);
        assertTrue("the session leaves the recorder to stop", module.isRecording());
    }

    /**
     * The session keeps the limit on Android 8 to 11: before Android 8, stop() hands the encoder
     * no stop time, and from Android 12 it checks the encoder is still there.
     */
    @Test
    public void theSessionKeepsTheLimitOnAndroid8To11() {
        assertEquals(0, VideoSession.VideoSurface.sessionDurationLimitMillis(1_000, 25));
        assertEquals(1_000, VideoSession.VideoSurface.sessionDurationLimitMillis(1_000, 26));
        assertEquals(1_000, VideoSession.VideoSurface.sessionDurationLimitMillis(1_000, 28));
        assertEquals(1_000, VideoSession.VideoSurface.sessionDurationLimitMillis(1_000, 30));
        assertEquals(0, VideoSession.VideoSurface.sessionDurationLimitMillis(1_000, 31));
        assertEquals("no limit", 0, VideoSession.VideoSurface.sessionDurationLimitMillis(
                CameraView.INDEFINITE_VIDEO_DURATION, 28));
    }

    /**
     * The session counts the limit in time recorded: a time-lapse takes its speed's worth longer
     * to record a second of video, and slow motion less, by its frame rate over the playback's.
     */
    @Test
    public void theLimitIsCountedInTimeRecorded() {
        assertEquals(1_000, VideoSession.VideoSurface.recordingMillisFor(1_000, 1, 0));
        assertEquals(10_000, VideoSession.VideoSurface.recordingMillisFor(1_000, 10, 0));
        assertEquals(250, VideoSession.VideoSurface.recordingMillisFor(1_000, 1, 120));
        assertEquals(125, VideoSession.VideoSurface.recordingMillisFor(1_000, 1, 240));
    }

    /** Starts a recording with a maximum of {@link #MAX_DURATION_MILLIS}. */
    private void startARecordingWithAMaximumDuration() {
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
}
