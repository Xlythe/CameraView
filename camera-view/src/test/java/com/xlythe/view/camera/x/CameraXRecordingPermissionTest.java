package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;

import androidx.camera.core.CameraState;
import androidx.lifecycle.LiveData;

import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResult;
import com.xlythe.view.camera.CaptureResultRecorder;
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

/**
 * A CameraX recording asked for with sound and without the microphone permission is refused with
 * {@link CameraError.PermissionDenied} for {@link Manifest.permission#RECORD_AUDIO}, as Camera2
 * and the old API refuse it, and the camera stays as it was (#538).
 *
 * <p>A recording without sound, a time-lapse, needs no permission and starts. Robolectric's
 * encoders write nothing, so RecordingWithoutTheMicrophoneDeviceTest shows on a device that the
 * file plays and has no audio track.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXRecordingPermissionTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private FakeCameraXHost host;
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
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA);
        shadowOf(RuntimeEnvironment.getApplication())
                .denyPermissions(Manifest.permission.RECORD_AUDIO);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
        host = new FakeCameraXHost();
        CameraView view = host.getCameraView();
        assertEquals(CameraView.Backend.CAMERA_X, view.getBackend());
        view.open();
        module = ReflectionHelpers.getField(view, "mCameraModule");
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
        boolean opened = FakeCameraXHost.await(
                () -> observedState() != null && observedState().getType() == CameraState.Type.OPEN);
        assertTrue("the shadowed camera opens, but is " + observedState(), opened);
    }

    @After
    public void tearDown() {
        if (host != null) {
            host.getCameraView().close();
            FakeCameraXHost.idle();
            host.release();
        }
        // So no later test, in this class or another, binds against cameras from this one.
        FakeCameraXHost.shutDownCameraX();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** The bound camera's state, as CameraX last reported it. */
    private CameraState observedState() {
        LiveData<CameraState> state = ReflectionHelpers.getField(module, "mObservedCameraState");
        return state == null ? null : state.getValue();
    }

    @Test
    public void aRecordingWithSoundIsRefusedForTheMicrophone() throws Exception {
        CameraView view = host.getCameraView();
        long generation = ReflectionHelpers.getField(module, "mGeneration");
        CaptureResultRecorder recording = new CaptureResultRecorder();

        view.startRecording(folder.newFile("a.mp4"), recording);

        assertEquals(Manifest.permission.RECORD_AUDIO,
                recording.awaitError(CameraError.PermissionDenied.class).getPermission());
        assertFalse(view.isRecording());
        assertTrue("the camera stays open", view.isOpen());
        assertTrue("and bound", module.isCameraBoundForTesting());
        assertNull("no recorder was bound", ReflectionHelpers.getField(module, "mVideoCapture"));
        assertEquals("nothing was bound again",
                generation, (long) ReflectionHelpers.getField(module, "mGeneration"));
    }

    @Test
    public void aSecondRecordingIsRefusedTheSameWay() throws Exception {
        CameraView view = host.getCameraView();
        CaptureResultRecorder recording = new CaptureResultRecorder();
        view.startRecording(folder.newFile("a.mp4"), recording);
        recording.awaitError(CameraError.PermissionDenied.class);
        long generation = ReflectionHelpers.getField(module, "mGeneration");

        view.startRecording(folder.newFile("b.mp4"), recording = new CaptureResultRecorder());

        assertEquals("the camera is left ready to refuse it again",
                Manifest.permission.RECORD_AUDIO,
                recording.awaitError(CameraError.PermissionDenied.class).getPermission());
        assertEquals("still without binding again",
                generation, (long) ReflectionHelpers.getField(module, "mGeneration"));
    }

    @Test
    public void aTimeLapseRecordsWithoutTheMicrophone() throws Exception {
        CameraView view = host.getCameraView();
        view.setTimeLapseSpeed(8);
        CaptureResultRecorder recording = new CaptureResultRecorder();

        view.startRecording(folder.newFile("a.mp4"), recording);
        FakeCameraXHost.idle();

        assertTrue("the time-lapse records: " + recording.results(), view.isRecording());
        view.stopRecording();
        // Robolectric's encoder writes nothing, so the recording ends without a file. That it
        // ends for that, not for the microphone, is what's asserted.
        CaptureResult result = recording.await();
        assertFalse("not refused for the microphone: " + result,
                result instanceof CaptureResult.Failure && ((CaptureResult.Failure) result)
                        .getError() instanceof CameraError.PermissionDenied);
    }
}
