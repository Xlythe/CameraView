package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.graphics.ImageFormat;
import android.media.FakeImage;
import android.media.ImageReader;
import android.view.Surface;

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
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Frame analysis started on a Camera2 view during a recording. Where GL runs, the recording is
 * carried on into a session built with the frames beside it, as a lens switch carries one to the
 * other camera, so the frames come while it runs: the same recorder writes the same file, and it
 * is reported once, when it stops. Before #745 the frames waited for the recording to end. A
 * recording a renderer draws, which every SDR one is where GL runs, goes on being drawn by it. A
 * recording the camera writes straight into the recorder, as it does where GL does not run, goes
 * on being written that way, rather than switched to GL's buffers mid-recording, which a phone's
 * recorder can take without writing any of them into the file.
 *
 * <p>StreamSessionTest carries a stream other than frames the same way. What the file holds
 * across the frames joining it is measured on a device, in
 * AnalysisDuringRecordingDeviceTest.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class})
public class Camera2StreamDuringRecordingTest {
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
    /** How many frames the analyzer has been handed. */
    private final AtomicInteger analyzed = new AtomicInteger();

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
        if (cameraView.isAnalyzingFrames()) {
            cameraView.stopFrameAnalysis();
        }
        cameraView.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        assertFalse("a recording's renderer outlives the test", renderers.awaitGone());
    }

    /**
     * Frames asked for once the recorder runs are read from the recording's next session, which
     * the same recorder records on from, and the analyzer is handed them during the recording.
     * Where GL does not run, the camera writes the recording straight into the recorder, and
     * goes on doing so beside the frames.
     */
    @Test
    @Config(shadows = {ShadowUnavailableEgl.class})
    public void framesAskedForDuringARecordingComeWhileItRuns() throws Exception {
        record();
        VideoSession recording = activeVideoSession();
        assertEquals("without GL, the camera writes the recording straight into the recorder",
                RecordingPath.CAMERA, recording.getRecordingPath());
        Object recorder = recorderOf(recording);

        assertTrue(cameraView.startFrameAnalysis(frame -> analyzed.incrementAndGet()));
        awaitCarried();

        assertCarriedBesideTheFrames(recorder);
        VideoSession carried = activeVideoSession();
        assertEquals("the camera goes on writing it", RecordingPath.CAMERA,
                carried.getRecordingPath());
        assertTrue("into the recorder, from the recording's session",
                carried.getSurfaces().contains(recorderSurfaceOf(carried)));
        assertFalse("nothing draws it through GL", renderers.isRunning());
        ImageReader frames = ShadowInjectableImageReader.latestReader(ImageFormat.YUV_420_888);
        ShadowInjectableImageReader.offerImage(frames,
                FakeImage.yuv(frames.getWidth(), frames.getHeight()));
        CaptureResultsAccess.idleUntil(FakeCamera2::idleMainLooper, () -> analyzed.get() > 0);
        assertEquals("the analyzer is handed the frame", 1, analyzed.get());
        assertTrue("during the recording", cameraView.isRecording());
        assertTrue(results.isEmpty());

        stop();
        assertOneReport();
        assertFalse("the renderer goes with the recording", renderers.awaitGone());
    }

    /**
     * Frames asked for while the recorder still waits for the camera's first frame are carried
     * into the recording once it runs, rather than left for its end.
     */
    @Test
    public void framesAskedForAsTheRecorderStartsJoinOnceItRuns() throws Exception {
        // The recorder starts on the first frame the recording's session captures.
        ShadowCallbackCameraCaptureSession.setDeliverCallbacks(false);
        file = folder.newFile("a.mp4");
        cameraView.startRecording(file, results::add);
        FakeCamera2.idleMainLooper();
        VideoSession recording = activeVideoSession();
        assertFalse("the recorder waits for a frame", recording.isRecording());
        Object recorder = recorderOf(recording);

        assertTrue(cameraView.startFrameAnalysis(frame -> analyzed.incrementAndGet()));
        // The frame stream attaches from a thread of its own, and the module notes it waits.
        CaptureResultsAccess.idleUntil(FakeCamera2::idleMainLooper, () -> ReflectionHelpers
                .<Boolean>getField(module, "mStreamAwaitsRecording"));
        assertTrue("the frames wait for the recorder to run",
                ReflectionHelpers.<Boolean>getField(module, "mStreamAwaitsRecording"));
        assertSame("nothing is carried before the recorder runs", recording,
                activeVideoSession());

        ShadowCallbackCameraCaptureSession.setDeliverCallbacks(true);
        ShadowCallbackCameraCaptureSession.deliverRepeatingFrame();
        awaitCarried();

        assertCarriedBesideTheFrames(recorder);
        stop();
        assertOneReport();
    }

    /** A back recording, which a renderer of its own draws, goes on being drawn by it. */
    @Test
    public void aBackRecordingItsRendererDrawsKeepsItBesideTheFrames() throws Exception {
        assertKeptByItsRenderer();
    }

    /** So does a front one, mirrored like its preview is. */
    @Test
    public void aRecordingItsRendererDrawsKeepsItBesideTheFrames() throws Exception {
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        CaptureResultsAccess.idleUntil(FakeCamera2::idleMainLooper,
                () -> cameraView.getLensFacing() == CameraView.LensFacing.FRONT);
        assertKeptByItsRenderer();
    }

    /**
     * Records, asks for frames, and checks the recording goes on being drawn by its renderer, in
     * a session beside the frames.
     */
    private void assertKeptByItsRenderer() throws Exception {
        record();
        VideoSession recording = activeVideoSession();
        assertEquals(RecordingPath.RECORDING_RENDERER, recording.getRecordingPath());
        Object recorder = recorderOf(recording);
        FrameRenderThread renderer = rendererOf(recording);

        assertTrue(cameraView.startFrameAnalysis(frame -> analyzed.incrementAndGet()));
        awaitCarried();

        assertCarriedBesideTheFrames(recorder);
        VideoSession carried = activeVideoSession();
        assertEquals(RecordingPath.RECORDING_RENDERER, carried.getRecordingPath());
        assertSame("the renderer drawing it carries on", renderer, rendererOf(carried));
        stop();
        assertOneReport();
    }

    /** Waits for the recording to be carried into a session beside the frames. */
    private void awaitCarried() throws Exception {
        CaptureResultsAccess.idleUntil(FakeCamera2::idleMainLooper, () -> {
            Object session = ReflectionHelpers.getField(module, "mActiveSession");
            return session instanceof VideoSession && ((VideoSession) session).isCarried()
                    && ((VideoSession) session).carriesStream();
        });
    }

    /**
     * Checks that the recording runs on, carried by the recorder given into a session that
     * fills the frames' reader.
     */
    private void assertCarriedBesideTheFrames(Object recorder) {
        VideoSession carried = activeVideoSession();
        assertTrue("the recording is carried into a new session", carried.isCarried());
        assertSame("the same recorder writes the same file", recorder, recorderOf(carried));
        assertTrue("the recording runs on", cameraView.isRecording());
        ImageReader frames = ShadowInjectableImageReader.latestReader(ImageFormat.YUV_420_888);
        assertNotNull("the frames are read", frames);
        assertTrue("from the recording's session",
                carried.getSurfaces().contains(frames.getSurface()));
        assertTrue("nothing is reported before it stops", results.isEmpty());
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

    /** The surface the recorder takes its frames from. */
    private static Surface recorderSurfaceOf(VideoSession session) {
        VideoSession.VideoSurface recorder = ReflectionHelpers.getField(session, "mVideoSurface");
        return recorder.getSurface();
    }

    private static FrameRenderThread rendererOf(VideoSession session) {
        return ReflectionHelpers.getField(session, "mRecordingRenderer");
    }
}
