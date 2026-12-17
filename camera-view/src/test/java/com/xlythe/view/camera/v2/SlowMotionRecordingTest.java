package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaFormat;
import android.util.Range;
import android.util.Size;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConcurrentCameraManager;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowGeotaggingMediaRecorder;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;
import com.xlythe.view.camera.shadow.ShadowSurfaceInputMediaCodec;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowMediaCodec;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * What Camera2 offers for slow motion and when it refuses one, with the high-speed ranges and
 * sizes a Galaxy S25 Ultra's back camera publishes.
 *
 * <p>The recording itself needs a constrained high-speed session, which only a camera can run;
 * that is measured on a device. What is here is everything around it: which rates are offered and
 * by which cameras, which size and range a rate is recorded at, which recorder writes it, and that
 * a recording the camera cannot make reports a failure rather than recording at the wrong
 * speed.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowGeotaggingMediaRecorder.class,
        ShadowFrameSurfaceTexture.class,
        ShadowRecordingGles20.class})
public class SlowMotionRecordingTest {
    /** The back camera's id in {@link FakeCamera2}. */
    private static final String BACK = "0";
    /** The front camera's id in {@link FakeCamera2}. */
    private static final String FRONT = "1";

    private static final Range<Integer> UP_TO_120 = new Range<>(30, 120);
    private static final Range<Integer> AT_120 = new Range<>(120, 120);
    private static final Range<Integer> UP_TO_240 = new Range<>(30, 240);
    private static final Range<Integer> AT_240 = new Range<>(240, 240);

    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    private File output;
    private final AtomicBoolean failed = new AtomicBoolean();

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowGeotaggingMediaRecorder.forgetLocation();
        ShadowFrameSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        cameraView.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
            @Override public void onVideoConfirmation() {}
            @Override public void onVideoCaptured(File file) {}
            @Override public void onFailure() { failed.set(true); }
        });
        module = new Camera2Module(cameraView);
        output = new File(context.getCacheDir(), "slow-motion.mp4");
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

    /** A camera without the high-speed capability offers no slow motion. */
    @Test
    public void aCameraWithoutTheCapabilityOffersNone() {
        module.open();
        FakeCamera2.idleMainLooper();

        assertTrue(module.getSupportedSlowMotionFrameRates().isEmpty());
    }

    /** One with it offers each rate it publishes once, slowest first. */
    @Test
    public void aHighSpeedCameraOffersItsRates() {
        publishHighSpeed(BACK);
        module.open();
        FakeCamera2.idleMainLooper();

        assertEquals(Arrays.asList(120, 240), module.getSupportedSlowMotionFrameRates());
    }

    /**
     * Configurations without the capability are not a promise of the session, so they are not
     * offered.
     */
    @Test
    public void configurationsWithoutTheCapabilityAreNotOffered() {
        publishHighSpeed(BACK);
        FakeCamera2.setCharacteristic(context, BACK,
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
                new int[] {CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE});
        module.open();
        FakeCamera2.idleMainLooper();

        assertTrue(module.getSupportedSlowMotionFrameRates().isEmpty());
    }

    /**
     * A front camera offers none even where it publishes them, because its recording could not
     * be mirrored like its preview.
     */
    @Test
    public void aFrontCameraOffersNone() {
        publishHighSpeed(FRONT);
        module.setLensFacing(CameraView.LensFacing.FRONT);
        module.open();
        FakeCamera2.idleMainLooper();

        assertTrue(module.isUsingFrontFacingCamera());
        assertTrue(module.getSupportedSlowMotionFrameRates().isEmpty());
    }

    /** A rate the camera does not take fails the recording rather than recording it normally. */
    @Test
    public void aRateTheCameraDoesNotTakeFailsTheRecording() {
        publishHighSpeed(BACK);
        module.open();
        FakeCamera2.idleMainLooper();
        module.setSlowMotionFrameRate(480);

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue("expected onFailure", failed.get());
        assertFalse(module.isRecording());
    }

    /** And so does any rate on a camera that records no slow motion. */
    @Test
    public void slowMotionOnACameraWithoutItFailsTheRecording() {
        module.open();
        FakeCamera2.idleMainLooper();
        module.setSlowMotionFrameRate(240);

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue("expected onFailure", failed.get());
        assertFalse(module.isRecording());
    }

    /** Frames being drawn refuse slow motion, which no renderer could keep up with. */
    @Test
    public void aRendererRefusesSlowMotion() {
        publishHighSpeed(BACK);
        module.setFrameRenderer(frame -> false);
        module.open();
        FakeCamera2.idleMainLooper();
        Assume.assumeTrue("GL runs here", module.getEffect() != null);
        module.setSlowMotionFrameRate(240);

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue("expected onFailure", failed.get());
        assertFalse(module.isRecording());
    }

    /**
     * A recording asked to be a time-lapse too fails, since it cannot play both faster and slower
     * than it happened.
     */
    @Test
    public void aTimeLapseRefusesSlowMotion() {
        publishHighSpeed(BACK);
        module.open();
        FakeCamera2.idleMainLooper();
        module.setSlowMotionFrameRate(240);
        module.setTimeLapseSpeed(10);

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue("expected onFailure", failed.get());
        assertFalse(module.isRecording());
    }

    /** Beside another camera there is no high-speed session to be had, so slow motion fails. */
    @Test
    @Config(sdk = 37, shadows = ShadowConcurrentCameraManager.class)
    public void besideAnotherCameraSlowMotionFailsTheRecording() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(BACK, FRONT);
        publishHighSpeed(BACK);
        FakeCamera2.TestCameraView frontView = FakeCamera2.laidOutCameraView(context, 360, 480);
        Camera2Module front = new Camera2Module(frontView);
        front.setLensFacing(CameraView.LensFacing.FRONT);
        try {
            module.open();
            FakeCamera2.idleMainLooper();
            front.open();
            FakeCamera2.idleMainLooper();
            assertTrue(module.isBesideOtherCameras());
            module.setSlowMotionFrameRate(240);

            module.startRecording(output);
            FakeCamera2.idleMainLooper();

            assertTrue("expected onFailure", failed.get());
            assertFalse(module.isRecording());
        } finally {
            front.close();
            FakeCamera2.idleMainLooper();
            frontView.release();
            // Robolectric runs no resetter for a shadow named in a test's own @Config.
            ShadowConcurrentCameraManager.reset();
        }
    }

    /** Back at 0, recordings are ordinary again, with their pictures. */
    @Test
    public void zeroRecordsNormally() {
        publishHighSpeed(BACK);
        module.open();
        FakeCamera2.idleMainLooper();
        module.setSlowMotionFrameRate(240);
        module.setSlowMotionFrameRate(0);

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertFalse(failed.get());
        assertTrue(module.isRecording());
    }

    /** A slow-motion recording takes no picture, so none is offered while one is asked for. */
    @Test
    public void slowMotionOffersNoSnapshot() {
        publishHighSpeed(BACK);
        module.open();
        FakeCamera2.idleMainLooper();
        assertTrue(module.isSnapshotWhileRecordingSupported());

        module.setSlowMotionFrameRate(240);

        assertFalse(module.isSnapshotWhileRecordingSupported());
    }

    /**
     * A slow-motion session is a high-speed one with no still, recording at the size published
     * for its rate, with its preview held to the same size.
     */
    @Test
    public void aSlowMotionSessionIsHighSpeedWithoutAStill() {
        module.open();
        FakeCamera2.idleMainLooper();
        VideoSession.HighSpeed highSpeed =
                new VideoSession.HighSpeed(FakeCamera2.SIZE_720P, AT_240);

        VideoSession slowMotion = new VideoSession(module, output, highSpeed);
        VideoSession ordinary = new VideoSession(module, output);

        assertTrue(slowMotion.isHighSpeed());
        assertTrue("its encoder waits for the camera to hand back its batch",
                slowMotion.isDrawnIntoAfterAbort());
        assertFalse(slowMotion.hasStillCapture());
        assertEquals(240, highSpeed.getFrameRate());
        assertFalse(ordinary.isHighSpeed());
        assertFalse(ordinary.isDrawnIntoAfterAbort());
        slowMotion.close();
        ordinary.close();
    }

    /** The rate set is kept, and a negative one is refused. */
    @Test
    public void theRateIsKept() {
        assertEquals(0, module.getSlowMotionFrameRate());
        module.setSlowMotionFrameRate(120);
        assertEquals(120, module.getSlowMotionFrameRate());
        try {
            module.setSlowMotionFrameRate(-1);
            throw new AssertionError("a negative rate was accepted");
        } catch (IllegalArgumentException expected) {
            assertEquals(120, module.getSlowMotionFrameRate());
        }
    }

    /**
     * 120 is recorded from the 240 session the S25 holds at the same size, keeping every second
     * frame: its 120 session gives them four at a time, 4.2 ms apart, then nothing for 21 ms.
     * 240 runs as it is.
     */
    @Test
    public void aRateWithAHeldMultipleIsRecordedFromIt() {
        StreamConfigurationMap map = publishHighSpeed(BACK);

        VideoSession.HighSpeed at120 =
                Camera2Module.highSpeedFor(map, 120, CameraView.Quality.HIGH, 29);
        assertEquals(FakeCamera2.SIZE_1080P, at120.mSize);
        assertEquals(AT_240, at120.mFrameRateRange);
        assertEquals(120, at120.getFrameRate());
        assertTrue(at120.dropsFrames());

        VideoSession.HighSpeed at240 =
                Camera2Module.highSpeedFor(map, 240, CameraView.Quality.HIGH, 29);
        assertEquals(AT_240, at240.mFrameRateRange);
        assertEquals(240, at240.getFrameRate());
        assertFalse(at240.dropsFrames());
    }

    /** Before API 29 no encoder can be told to drop frames, so 120 runs at 120. */
    @Test
    public void beforeApi29TheRateRunsAsItIs() {
        StreamConfigurationMap map = publishHighSpeed(BACK);

        VideoSession.HighSpeed at120 =
                Camera2Module.highSpeedFor(map, 120, CameraView.Quality.HIGH, 28);

        assertEquals(AT_120, at120.mFrameRateRange);
        assertFalse(at120.dropsFrames());
    }

    /** At a size with no 240 held, 120 runs at 120. */
    @Test
    public void aSizeWithoutAHeldMultipleRunsAsItIs() {
        StreamConfigurationMap map = publishHighSpeed(BACK);
        doReturn(new Size[] {FakeCamera2.SIZE_720P}).when(map).getHighSpeedVideoSizesFor(AT_240);

        VideoSession.HighSpeed at120 =
                Camera2Module.highSpeedFor(map, 120, CameraView.Quality.HIGH, 37);

        assertEquals(FakeCamera2.SIZE_1080P, at120.mSize);
        assertEquals(AT_120, at120.mFrameRateRange);
        assertFalse(at120.dropsFrames());
    }

    /**
     * The CameraX backend is told which rates this one records from a faster session, which it
     * hands over rather than record them in bursts itself.
     */
    @Test
    public void cameraXIsToldWhichRatesDropFrames() throws Exception {
        publishHighSpeed(BACK);
        CameraCharacteristics back =
                context.getSystemService(CameraManager.class).getCameraCharacteristics(BACK);

        assertTrue(Camera2Module.slowMotionDropsFrames(back, 120, CameraView.Quality.HIGH));
        assertFalse(Camera2Module.slowMotionDropsFrames(back, 240, CameraView.Quality.HIGH));
        assertFalse(Camera2Module.slowMotionDropsFrames(back, 480, CameraView.Quality.HIGH));
        assertFalse(Camera2Module.slowMotionDropsFrames(null, 120, CameraView.Quality.HIGH));
    }

    /**
     * A recording that keeps every second frame is written by an encoder of its own, told to take
     * no more than 120 frames a second, rather than by MediaRecorder, which cannot drop frames.
     */
    @Test
    @Config(shadows = ShadowSurfaceInputMediaCodec.class)
    public void aRecordingThatDropsFramesIsWrittenByItsOwnEncoder() throws Exception {
        ShadowMediaCodec.addEncoder(MediaFormat.MIMETYPE_VIDEO_AVC,
                new ShadowMediaCodec.CodecConfig(1024, 1024, (in, out) -> out.put(in)));
        StreamConfigurationMap map = publishHighSpeed(BACK);
        module.open();
        FakeCamera2.idleMainLooper();
        VideoSession session = new VideoSession(module, output,
                new VideoSession.HighSpeed(FakeCamera2.SIZE_1080P, AT_240, 120));
        VideoSession.VideoSurface surface = ReflectionHelpers.getField(session, "mVideoSurface");
        try {
            surface.initialize(map);

            SlowMotionRecorder recorder =
                    ReflectionHelpers.getField(surface, "mSlowMotionRecorder");
            assertNotNull("the recording has an encoder of its own", recorder);
            assertNull(ReflectionHelpers.getField(surface, "mMediaRecorder"));
            SlowMotionRecorder.Settings settings = ReflectionHelpers.getField(recorder,
                    "mSettings");
            assertEquals(120, settings.frameRate);
            assertEquals(FakeCamera2.SIZE_1080P, settings.size);
            assertEquals(120f, SlowMotionRecorder.videoFormat(settings, null)
                    .getFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER), 0f);
        } finally {
            surface.close();
            session.close();
            ShadowMediaCodec.clearCodecs();
        }
    }

    /** No sizes for a range, as an inconsistent camera might publish, offer nothing to record at. */
    @Test
    public void aRangeWithoutSizesIsNotRecorded() {
        StreamConfigurationMap map = publishHighSpeed(BACK);
        doReturn(new Size[0]).when(map).getHighSpeedVideoSizesFor(AT_240);
        module.open();
        FakeCamera2.idleMainLooper();
        module.setSlowMotionFrameRate(240);

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue("expected onFailure", failed.get());
        assertFalse(module.isRecording());
    }

    /**
     * Gives a camera the high-speed capability and the S25 Ultra back camera's configurations:
     * 120 at 1080p and 720p, 240 at both, each free to drop and held.
     */
    private StreamConfigurationMap publishHighSpeed(String id) {
        try {
            CameraCharacteristics characteristics =
                    context.getSystemService(CameraManager.class).getCameraCharacteristics(id);
            StreamConfigurationMap map = spy(characteristics.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP));
            doReturn(new Range[] {UP_TO_120, AT_120, UP_TO_240, AT_240})
                    .when(map).getHighSpeedVideoFpsRanges();
            doReturn(new Size[] {FakeCamera2.SIZE_1080P, FakeCamera2.SIZE_720P})
                    .when(map).getHighSpeedVideoSizes();
            doAnswer(invocation -> {
                Range<?> range = invocation.getArgument(0);
                if (Arrays.asList(UP_TO_120, AT_120, UP_TO_240, AT_240).contains(range)) {
                    return new Size[] {FakeCamera2.SIZE_1080P, FakeCamera2.SIZE_720P};
                }
                throw new IllegalArgumentException("not a published range: " + range);
            }).when(map).getHighSpeedVideoSizesFor(any());
            FakeCamera2.setCharacteristic(context, id,
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP, map);
            FakeCamera2.setCharacteristic(context, id,
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, new int[] {
                            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE,
                            CameraMetadata
                                    .REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO});
            return map;
        } catch (CameraAccessException error) {
            throw new AssertionError(error);
        }
    }
}
