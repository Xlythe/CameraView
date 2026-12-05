package com.xlythe.view.camera.v2;

import static com.xlythe.view.camera.FakeLocation.LATITUDE;
import static com.xlythe.view.camera.FakeLocation.LONGITUDE;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.location.LocationManager;
import android.media.MediaActionSound;
import android.os.SystemClock;

import com.xlythe.view.camera.CameraSoundsTest;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FakeLocation;
import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.MotionRecorderAccess;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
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
import org.robolectric.shadows.ShadowMediaActionSound;
import org.robolectric.shadows.ShadowSystemClock;

import java.io.File;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The Camera2 recording path, which only becomes reachable once capture callbacks are delivered:
 * VideoSession arms the recorder and waits for the first completed capture before starting it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowGeotaggingMediaRecorder.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class VideoRecordingTest {
    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    private File output;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        output = new File(context.getCacheDir(), "recording-test.mp4");
        CameraSoundsTest.resetSounds();
        // Robolectric runs no resetter for a shadow a test declares itself.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowGeotaggingMediaRecorder.forgetLocation();
    }

    @After
    public void tearDown() {
        module.close();
        cameraView.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    /** A recording is tagged with the fix the camera has followed since it opened. */
    @Test
    public void aRecordingIsTaggedWithWhereTheDeviceIs() {
        FakeLocation.addProviders(context);
        FakeLocation.grantFine(context);
        cameraView.open();
        FakeCamera2.idleMainLooper();
        FakeLocation.deliver(context,
                FakeLocation.fix(LocationManager.GPS_PROVIDER, LATITUDE, LONGITUDE, 5));
        FakeLocation.setLastKnown(context, LocationManager.GPS_PROVIDER, null);

        cameraView.startRecording(output);
        FakeCamera2.idleMainLooper();

        float[] tagged = ShadowGeotaggingMediaRecorder.getLocation();
        assertNotNull("expected the recording to carry a location", tagged);
        assertEquals(LATITUDE, tagged[0], 1e-4);
        assertEquals(LONGITUDE, tagged[1], 1e-4);
        assertEquals("the recording asks for nothing of its own",
                2, FakeLocation.listeners(context));
    }

    /** With no fix to be had, a recording starts untagged rather than waiting for one. */
    @Test
    public void aRecordingNeverWaitsForAFix() {
        FakeLocation.addProviders(context);
        FakeLocation.grantFine(context);
        module.open();
        FakeCamera2.idleMainLooper();

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue(module.isRecording());
        assertEquals("nothing may be asked of the radio", 0, FakeLocation.listeners(context));
        assertNull(ShadowGeotaggingMediaRecorder.getLocation());
    }

    @Test
    public void captureCallbacksReachTheSessionDuringRecording() {
        // With the flash off the preview registers no callback, so only a recording asks to be
        // told about frames.
        module.setFlash(CameraView.Flash.OFF);
        module.open();
        FakeCamera2.idleMainLooper();
        assertEquals(0, ShadowCallbackCameraCaptureSession.getCompletedCaptureCount());

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue("the recording request should have produced a completed capture",
                ShadowCallbackCameraCaptureSession.getCompletedCaptureCount() > 0);
    }

    @Test
    public void startingARecordingSwitchesToAVideoSession() {
        module.open();
        FakeCamera2.idleMainLooper();

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue("expected a VideoSession", activeSession() instanceof VideoSession);
        assertTrue(module.isRecording());
    }

    @Test
    public void stoppingARecordingReturnsToAPictureSession() {
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        module.stopRecording();
        FakeCamera2.idleMainLooper();

        assertFalse(module.isRecording());
        assertTrue("expected a PictureSession again", activeSession() instanceof PictureSession);
    }

    /** A tone as the recorder starts and another once it has stopped, so neither is recorded. */
    @Test
    public void aRecordingIsBracketedByItsTones() {
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertEquals(1,
                ShadowMediaActionSound.getPlayCount(MediaActionSound.START_VIDEO_RECORDING));
        assertEquals(0,
                ShadowMediaActionSound.getPlayCount(MediaActionSound.STOP_VIDEO_RECORDING));

        module.stopRecording();
        FakeCamera2.idleMainLooper();

        assertEquals(1,
                ShadowMediaActionSound.getPlayCount(MediaActionSound.STOP_VIDEO_RECORDING));
    }

    @Test
    public void silencedRecordingsHaveNoTones() {
        module.setShutterSoundEnabled(false);
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        module.stopRecording();
        FakeCamera2.idleMainLooper();

        assertEquals(0,
                ShadowMediaActionSound.getPlayCount(MediaActionSound.START_VIDEO_RECORDING));
        assertEquals(0,
                ShadowMediaActionSound.getPlayCount(MediaActionSound.STOP_VIDEO_RECORDING));
    }

    @Test
    public void aSecondStartIsIgnoredWhileRecording() {
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        Camera2Module.Session first = activeSession();

        module.startRecording(new File(context.getCacheDir(), "second.mp4"));
        FakeCamera2.idleMainLooper();

        assertTrue("the first recording should still own the session", first == activeSession());
    }

    @Test
    public void recordingBeforeOpeningReportsFailure() {
        AtomicReference<Boolean> failed = new AtomicReference<>(false);
        cameraView.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
            @Override public void onVideoConfirmation() {}
            @Override public void onVideoCaptured(File file) {}
            @Override public void onFailure() { failed.set(true); }
        });

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue("expected onFailure rather than a silent no-op", failed.get());
        assertFalse(module.isRecording());
    }

    @Test
    public void closingWhileRecordingDoesNotLeaveItRecording() {
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertTrue(module.isRecording());

        module.close();
        FakeCamera2.idleMainLooper();

        assertFalse(module.isRecording());
        assertNotNull("the module should survive closing mid-recording", module);
    }

    /** A running recorder pauses and resumes, and stays the one recorder throughout. */
    @Test
    @Config(sdk = 37)
    public void aRecordingPausesAndResumesIntoTheSameRecorder() {
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertTrue(module.isRecordingPauseSupported());
        ShadowGeotaggingMediaRecorder recorder = lastRecorder();

        module.pauseRecording();
        assertTrue(module.isRecordingPaused());
        assertTrue(recorder.isPaused());

        module.resumeRecording();
        assertFalse(module.isRecordingPaused());
        assertFalse(recorder.isPaused());
        assertEquals(1, recorder.getPauseCount());
        assertEquals(1, recorder.getResumeCount());
        assertTrue(activeSession() instanceof VideoSession);
    }

    /**
     * A recording paused before its first frame reached the recorder starts paused, rather than
     * recording what came between the pause and the first frame.
     */
    @Test
    @Config(sdk = 37)
    public void aRecordingPausedBeforeItsFirstFrameStartsPaused() {
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(output);

        module.pauseRecording();
        FakeCamera2.idleMainLooper();

        assertTrue(module.isRecordingPaused());
        assertTrue("the recorder starts paused", lastRecorder().isPaused());
    }

    /**
     * The camera's motion leaves a pause out as MediaRecorder leaves out its frames: nothing read
     * while paused is kept, and what is read after it is moved back by the pause, less the part
     * MediaRecorder keeps.
     */
    @Test
    @Config(sdk = 37)
    public void theMotionLeavesThePauseOutAsTheRecorderDoes() {
        module.open();
        FakeCamera2.idleMainLooper();
        MotionRecorderAccess.startRecordingMotion(module);
        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        long before = SystemClock.elapsedRealtimeNanos();
        MotionRecorderAccess.read(module, before);
        ShadowSystemClock.advanceBy(Duration.ofMillis(100));

        long paused = SystemClock.elapsedRealtimeNanos();
        module.pauseRecording();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2));
        MotionRecorderAccess.read(module, paused + 1_000_000_000L);
        long resumed = SystemClock.elapsedRealtimeNanos();
        module.resumeRecording();
        MotionRecorderAccess.read(module, resumed + 500_000_000L);

        long leftOut = resumed - paused - ICameraModule.MEDIA_RECORDER_PAUSE_KEPT_NS;
        assertArrayEquals(new long[] {before, resumed + 500_000_000L - leftOut},
                MotionRecorderAccess.takeReadingTimes(module));
    }

    /**
     * A recorder that starts paused leaves the camera's motion out from its start until it
     * resumes, as it does its frames.
     */
    @Test
    @Config(sdk = 37)
    public void aRecorderThatStartsPausedLeavesTheMotionOutUntilItResumes() {
        module.open();
        FakeCamera2.idleMainLooper();
        MotionRecorderAccess.startRecordingMotion(module);
        module.startRecording(output);
        module.pauseRecording();
        long starting = SystemClock.elapsedRealtimeNanos();
        FakeCamera2.idleMainLooper();
        long started = SystemClock.elapsedRealtimeNanos();
        assertTrue(lastRecorder().isPaused());
        MotionRecorderAccess.read(module, started);
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1));

        long resumed = SystemClock.elapsedRealtimeNanos();
        module.resumeRecording();
        MotionRecorderAccess.read(module, resumed + 100_000_000L);

        long[] times = MotionRecorderAccess.takeReadingTimes(module);
        assertEquals("what was read while paused is left out", 1, times.length);
        // Moved back to where the pause began, which was as the recorder started.
        long kept = ICameraModule.MEDIA_RECORDER_PAUSE_KEPT_NS;
        assertTrue(times[0] >= starting + kept + 100_000_000L);
        assertTrue(times[0] <= started + kept + 100_000_000L);
    }

    /**
     * Before API 30, MediaRecorder resumes with sound queued from before the pause, which loses
     * the file, so a recording doesn't pause, and the recorder is never paused.
     */
    @Test
    @Config(sdk = 29)
    public void beforeApi30ARecordingDoesNotPause() {
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertFalse(module.isRecordingPauseSupported());

        module.pauseRecording();
        FakeCamera2.idleMainLooper();

        assertFalse(module.isRecordingPaused());
        assertEquals(0, lastRecorder().getPauseCount());
    }

    /** Stopping a paused recording finishes it, and the next recording starts unpaused. */
    @Test
    @Config(sdk = 37)
    public void stoppingAPausedRecordingLeavesTheNextUnpaused() {
        AtomicReference<File> captured = new AtomicReference<>();
        cameraView.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
            @Override public void onVideoConfirmation() {}
            @Override public void onVideoCaptured(File file) { captured.set(file); }
            @Override public void onFailure() {}
        });
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        module.pauseRecording();

        module.stopRecording();
        FakeCamera2.idleMainLooper();

        assertEquals(output, captured.get());
        assertFalse(module.isRecordingPaused());
        module.startRecording(new File(context.getCacheDir(), "next.mp4"));
        FakeCamera2.idleMainLooper();
        assertFalse(module.isRecordingPaused());
        assertFalse(lastRecorder().isPaused());
    }

    /** The shadow of the recorder made last. */
    private static ShadowGeotaggingMediaRecorder lastRecorder() {
        return Shadow.extract(ShadowGeotaggingMediaRecorder.getLastRecorder());
    }

    private Camera2Module.Session activeSession() {
        try {
            java.lang.reflect.Field field = Camera2Module.class.getDeclaredField("mActiveSession");
            field.setAccessible(true);
            return (Camera2Module.Session) field.get(module);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }
}
