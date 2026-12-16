package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.util.Range;
import android.util.Size;

import com.xlythe.view.camera.CameraStateRecorder;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResult;
import com.xlythe.view.camera.CaptureResultsAccess;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowUnavailableEgl;
import com.xlythe.view.camera.v2.VideoSession.RecordingPath;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A lens switch asked of a Camera2 view during a recording. Where GL runs, the recording is
 * carried on into the same file, drawn from the other camera; where it does not, the switch waits
 * for the recording to be reported, and the recording runs on.
 *
 * <p>What the other camera's frames look like in the file needs a GPU and is measured on a
 * device, in {@code LensSwitchRecordingDeviceTest}. Robolectric's EGL starts and draws nothing,
 * which is enough to follow the recorder from one camera's session to the next.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class})
public class Camera2LensSwitchRecordingTest {
    /** Holds the files the recordings write, and deletes them after each test. */
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The view under test, on Camera2. */
    private FakeCamera2.TestCameraView cameraView;
    /** The view's Camera2 module. */
    private Camera2Module module;
    /** Every report the recording under test has had, oldest first. */
    private final List<CaptureResult> results = new ArrayList<>();
    /** The file the recording under test writes. */
    private File file;
    /** The recordings' own render threads this test starts, apart from earlier tests' ones. */
    private final RecordingRenderers renderers = new RecordingRenderers();

    @Before
    public void setUp() {
        Application context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(context);
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        assertEquals(CameraView.Backend.CAMERA2, cameraView.getBackend());
        module = ReflectionHelpers.getField(cameraView, "mCameraModule");
        cameraView.open();
        FakeCamera2.idleMainLooper();
        assertTrue(cameraView.isOpen());
    }

    @After
    public void tearDown() throws Exception {
        cameraView.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        assertFalse("a recording's renderer outlives the test", renderers.awaitGone());
    }

    /** Camera2 says it can carry a recording through a switch, before and during one. */
    @Test
    public void camera2SaysItCanSwitchWhileRecording() throws Exception {
        assertTrue(cameraView.isLensSwitchWhileRecordingSupported());
        record();
        assertTrue(cameraView.isLensSwitchWhileRecordingSupported());
    }

    /**
     * A back recording is drawn by a renderer from its first frame, so after a toggle the same
     * renderer draws the front camera into the same recorder, mirrored as the front preview is.
     * The recorder never goes from the camera's frames to a renderer's, which some encoders take
     * without writing them. It is reported once, when it stops.
     */
    @Test
    public void aToggleCarriesTheRecordingToTheFrontCamera() throws Exception {
        record();
        VideoSession before = activeVideoSession();
        assertEquals("drawn from its first frame",
                RecordingPath.RECORDING_RENDERER, before.getRecordingPath());
        Object recorder = recorderOf(before);
        FrameRenderThread renderer = rendererOf(before);

        cameraView.toggleCamera();
        awaitCarriedOnto(CameraView.LensFacing.FRONT);

        assertTrue("the recording runs on", cameraView.isRecording());
        VideoSession after = activeVideoSession();
        assertSame("the same recorder writes the same file", recorder, recorderOf(after));
        assertEquals(RecordingPath.RECORDING_RENDERER, after.getRecordingPath());
        assertSame("the renderer drawing it carries on", renderer, rendererOf(after));
        assertTrue("the front camera's frames are drawn", renderers.isRunning());
        assertTrue("the file holds a mirrored stretch", module.isFrontVideoMirrored());
        assertTrue(results.isEmpty());

        stop();
        assertOneReport();
        assertFalse("the renderer goes with the recording", renderers.awaitGone());
    }

