package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.os.Looper;

import androidx.camera.video.Recording;
import androidx.camera.video.RecordingStats;
import androidx.camera.video.VideoRecordEvent;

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
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * A stopped CameraX recording that does not finalize in time is let go of before it is given up
 * on, and is reported as captured if it then finalizes.
 *
 * <p>An encoder that holds back its end of stream, as the API 37 emulator's does, ends once its
 * source is unbound. No recording can start here (see {@link CameraXHarnessTest}), so a stand-in
 * takes the place of CameraX's, and its Finalize is handed over as CameraX hands it.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXFinalizeTimeoutTest {
    /** How long CameraX may take to finalize a stopped recording. */
    private static final Duration FINALIZE_TIMEOUT = Duration.ofSeconds(10);
    /** How long it may take once the camera has let go of the recording. */
    private static final Duration UNBOUND_FINALIZE_TIMEOUT = Duration.ofSeconds(3);

    /** The host the camera is opened in. */
    private FakeCameraXHost host;
    /** The module the view records with. */
    private CameraXModule module;
    /** The stand-in for CameraX's recording. */
    private Recording recording;
    /** Where the recording is written. */
    private File file;
    /** The recording's operation, which its events are counted against. */
    private long operationId;
    /** How the recording's end was reported to the app, in order. */
    private final List<String> reports = new ArrayList<>();

    @Before
    public void setUp() throws IOException {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        // A provider left by an earlier test class describes that test's cameras and display.
        FakeCameraXHost.shutDownCameraX();
        shadowOf((Application) RuntimeEnvironment.getApplication())
                .grantPermissions(Manifest.permission.CAMERA);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
        host = new FakeCameraXHost();
        CameraView view = host.getCameraView();
        view.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
            @Override public void onVideoConfirmation() {}

            @Override public void onVideoCaptured(File captured) {
                reports.add("captured");
            }

            @Override public void onFailure() {
                reports.add("failed");
            }
        });
        view.open();
        module = ReflectionHelpers.getField(view, "mCameraModule");
        assertTrue(FakeCameraXHost.awaitBind(module));

        file = File.createTempFile("finalize-timeout", ".mp4");
        recording = mock(Recording.class);
        ReflectionHelpers.setField(module, "mVideoRecording", recording);
        ReflectionHelpers.setField(module, "mVideoFile", file);
        operationId = ReflectionHelpers.getField(module, "mVideoOperationId");
        module.stopRecording();
        FakeCameraXHost.idle();
        verify(recording).stop();
    }

    @After
    public void tearDown() {
        if (host != null) {
            host.getCameraView().setOnVideoCapturedListener(null);
            host.getCameraView().close();
            FakeCameraXHost.idle();
            host.release();
        }
        FakeCameraXHost.shutDownCameraX();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        if (file != null) file.delete();
    }

    @Test
    public void aRecordingLetGoAtTheTimeoutStillFinalizes() {
        shadowOf(Looper.getMainLooper()).idleFor(FINALIZE_TIMEOUT);

        assertEquals("nothing is reported at the timeout", List.of(), reports);
        assertFalse("the camera lets go of the recording", module.isCameraBoundForTesting());
        assertTrue("which is still stopping", module.isRecording());

        finalizeRecording();

        assertEquals("the recording is reported as captured", List.of("captured"), reports);
        assertFalse(module.isRecording());
        assertTrue("and the camera binds again", FakeCameraXHost.awaitBind(module));
        verify(recording, never()).close();
    }

    @Test
    public void aRecordingThatStillDoesNotFinalizeFails() {
        shadowOf(Looper.getMainLooper()).idleFor(FINALIZE_TIMEOUT);
        shadowOf(Looper.getMainLooper()).idleFor(UNBOUND_FINALIZE_TIMEOUT);

        assertEquals("the recording fails", List.of("failed"), reports);
        verify(recording).close();
        assertFalse(module.isRecording());
        assertTrue("and the camera binds again", FakeCameraXHost.awaitBind(module));

        finalizeRecording();

        assertEquals("a Finalize after that is not reported", List.of("failed"), reports);
    }

    /** Hands the module the recording's Finalize, as CameraX does once the file is written. */
    private void finalizeRecording() {
        VideoRecordEvent.Finalize event = mock(VideoRecordEvent.Finalize.class);
        RecordingStats stats = mock(RecordingStats.class);
        when(event.getRecordingStats()).thenReturn(stats);
        when(event.getError()).thenReturn(VideoRecordEvent.Finalize.ERROR_NONE);
        ReflectionHelpers.callInstanceMethod(module, "handleVideoEvent",
                ReflectionHelpers.ClassParameter.from(long.class, operationId),
                ReflectionHelpers.ClassParameter.from(File.class, file),
                ReflectionHelpers.ClassParameter.from(VideoRecordEvent.class, event));
        FakeCameraXHost.idle();
    }
}
