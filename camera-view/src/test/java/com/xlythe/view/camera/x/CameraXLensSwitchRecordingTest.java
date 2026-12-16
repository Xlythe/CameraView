package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraManager;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.camera.core.CameraState;
import androidx.lifecycle.LiveData;

import com.xlythe.view.camera.CameraStateRecorder;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.GlFrame;
import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCameraManager;
import org.robolectric.util.ReflectionHelpers;

import java.util.List;

/**
 * A lens switch asked of a CameraX view during a recording. Where both cameras record alike, the
 * recording is persistent and moves to the other camera; otherwise the switch waits for it.
 *
 * <p>The fake back and front cameras have the same sizes and record SDR, so a plain recording,
 * one with frames drawn into it and a time-lapse can all move between them.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXLensSwitchRecordingTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The host the view is attached to. */
    private FakeCameraXHost host;
    /** The view under test. */
    private CameraView view;
    /** The view's CameraX module. */
    private CameraXModule module;

    @Before
    public void setUp() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        // A provider left by an earlier test class describes that test's cameras and display.
        FakeCameraXHost.shutDownCameraX();
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
        host = new FakeCameraXHost();
        view = host.getCameraView();
        assertEquals(CameraView.Backend.CAMERA_X, view.getBackend());
        module = ReflectionHelpers.getField(view, "mCameraModule");
        view.open();
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
        assertTrue("the shadowed camera opens", FakeCameraXHost.await(() -> {
            LiveData<CameraState> state =
                    ReflectionHelpers.getField(module, "mObservedCameraState");
            return state != null && state.getValue() != null
                    && state.getValue().getType() == CameraState.Type.OPEN;
        }));
    }

    @After
    public void tearDown() {
        if (host != null) {
            view.close();
            FakeCameraXHost.idle();
            host.release();
        }
        // So no later test, in this class or another, binds against cameras from this one.
        FakeCameraXHost.shutDownCameraX();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /**
     * Two cameras that record alike can carry a recording, one with frames drawn into it among
     * them, which an effect of ours draws that the next bind keeps, and a time-lapse, which is
     * drawn into an encoder of ours that no bind starts again.
     */
    @Test
    public void camerasThatRecordAlikeCanSwitch() {
        assertTrue(view.isLensSwitchWhileRecordingSupported());

        view.setTimeLapseSpeed(8);
        assertTrue("a time-lapse", view.isLensSwitchWhileRecordingSupported());

        view.setTimeLapseSpeed(1);
        view.setFrameRenderer(new PlainRenderer());
        FakeCameraXHost.idle();
        assertTrue("frames are drawn",
                ReflectionHelpers.getField(module, "mFrameEffect") != null);
        assertTrue("drawn frames", view.isLensSwitchWhileRecordingSupported());
    }

    /**
     * A switch once the recording has started binds the same recording's VideoCapture to the
     * front camera, and the recording carries on.
     *
     * <p>The switch rebinds on the main thread, within the call. What it did is read straight
     * after, before the main looper runs again: the fake camera feeds no encoder, so the
     * Recorder can end the recording on its own threads at any moment after, which a device
     * does not (LensSwitchRecordingDeviceTest).</p>
     */
    @Test
    public void aRecordingMovesToTheOtherCamera() throws Exception {
        view.startRecording(folder.newFile("a.mp4"));
        assertTrue("the recording starts", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mVideoRecording") != null));
        assertTrue(view.isRecording());
        assertFalse("not until the recorder says it started",
                view.isLensSwitchWhileRecordingSupported());
        // The fake camera feeds no encoder, so the Recorder never says it started; this is what
        // its Start event leaves behind.
        ReflectionHelpers.setField(module, "mVideoStarted", true);
        assertTrue("the recording is persistent",
                ReflectionHelpers.<Boolean>getField(module, "mPersistent"));
        assertTrue(view.isLensSwitchWhileRecordingSupported());
        Object recording = ReflectionHelpers.getField(module, "mVideoRecording");
        Object capture = ReflectionHelpers.getField(module, "mVideoCapture");
        Object backCamera = ReflectionHelpers.getField(module, "mActiveCamera");

        view.toggleCamera();

        String state = "state " + ReflectionHelpers.getField(module, "mState")
                + ", pending lens " + ReflectionHelpers.getField(module, "mPendingLensFacing");
        assertEquals(state, CameraView.LensFacing.FRONT, view.getLensFacing());
        assertTrue("the recording carries on: " + state, view.isRecording());
        assertSame(state, recording, ReflectionHelpers.getField(module, "mVideoRecording"));
        assertSame("the same VideoCapture is kept: " + state,
                capture, ReflectionHelpers.getField(module, "mVideoCapture"));
        assertTrue("a camera is bound: " + state, module.isCameraBoundForTesting());
        assertNotSame("the front camera is bound: " + state,
                backCamera, ReflectionHelpers.getField(module, "mActiveCamera"));
        assertTrue("the VideoCapture is bound to it: " + state, ReflectionHelpers
                .<List<?>>getField(module, "mBoundUseCases").contains(capture));
    }

    /**
     * A time-lapse is recorded into an encoder of ours, drawn from the preview's stream by the
     * effect on the preview, rather than through CameraX's Recorder. A switch binds the front
     * camera under it, and the same render thread goes on drawing the same recording from the
     * front camera's frames.
     *
     * <p>The fake camera feeds no frames, so the file is never written; what is checked is the
     * recording and who draws it, read straight after the switch, as above.</p>
     */
    @Test
    public void aTimeLapseMovesToTheOtherCamera() throws Exception {
        view.setTimeLapseSpeed(2);
        FakeCameraXHost.idle();
        view.startRecording(folder.newFile("a.mp4"));
        assertTrue("the time-lapse starts", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mOwnRecording") != null));
        assertTrue(view.isRecording());
        assertNull("CameraX's Recorder doesn't record it",
                ReflectionHelpers.getField(module, "mVideoCapture"));
        assertNull(ReflectionHelpers.getField(module, "mVideoRecording"));
        assertTrue("it can move", view.isLensSwitchWhileRecordingSupported());
        Object recording = ReflectionHelpers.getField(module, "mOwnRecording");
        Object drawnBy = ReflectionHelpers.getField(module, "mFramesSource");
        assertNotNull("an effect on the preview draws it", drawnBy);
        Object backCamera = ReflectionHelpers.getField(module, "mActiveCamera");

        view.toggleCamera();

        String state = "state " + ReflectionHelpers.getField(module, "mState")
                + ", pending lens " + ReflectionHelpers.getField(module, "mPendingLensFacing");
        assertEquals(state, CameraView.LensFacing.FRONT, view.getLensFacing());
        assertTrue("the time-lapse carries on: " + state, view.isRecording());
        assertSame("the same time-lapse: " + state,
                recording, ReflectionHelpers.getField(module, "mOwnRecording"));
        assertSame("drawn by the same effect: " + state,
                drawnBy, ReflectionHelpers.getField(module, "mFramesSource"));
        assertTrue("a camera is bound: " + state, module.isCameraBoundForTesting());
        assertNotSame("the front camera is bound: " + state,
                backCamera, ReflectionHelpers.getField(module, "mActiveCamera"));

        view.stopRecording();
        assertTrue("the time-lapse ends", FakeCameraXHost.await(() -> !view.isRecording()));
    }

    /**
     * A time-lapse of ours is written at the size the Recorder wrote one at: the quality's size,
     * upright, cut about its middle to the view's shape where a view port cuts the preview.
     */
    @Test
    public void aTimeLapseIsWrittenUprightInTheViewsShape() {
        assertEquals("a portrait view", new Size(886, 1920), CameraXModule.ownRecordingSize(
                new Size(1920, 1080), 90, 1080, 2340));
        assertEquals("a landscape view", new Size(1920, 886), CameraXModule.ownRecordingSize(
                new Size(1920, 1080), 0, 2340, 1080));
        assertEquals("a nearly square view keeps the width", new Size(1080, 1078),
                CameraXModule.ownRecordingSize(new Size(1920, 1080), 270, 1000, 999));
        assertEquals("no view port", new Size(1080, 1920), CameraXModule.ownRecordingSize(
                new Size(1920, 1080), 90, 0, 0));
    }

    /**
     * Moving the recording to the front camera tells the front lens's first frame once, as a
     * switch without a recording does. CameraX binds the front camera while the back one streams
     * on into the view until it closes, and those frames are not the front lens's.
     */
    @Test
    public void aCarriedSwitchTellsTheNextPreviewOnce() throws Exception {
        CameraStateRecorder states = new CameraStateRecorder();
        view.setOnCameraStateChangedListener(states);
        CameraStateRecorder.showFrame(view);
        view.startRecording(folder.newFile("a.mp4"));
        assertTrue("the recording starts", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mVideoRecording") != null));
        // What the Recorder's Start event leaves behind, which the fake camera never sends.
        ReflectionHelpers.setField(module, "mVideoStarted", true);
        // The recording binds again, and the view counts a frame as the preview's only once that
        // binding's camera has begun capturing, which the camera's thread posts to this one.
        assertTrue("the back camera captures for the recording's binding",
                FakeCameraXHost.await(module::isPreviewStreaming));
        CameraStateRecorder.showFrame(view);
        assertEquals("the back lens, told once", 1, states.previewStarts());
        CameraCaptureSession backSession = ShadowCallbackCameraCaptureSession.getLastSession();
        // The front camera reports no capture until the test lets it, as one still opening does.
        ShadowCallbackCameraCaptureSession.setDeliverCallbacks(false);

        view.toggleCamera();

        assertEquals(CameraView.LensFacing.FRONT, view.getLensFacing());
        assertTrue("the recording carries on", view.isRecording());
        // The back camera's last frames, still reaching the view.
        CameraStateRecorder.showFrame(view);
        CameraStateRecorder.showFrame(view);
        assertEquals("the back camera's frames are not the front's", 1, states.previewStarts());

        assertTrue("the front camera's session starts", FakeCameraXHost.await(() ->
                ShadowCallbackCameraCaptureSession.getLastSession() != backSession));
        ShadowCallbackCameraCaptureSession.setDeliverCallbacks(true);
        ShadowCallbackCameraCaptureSession.deliverRepeatingFrame();
        assertTrue("the front lens is told", FakeCameraXHost.await(() -> {
            CameraStateRecorder.showFrame(view);
            return states.previewStarts() == 2;
        }));
        CameraStateRecorder.showFrame(view);
        assertEquals("the front lens, told once", 2, states.previewStarts());
    }

    /**
     * A 4:3 recording is bound at each camera's own 4:3 size, so the switch is judged at those:
     * the back camera lists 1440x1080 and the front only 640x480, though both record 1920x1080
     * at 16:9. CameraX's Recorder can't carry the 4:3 one on, so it is recorded by us, and the
     * switch is offered for it too (see CameraXOwnRecordingTest).
     */
    @Test
    public void a4By3RecordingTheCamerasRecordAtDifferentSizesIsOurs() throws Exception {
        reopenWithA4By3SizeOnTheBackOnly();
        assertTrue("16:9 records alike", view.isLensSwitchWhileRecordingSupported());

        view.setAspectRatio(CameraView.AspectRatio.RATIO_4_3);
        FakeCameraXHost.idle();
        assertTrue("4:3 too", view.isLensSwitchWhileRecordingSupported());

        view.startRecording(folder.newFile("a.mp4"));
        assertTrue("recorded by us", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mOwnRecording") != null));
        assertNull(ReflectionHelpers.getField(module, "mVideoRecording"));
        view.stopRecording();
        assertTrue(FakeCameraXHost.await(() -> !view.isRecording()));
    }

    /**
     * A shape and quality asked for during a recording are for the next one: whether this one
     * can move is judged for the Recorder it has, here a 16:9 one, which binds alike on both.
     */
    @Test
    public void aShapeAskedForDuringTheRecordingDoesNotDecideTheSwitch() throws Exception {
        reopenWithA4By3SizeOnTheBackOnly();
        view.startRecording(folder.newFile("a.mp4"));
        assertTrue("the recording starts", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mVideoRecording") != null));
        ReflectionHelpers.setField(module, "mVideoStarted", true);
        assertTrue(view.isLensSwitchWhileRecordingSupported());

        view.setAspectRatio(CameraView.AspectRatio.RATIO_4_3);
        view.setQuality(CameraView.Quality.LOW);
        FakeCameraXHost.idle();

        assertTrue("the 16:9 recording still moves", view.isLensSwitchWhileRecordingSupported());
    }

    /**
     * Closes the view and opens a new one on cameras where only the back lists 1440x1080, which
     * CameraX reads as it starts.
     */
    private void reopenWithA4By3SizeOnTheBackOnly() {
        view.close();
        FakeCameraXHost.idle();
        host.release();
        FakeCameraXHost.shutDownCameraX();
        // The new host registers both cameras again, with the back's extra size.
        ShadowCameraManager cameras = Shadow.extract(
                RuntimeEnvironment.getApplication().getSystemService(CameraManager.class));
        cameras.removeCamera(FakeCamera2.BACK_ID);
        cameras.removeCamera(FakeCamera2.FRONT_ID);
        host = new FakeCameraXHost(() -> {
            try {
                FakeCamera2.addOutputSize(RuntimeEnvironment.getApplication(),
                        FakeCamera2.BACK_ID, new Size(1440, 1080));
            } catch (CameraAccessException e) {
                throw new AssertionError(e);
            }
        });
        view = host.getCameraView();
        module = ReflectionHelpers.getField(view, "mCameraModule");
        view.open();
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
        assertTrue("the shadowed camera opens", FakeCameraXHost.await(() -> {
            LiveData<CameraState> state =
                    ReflectionHelpers.getField(module, "mObservedCameraState");
            return state != null && state.getValue() != null
                    && state.getValue().getType() == CameraState.Type.OPEN;
        }));
    }

    /**
     * A recording with frames drawn into it moves to the front camera, drawn by the caller's
     * renderer through the same effect, from a stream of the front camera's own.
     */
    @Test
    public void aDrawnRecordingMovesToTheOtherCamera() throws Exception {
        view.setFrameRenderer(new PlainRenderer());
        FakeCameraXHost.idle();
        startAndMarkStarted();
        FrameEffect effect = ReflectionHelpers.getField(module, "mFrameEffect");
        assertNotNull("frames are drawn", effect);
        Object processor = ReflectionHelpers.getField(effect, "mRecordingProcessor");
        assertNotNull("the recording is drawn from a stream of its own", processor);

        String state = switchToTheFront();

        assertSame("the same effect draws it: " + state, effect,
                ReflectionHelpers.getField(module, "mFrameEffect"));
        Object next = ReflectionHelpers.getField(effect, "mRecordingProcessor");
        assertNotNull("a stream for the front camera: " + state, next);
        assertNotSame("taken from the front camera: " + state, processor, next);
    }

    /**
     * Starts a recording and leaves what the Recorder's Start event would, which the fake camera
     * never sends. The recording is then persistent and can move.
     */
    private void startAndMarkStarted() throws Exception {
        view.startRecording(folder.newFile("a.mp4"));
        assertTrue("the recording starts", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mVideoRecording") != null));
        ReflectionHelpers.setField(module, "mVideoStarted", true);
        assertTrue("the recording is persistent",
                ReflectionHelpers.<Boolean>getField(module, "mPersistent"));
        assertTrue(view.isLensSwitchWhileRecordingSupported());
    }

    /**
     * Toggles to the front camera and checks that the same recording and VideoCapture are bound
     * to it, read before the main looper runs again (see {@link #aRecordingMovesToTheOtherCamera}).
     *
     * @return the module's state, for the caller's messages
     */
    @NonNull
    private String switchToTheFront() {
        Object recording = ReflectionHelpers.getField(module, "mVideoRecording");
        Object capture = ReflectionHelpers.getField(module, "mVideoCapture");
        Object backCamera = ReflectionHelpers.getField(module, "mActiveCamera");

        view.toggleCamera();

        String state = "state " + ReflectionHelpers.getField(module, "mState")
                + ", pending lens " + ReflectionHelpers.getField(module, "mPendingLensFacing");
        assertEquals(state, CameraView.LensFacing.FRONT, view.getLensFacing());
        assertTrue("the recording carries on: " + state, view.isRecording());
        assertSame(state, recording, ReflectionHelpers.getField(module, "mVideoRecording"));
        assertSame("the same VideoCapture is kept: " + state,
                capture, ReflectionHelpers.getField(module, "mVideoCapture"));
        assertNotSame("the front camera is bound: " + state,
                backCamera, ReflectionHelpers.getField(module, "mActiveCamera"));
        assertTrue("the VideoCapture is bound to it: " + state, ReflectionHelpers
                .<List<?>>getField(module, "mBoundUseCases").contains(capture));
        return state;
    }

    /** A renderer that draws the camera's frames as they are. */
    private static final class PlainRenderer implements FrameRenderer {
        @Override
        public boolean onDrawFrame(@NonNull GlFrame frame) {
            return false;
        }
    }
}
