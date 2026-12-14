package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.util.Size;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResultsAccess;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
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

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * What part of the next camera's frames a recording carried through a lens switch draws: the part
 * that camera's preview shows, as on the camera the recording started on, so the file's field of
 * view matches the preview on both sides of the switch.
 *
 * <p>Both cameras write a 2400x1080 preview, as a phone with a 20:9 screen does, beside a
 * 1920x1080 recording stream, and the view is 1080x2340. The preview shows 3900x1800 of the
 * 4000x3000 sensor, which is 1872x864 of the recording stream and 2340x1080 of the preview
 * stream; the recording stream cut to the view's shape alone would show 1920x886, 2.5% more of
 * the scene each way. What a renderer draws is read from the matrix it was handed, as the part of
 * its input it samples: the GPU work is measured on a device, in
 * {@code LensSwitchRecordingDeviceTest}.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowConfigurableCameraDevice.class,
        ShadowInjectableImageReader.class})
public class CarriedRecordingCropTest {
    /** The size of a 20:9 screen's preview stream. */
    private static final Size SCREEN = new Size(2400, 1080);

    /** How close two fractions of a side have to be: half a pixel of 1080. */
    private static final float TOLERANCE = 0.5f / 1080;

    /** What a camera's SurfaceTexture reports for an upright frame: a vertical flip. */
    private static final float[] CAMERA_FLIP = {
            1, 0, 0, 0,
            0, -1, 0, 0,
            0, 0, 1, 0,
            0, 1, 0, 1};

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The view under test, on Camera2. */
    private FakeCamera2.TestCameraView cameraView;
    /** The view's Camera2 module. */
    private Camera2Module module;

    @Before
    public void setUp() throws Exception {
        Application context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(context);
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        // Confirms the screen-shaped preview, larger than the one every camera guarantees.
        ShadowConfigurableCameraDevice.setSessionConfigurationSupported(true);
        FakeCamera2.addOutputSize(context, FakeCamera2.BACK_ID, SCREEN);
    }

    @After
    public void tearDown() {
        if (cameraView != null) {
            cameraView.close();
            FakeCamera2.idleMainLooper();
            cameraView.release();
        }
        ShadowConfigurableCameraDevice.reset();
    }

    /**
     * Without an effect, the front camera's frames are drawn by a renderer from its recording
     * stream, which is cut to what the front preview shows, as the back's was: 1872x864 of
     * 1920x1080 on both sides of the switch, not the 1920x886 the file's shape alone keeps.
     */
    @Test
    public void aCarriedRecordingDrawsWhatTheNextPreviewShows() throws Exception {
        givenTheFrontListsTheScreensSize();
        open();
        record();
        VideoSession before = activeVideoSession();
        assertEquals(RecordingPath.RECORDING_RENDERER, before.getRecordingPath());
        assertEquals(new Size(1872, 864), recordedSize(before));
        float[] back = sampledPart(rendererOf(before), recorderOf(before));
        assertPart("the back camera's stream", 1872f / 1920, 864f / 1080, back);

        cameraView.toggleCamera();
        VideoSession after = awaitCarriedOntoTheFront();

        assertEquals(SCREEN, previewSize(after));
        assertEquals(FakeCamera2.SIZE_1080P, ReflectionHelpers.getField(after,
                "mCarriedInputSize"));
        assertPart("the front camera's stream, as its preview shows it",
                1872f / 1920, 864f / 1080, sampledPart(rendererOf(after), recorderOf(after)));
    }

    /**
     * Through an effect, the front camera's frames are drawn from its preview stream, cut to what
     * the view shows of it: 2340x1080 of 2400x1080 on both sides of the switch, which has the
     * file's shape. The effect keeps the recorder as an output, carried on to the new camera.
     */
    @Test
    public void aCarriedEffectRecordingDrawsWhatTheNextPreviewShows() throws Exception {
        givenTheFrontListsTheScreensSize();
        cameraView = laidOutView();
        cameraView.setFrameRenderer(frame -> false);
        open();
        record();
        VideoSession before = activeVideoSession();
        assertEquals(RecordingPath.EFFECT, before.getRecordingPath());
        FrameRenderThread effect = module.getEffect();
        assertNotNull(effect);
        assertPart("the back camera's preview stream", 2340f / 2400, 1f,
                sampledPart(effect, recorderOf(before)));

        cameraView.toggleCamera();
        VideoSession after = awaitCarriedOntoTheFront();

        assertEquals(RecordingPath.EFFECT, after.getRecordingPath());
        assertEquals(SCREEN, previewSize(after));
        assertPart("the front camera's preview stream", 2340f / 2400, 1f,
                sampledPart(module.getEffect(), recorderOf(after)));
    }

    /**
     * A front camera that lists no screen-shaped size previews 1920x1080, which the view shows
     * 1920x886 of. The effect draws that part of the front's own preview stream, not the part
     * the back's 20:9 preview would have shown, which is 2.5% less of the scene.
     */
    @Test
    public void anEffectDrawsWhatAPreviewOfAnotherShapeShows() throws Exception {
        cameraView = laidOutView();
        cameraView.setFrameRenderer(frame -> false);
        open();
        record();
        assertEquals(RecordingPath.EFFECT, activeVideoSession().getRecordingPath());

        cameraView.toggleCamera();
        VideoSession after = awaitCarriedOntoTheFront();

        assertEquals(FakeCamera2.SIZE_1080P, previewSize(after));
        assertPart("the front camera's 16:9 preview stream", 1f, 886f / 1080,
                sampledPart(module.getEffect(), recorderOf(after)));
    }