    /**
     * A carried switch tells the front lens's first frame once, as a switch without a recording
     * does, and the session the recording's end leaves on that lens tells nothing more.
     */
    @Test
    public void aCarriedSwitchTellsTheNextPreviewOnce() throws Exception {
        CameraStateRecorder states = new CameraStateRecorder();
        cameraView.setOnCameraStateChangedListener(states);
        CameraStateRecorder.showFrame(cameraView);
        record();
        CameraStateRecorder.showFrame(cameraView);
        assertEquals("the back lens, told once", 1, states.previewStarts());

        cameraView.toggleCamera();
        awaitCarriedOnto(CameraView.LensFacing.FRONT);
        assertEquals("the front lens has shown nothing yet", 1, states.previewStarts());
        CameraStateRecorder.showFrame(cameraView);
        CameraStateRecorder.showFrame(cameraView);
        assertEquals("the front lens, told once", 2, states.previewStarts());

        stop();
        CameraStateRecorder.showFrame(cameraView);
        assertEquals("the same lens after the recording", 2, states.previewStarts());
        assertOneReport();
    }

    /** A front recording keeps its renderer through a toggle to the back camera. */
    @Test
    public void aFrontRecordingKeepsItsRendererOnTheBackCamera() throws Exception {
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        awaitLens(CameraView.LensFacing.FRONT);
        record();
        VideoSession before = activeVideoSession();
        assertEquals(RecordingPath.RECORDING_RENDERER, before.getRecordingPath());
        Object recorder = recorderOf(before);
        FrameRenderThread renderer = rendererOf(before);

        cameraView.toggleCamera();
        awaitCarriedOnto(CameraView.LensFacing.BACK);

        VideoSession after = activeVideoSession();
        assertSame(recorder, recorderOf(after));
        assertSame("the renderer drawing it carries on", renderer, rendererOf(after));
        assertTrue("the file still holds the mirrored front stretch",
                module.isFrontVideoMirrored());

        stop();
        assertOneReport();
    }

    /** A lens set during a recording carries it on the same way. */
    @Test
    public void aLensSetCarriesTheRecording() throws Exception {
        record();
        Object recorder = recorderOf(activeVideoSession());

        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        awaitCarriedOnto(CameraView.LensFacing.FRONT);

        assertTrue(cameraView.isRecording());
        assertSame(recorder, recorderOf(activeVideoSession()));
        stop();
        assertOneReport();
    }

    /**
     * A time-lapse is carried to the front camera like any recording: the same renderer draws
     * the front camera's frames into the same recorder, on the same schedule, so its clock
     * carries on rather than starting again.
     */
    @Test
    public void aTimeLapseIsCarriedOnItsSchedule() throws Exception {
        cameraView.setTimeLapseSpeed(8);
        record();
        assertTrue(cameraView.isLensSwitchWhileRecordingSupported());
        VideoSession before = activeVideoSession();
        assertEquals("drawn from its first frame",
                RecordingPath.RECORDING_RENDERER, before.getRecordingPath());
        Object recorder = recorderOf(before);
        Object timeLapse = ReflectionHelpers.getField(recorder, "mTimeLapse");
        assertNotNull("a renderer keeps the time-lapse's frames", timeLapse);
        FrameRenderThread renderer = rendererOf(before);

        cameraView.toggleCamera();
        awaitCarriedOnto(CameraView.LensFacing.FRONT);

        assertTrue("the time-lapse runs on", cameraView.isRecording());
        VideoSession after = activeVideoSession();
        assertSame("the same recorder writes the same file", recorder, recorderOf(after));
        assertSame("on the same schedule", timeLapse,
                ReflectionHelpers.getField(recorder, "mTimeLapse"));
        assertSame("the renderer drawing it carries on", renderer, rendererOf(after));
        assertTrue(after.drawsTimeLapse());
        stop();
        assertOneReport();
    }

