package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowUnavailableEgl;
import com.xlythe.view.camera.v2.VideoSession.RecordingPath;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.lang.reflect.Field;

/**
 * Which Camera2 recordings go through GL to be mirrored like their preview, and what the module
 * says about the file afterwards.
 *
 * <p>The mirror itself needs a GPU and is asserted on a device, in
 * {@code FrontRecordingMirrorDeviceTest}. Robolectric's EGL starts and draws nothing, which is
 * enough to follow a recording down the path it takes; {@link ShadowUnavailableEgl} stands in for
 * a device where GL will not run.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class RecordingMirrorTest {
    /** The view the module draws into. */
    private FakeCamera2.TestCameraView cameraView;
    /** The Camera2 module under test. */
    private Camera2Module module;
    /** The file the recordings write. */
    private File output;
    /** The recordings' own render threads this test starts, apart from earlier tests' ones. */
    private final RecordingRenderers renderers = new RecordingRenderers();

    @Before
    public void setUp() {
        Context context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        output = new File(context.getCacheDir(), "mirror-test.mp4");
    }

    @After
    public void tearDown() throws Exception {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        assertFalse("a recording's renderer outlives the test", renderers.awaitGone());
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    /**
     * A back recording has nothing to mirror, but is drawn all the same, so that a lens switch
     * never changes what the recorder takes. An HDR one, which is never switched, and any where
     * GL will not run, stay on the camera.
     */
    @Test
    public void aBackRecordingIsDrawnUnlessItIsHdr() {
        assertEquals(RecordingPath.RECORDING_RENDERER,
                VideoSession.recordingPath(false, false, true, false, false, false));
        assertEquals(RecordingPath.CAMERA,
                VideoSession.recordingPath(false, false, true, false, false, true));
        assertEquals(RecordingPath.CAMERA,
                VideoSession.recordingPath(false, false, false, false, false, false));
    }

    @Test
    public void aFrontRecordingIsDrawnToBeMirrored() {
        assertEquals(RecordingPath.RECORDING_RENDERER,
                VideoSession.recordingPath(false, true, true, false, false, false));
    }

    /** Where GL will not run, the recording is made as it always was, and left unmirrored. */
    @Test
    public void aFrontRecordingStaysOnTheCameraWhereGlWillNotRun() {
        assertEquals(RecordingPath.CAMERA,
                VideoSession.recordingPath(false, true, false, false, false, false));
    }

    /**
     * An effect is already drawing the preview, so it draws the recording too, whichever lens
     * it is. GL is plainly running if an effect is.
     */
    @Test
    public void anEffectDrawsEveryRecording() {
        assertEquals(RecordingPath.EFFECT,
                VideoSession.recordingPath(true, false, true, false, false, false));
        assertEquals(RecordingPath.EFFECT,
                VideoSession.recordingPath(true, true, true, false, false, false));
    }

    /** A back recording is drawn by a renderer of its own, unmirrored. */
    @Test
    public void aBackRecordingIsDrawnUnmirrored() {
        module.open();
        FakeCamera2.idleMainLooper();

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue("the recording should have started", module.isRecording());
        assertEquals(RecordingPath.RECORDING_RENDERER, recordingSession().getRecordingPath());
        assertTrue("a back recording should start a renderer", renderers.isRunning());
        assertFalse(module.isFrontVideoMirrored());
    }

    /**
     * A front recording is drawn by a renderer of its own, for as long as it lasts, and the file
     * is reported mirrored after it has stopped - which is when the confirmation asks.
     */
    @Test
    public void aFrontRecordingIsDrawnMirroredAndSaysSo() throws Exception {
        module.setLensFacing(CameraView.LensFacing.FRONT);
        module.open();
        FakeCamera2.idleMainLooper();
        assertTrue(module.isUsingFrontFacingCamera());

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue("the recording should have started", module.isRecording());
        assertEquals(RecordingPath.RECORDING_RENDERER, recordingSession().getRecordingPath());
        assertTrue("a front recording should be drawn by its own renderer",
                renderers.isRunning());
        assertTrue(module.isFrontVideoMirrored());

        module.stopRecording();
        FakeCamera2.idleMainLooper();

        assertFalse("the renderer should go with the recording", renderers.awaitGone());
        assertTrue("the answer has to outlive the recording, for the confirmation",
                module.isFrontVideoMirrored());
        assertTrue("a recording that ran through GL leaves effects on offer",
                module.isFrameEffectSupported());
    }

    /**
     * Where GL will not run, a front recording goes ahead on the camera, unmirrored, and says
     * so; and GL is not offered again, to an effect or to the next recording.
     */
    @Test
    @Config(shadows = {ShadowUnavailableEgl.class})
    public void aFrontRecordingWhereGlWillNotRunIsMadeUnmirrored() {
        module.setLensFacing(CameraView.LensFacing.FRONT);
        module.open();
        FakeCamera2.idleMainLooper();

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue("the recording should have gone ahead without GL", module.isRecording());
        assertEquals(RecordingPath.CAMERA, recordingSession().getRecordingPath());
        assertFalse("a file the camera wrote is not mirrored", module.isFrontVideoMirrored());
        assertFalse(module.isGlAvailable());
        assertFalse(module.isFrameEffectSupported());
    }

    /** The session the module is recording through. */
    private VideoSession recordingSession() {
        try {
            Field field = Camera2Module.class.getDeclaredField("mActiveSession");
            field.setAccessible(true);
            Object session = field.get(module);
            assertTrue("expected a VideoSession, not " + session, session instanceof VideoSession);
            return (VideoSession) session;
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }
}
