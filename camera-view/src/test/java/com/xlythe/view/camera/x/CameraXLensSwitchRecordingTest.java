package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;

import androidx.camera.core.CameraState;
import androidx.lifecycle.LiveData;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;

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

import java.util.List;

/**
 * A lens switch asked of a CameraX view during a recording. Where both cameras record alike, the
 * recording is persistent and moves to the other camera; otherwise the switch waits for it.
 *
 * <p>The fake back and front cameras have the same sizes and record SDR, so a plain recording
 * can move between them, and a time-lapse, drawn through GL, cannot.</p>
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

    /** Two cameras that record alike can carry a recording; a time-lapse cannot. */
    @Test
    public void camerasThatRecordAlikeCanSwitch() {
        assertTrue(view.isLensSwitchWhileRecordingSupported());

        view.setTimeLapseSpeed(8);

        assertFalse("a time-lapse is drawn through GL",
                view.isLensSwitchWhileRecordingSupported());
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

    /** A switch during a time-lapse waits for it, and happens once it is reported. */
    @Test
    public void aTimeLapseSwitchWaitsForTheRecording() throws Exception {
        view.setTimeLapseSpeed(8);
        view.startRecording(folder.newFile("a.mp4"));
        assertTrue("the time-lapse starts", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mVideoRecording") != null));

        // The view keeps the switch for later within the call.
        view.toggleCamera();
        assertTrue("the time-lapse runs on", view.isRecording());
        assertEquals(CameraView.LensFacing.BACK, view.getLensFacing());

        view.stopRecording();
        assertTrue("the time-lapse is reported", FakeCameraXHost.await(() -> !view.isRecording()));
        assertTrue("the front camera binds", FakeCameraXHost.await(
                () -> view.getLensFacing() == CameraView.LensFacing.FRONT));
    }
}