    /**
     * Two toggles in a row, the second before the first camera has opened, come back to the
     * lens the recording started on, still recording into the same file.
     */
    @Test
    public void twoQuickTogglesComeBackStillRecording() throws Exception {
        record();
        Object recorder = recorderOf(activeVideoSession());

        cameraView.toggleCamera();
        cameraView.toggleCamera();
        awaitCarriedOnto(CameraView.LensFacing.BACK);

        assertTrue(cameraView.isRecording());
        assertSame(recorder, recorderOf(activeVideoSession()));
        stop();
        assertOneReport();
    }

    /** A pause asked for while the next camera opens holds, and the recording resumes there. */
    @Test
    @Config(sdk = 37)
    public void aPauseMidSwitchHolds() throws Exception {
        record();

        cameraView.toggleCamera();
        cameraView.pauseRecording();
        awaitCarriedOnto(CameraView.LensFacing.FRONT);
        assertTrue(cameraView.isRecordingPaused());

        cameraView.resumeRecording();
        FakeCamera2.idleMainLooper();
        assertFalse(cameraView.isRecordingPaused());
        stop();
        assertOneReport();
    }

    /** A recording stopped before the next camera has opened is reported, once. */
    @Test
    public void aRecordingStoppedMidSwitchIsReported() throws Exception {
        record();

        cameraView.toggleCamera();
        cameraView.stopRecording();
        FakeCamera2.idleMainLooper();
        CaptureResultsAccess.awaitReports();
        FakeCamera2.idleMainLooper();

        assertFalse(cameraView.isRecording());
        assertOneReport();
        assertFalse("nothing is left drawing", renderers.awaitGone());
        awaitLens(CameraView.LensFacing.FRONT);
    }

    /** Closing the camera mid-switch ends the recording there, with one report. */
    @Test
    public void closingMidSwitchReportsTheRecording() throws Exception {
        record();

        cameraView.toggleCamera();
        cameraView.close();
        FakeCamera2.idleMainLooper();
        CaptureResultsAccess.awaitReports();
        FakeCamera2.idleMainLooper();

        assertFalse(cameraView.isRecording());
        assertOneReport();
        assertFalse(renderers.awaitGone());
    }

    /**
     * Where GL is known not to run, there is nothing to turn the other camera's frames to the
     * file's tag with, so Camera2 says so and a toggle waits for the recording.
     */
    @Test
    @Config(shadows = {ShadowUnavailableEgl.class})
    public void withoutGlAToggleWaitsForTheRecording() throws Exception {
        // A front recording finds GL missing as it starts its renderer.
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        awaitLens(CameraView.LensFacing.FRONT);
        record();
        assertFalse(module.isGlAvailable());
        assertFalse(cameraView.isLensSwitchWhileRecordingSupported());

        cameraView.toggleCamera();
        FakeCamera2.idleMainLooper();
        assertTrue("the recording runs on", cameraView.isRecording());
        assertEquals(CameraView.LensFacing.FRONT, cameraView.getLensFacing());

        stop();
        assertOneReport();
        awaitLens(CameraView.LensFacing.BACK);
    }

    /**
     * A back recording never needed GL, so it is first found missing as the switch starts it:
     * the recording stays on the back camera, and the switch waits for it.
     */
    @Test
    @Config(shadows = {ShadowUnavailableEgl.class})
    public void glFoundMissingAtTheSwitchLeavesTheRecordingWhereItWas() throws Exception {
        record();
        Object recorder = recorderOf(activeVideoSession());

        cameraView.toggleCamera();
        FakeCamera2.idleMainLooper();
        assertTrue("the recording runs on", cameraView.isRecording());
        assertEquals(CameraView.LensFacing.BACK, cameraView.getLensFacing());
        assertSame(recorder, recorderOf(activeVideoSession()));
        assertFalse(cameraView.isLensSwitchWhileRecordingSupported());

        stop();
        assertOneReport();
        awaitLens(CameraView.LensFacing.FRONT);
    }