    /**
     * The quality the view asks for during a recording is for the next one: the camera the
     * recording is carried on to writes its frames at the quality it was set up at, rather than
     * scaling a smaller stream up to the file's size.
     */
    @Test
    public void theNextCameraRecordsAtTheRecordingsQuality() throws Exception {
        givenTheFrontListsTheScreensSize();
        open();
        record();
        cameraView.setQuality(CameraView.Quality.LOW);
        FakeCamera2.idleMainLooper();
        assertTrue("the recording runs on", cameraView.isRecording());

        cameraView.toggleCamera();
        VideoSession after = awaitCarriedOntoTheFront();

        assertEquals(FakeCamera2.SIZE_1080P, ReflectionHelpers.getField(after,
                "mCarriedInputSize"));
        assertEquals(new Size(1872, 864), recordedSize(after));
    }

    /** Has the front camera list the screen-shaped size too, as most such phones' do. */
    private static void givenTheFrontListsTheScreensSize() throws Exception {
        FakeCamera2.addOutputSize(RuntimeEnvironment.getApplication(), FakeCamera2.FRONT_ID,
                SCREEN);
    }

    /** A 1080x2340 view, as a 20:9 phone's full-screen viewfinder is laid out. */
    private static FakeCamera2.TestCameraView laidOutView() {
        return FakeCamera2.laidOutCameraView(RuntimeEnvironment.getApplication(), 1080, 2340);
    }

    private void open() {
        if (cameraView == null) {
            cameraView = laidOutView();
        }
        assertEquals(CameraView.Backend.CAMERA2, cameraView.getBackend());
        module = ReflectionHelpers.getField(cameraView, "mCameraModule");
        cameraView.open();
        FakeCamera2.idleMainLooper();
        assertTrue(cameraView.isOpen());
        assertEquals(SCREEN, previewSize(activeSession()));
    }

    private void record() throws Exception {
        cameraView.startRecording(folder.newFile("a.mp4"));
        FakeCamera2.idleMainLooper();
        assertTrue("the recording should have started", cameraView.isRecording());
        assertTrue("the recorder should be running", activeVideoSession().isRecording());
    }

    /** Idles until the recording runs in a session of the front camera, and returns it. */
    private VideoSession awaitCarriedOntoTheFront() throws Exception {
        CaptureResultsAccess.idleUntil(FakeCamera2::idleMainLooper, () -> {
            Object session = ReflectionHelpers.getField(module, "mActiveSession");
            return cameraView.getLensFacing() == CameraView.LensFacing.FRONT
                    && session instanceof VideoSession && ((VideoSession) session).isCarried();
        });
        assertTrue("the recording runs on", cameraView.isRecording());
        return activeVideoSession();
    }

    private Object activeSession() {
        return ReflectionHelpers.getField(module, "mActiveSession");
    }

    private VideoSession activeVideoSession() {
        Object session = activeSession();
        assertTrue("expected a VideoSession, not " + session, session instanceof VideoSession);
        return (VideoSession) session;
    }

    private static Size previewSize(Object session) {
        return ((PreviewSession) session).getPreviewSurface().mSize;
    }

    private static VideoSession.VideoSurface recorderOf(VideoSession session) {
        return ReflectionHelpers.getField(session, "mVideoSurface");
    }

    private static Size recordedSize(VideoSession session) {
        return recorderOf(session).getRecordedSize();
    }

    private static FrameRenderThread rendererOf(VideoSession session) {
        FrameRenderThread renderer = ReflectionHelpers.getField(session, "mRecordingRenderer");
        assertNotNull("the recording has a renderer of its own", renderer);
        return renderer;
    }

    /**
     * The part of its input a renderer samples for the recorder, as fractions of the input's
     * width and height: the extent, in the camera texture, of the corners of the output once
     * they are put through the matrix the renderer draws the recorder with. The camera's
     * texture matrix is a plain flip, so what is left is the backend's turn, mirror and crop.
     */
    private static float[] sampledPart(FrameRenderThread renderer, Object key) throws Exception {
        assertNotNull(renderer);
        AtomicReference<FrameRenderThread.TextureTransform> transform = new AtomicReference<>();
        CountDownLatch read = new CountDownLatch(1);
        // The outputs are the render thread's, so they are read there, after whatever the
        // switch posted to it.
        renderer.getHandler().post(() -> {
            Map<Object, Object> outputs = ReflectionHelpers.getField(renderer, "mOutputs");
            Object output = outputs.get(key);
            if (output != null) {
                transform.set(ReflectionHelpers.getField(output, "mTransform"));
            }
            read.countDown();
        });
        assertTrue("the render thread is running", read.await(5, TimeUnit.SECONDS));
        assertNotNull("the renderer draws the recorder", transform.get());
        float[] matrix = new float[16];
        transform.get().onTextureTransform(CAMERA_FLIP.clone(), matrix);
        float minU = Float.MAX_VALUE;
        float maxU = -Float.MAX_VALUE;
        float minV = Float.MAX_VALUE;
        float maxV = -Float.MAX_VALUE;
        for (float s = 0; s <= 1; s++) {
            for (float t = 0; t <= 1; t++) {
                float u = matrix[0] * s + matrix[4] * t + matrix[12];
                float v = matrix[1] * s + matrix[5] * t + matrix[13];
                minU = Math.min(minU, u);
                maxU = Math.max(maxU, u);
                minV = Math.min(minV, v);
                maxV = Math.max(maxV, v);
            }
        }
        return new float[] {maxU - minU, maxV - minV};
    }

    private static void assertPart(String what, float width, float height, float[] part) {
        assertEquals(what + ": width", width, part[0], TOLERANCE);
        assertEquals(what + ": height", height, part[1], TOLERANCE);
    }
}