    /**
     * A slow-motion recording runs in a session with room for nothing between the camera and the
     * recorder, so it is not carried, and Camera2 says so before it starts.
     */
    @Test
    public void slowMotionIsNotCarried() throws Exception {
        publishHighSpeed(FakeCamera2.BACK_ID);
        cameraView.close();
        FakeCamera2.idleMainLooper();
        cameraView.open();
        FakeCamera2.idleMainLooper();
        cameraView.setSlowMotionFrameRate(120);
        assertEquals(120, cameraView.getSlowMotionFrameRate());

        assertFalse(cameraView.isLensSwitchWhileRecordingSupported());
    }

    /** Idles until the camera is on the lens, for ten seconds at most. */
    private void awaitLens(CameraView.LensFacing lens) throws Exception {
        CaptureResultsAccess.idleUntil(FakeCamera2::idleMainLooper,
                () -> cameraView.getLensFacing() == lens);
    }

    /** Idles until the recording runs in a session of the lens it was carried on to. */
    private void awaitCarriedOnto(CameraView.LensFacing lens) throws Exception {
        CaptureResultsAccess.idleUntil(FakeCamera2::idleMainLooper, () -> {
            Object session = ReflectionHelpers.getField(module, "mActiveSession");
            return cameraView.getLensFacing() == lens && session instanceof VideoSession
                    && ((VideoSession) session).isCarried();
        });
        assertEquals(lens, cameraView.getLensFacing());
        assertTrue("the recording should be carried", activeVideoSession().isCarried());
    }

    private void record() throws Exception {
        file = folder.newFile("a.mp4");
        cameraView.startRecording(file, results::add);
        FakeCamera2.idleMainLooper();
        assertTrue("the recording should have started", cameraView.isRecording());
        assertTrue("the recorder should be running", activeVideoSession().isRecording());
    }

    /**
     * Stops the recording and waits for its report, which comes back to the main thread from the
     * reporting thread, and for whatever waited on it.
     */
    private void stop() throws Exception {
        cameraView.stopRecording();
        FakeCamera2.idleMainLooper();
        assertFalse(cameraView.isRecording());
        CaptureResultsAccess.awaitReports();
        FakeCamera2.idleMainLooper();
    }

    /** The recording was reported once, as written to its file. */
    private void assertOneReport() {
        assertEquals("one report: " + results, 1, results.size());
        CaptureResult result = results.get(0);
        assertTrue("written, not " + result, result instanceof CaptureResult.Success);
        assertEquals(file, ((CaptureResult.Success) result).getFile());
    }

    private VideoSession activeVideoSession() {
        Object session = ReflectionHelpers.getField(module, "mActiveSession");
        assertTrue("expected a VideoSession, not " + session, session instanceof VideoSession);
        return (VideoSession) session;
    }

    private static Object recorderOf(VideoSession session) {
        return ReflectionHelpers.getField(session, "mVideoSurface");
    }

    private static FrameRenderThread rendererOf(VideoSession session) {
        return ReflectionHelpers.getField(session, "mRecordingRenderer");
    }

    /** Has the camera publish 120 fps high-speed ranges at 1080p and 720p. */
    private static void publishHighSpeed(String id) throws CameraAccessException {
        Application context = RuntimeEnvironment.getApplication();
        Range<Integer> upTo120 = new Range<>(30, 120);
        Range<Integer> at120 = new Range<>(120, 120);
        CameraCharacteristics characteristics =
                context.getSystemService(CameraManager.class).getCameraCharacteristics(id);
        StreamConfigurationMap map = spy(characteristics.get(
                CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP));
        doReturn(new Range[] {upTo120, at120}).when(map).getHighSpeedVideoFpsRanges();
        doReturn(new Size[] {FakeCamera2.SIZE_1080P, FakeCamera2.SIZE_720P})
                .when(map).getHighSpeedVideoSizes();
        doAnswer(invocation -> {
            Range<?> range = invocation.getArgument(0);
            if (Arrays.asList(upTo120, at120).contains(range)) {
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
    }
}
