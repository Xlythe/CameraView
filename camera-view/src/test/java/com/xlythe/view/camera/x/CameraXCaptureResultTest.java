package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;

import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.video.VideoRecordEvent;

import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResultRecorder;
import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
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

import java.io.File;
import java.io.IOException;

/**
 * What CameraX reports for each capture asked for with a result listener: its own error codes
 * read as the same {@link CameraError} the other backends report.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class})
public class CameraXCaptureResultTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private Application context;
    private FakeCameraXHost host;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
        host = new FakeCameraXHost();
        assertEquals(CameraView.Backend.CAMERA_X, host.getCameraView().getBackend());
    }

    @After
    public void tearDown() {
        host.release();
        // So no later test, in this class or another, binds against cameras from this one.
        FakeCameraXHost.shutDownCameraX();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** A picture asked of a camera never opened for want of permission says which one. */
    @Test
    public void aPictureWithoutTheCameraPermissionSaysSo() throws Exception {
        shadowOf(context).denyPermissions(Manifest.permission.CAMERA);
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        host.getCameraView().takePicture(folder.newFile("a.jpg"), recorder);

        assertEquals(Manifest.permission.CAMERA,
                recorder.awaitError(CameraError.PermissionDenied.class).getPermission());
    }

    /** A picture or a recording asked of a camera that is simply closed is called off. */
    @Test
    public void aCaptureOfAClosedCameraIsCancelled() throws Exception {
        CaptureResultRecorder picture = new CaptureResultRecorder();
        CaptureResultRecorder recording = new CaptureResultRecorder();

        host.getCameraView().takePicture(folder.newFile("a.jpg"), picture);
        host.getCameraView().startRecording(folder.newFile("a.mp4"), recording);

        picture.awaitError(CameraError.Cancelled.class);
        recording.awaitError(CameraError.Cancelled.class);
    }

    /** Each of ImageCapture's error codes reads as the error an app acts on. */
    @Test
    public void imageCaptureErrorsReadAsTheErrorsEveryBackendReports() throws Exception {
        File file = folder.newFile("a.jpg");

        assertTrue(CameraXModule.fromImageCapture(error(ImageCapture.ERROR_CAMERA_CLOSED), file)
                instanceof CameraError.Cancelled);
        assertTrue(CameraXModule.fromImageCapture(error(ImageCapture.ERROR_INVALID_CAMERA), file)
                instanceof CameraError.CameraDisconnected);
        assertTrue(CameraXModule.fromImageCapture(error(ImageCapture.ERROR_CAPTURE_FAILED), file)
                instanceof CameraError.Unknown);
        assertTrue(CameraXModule.fromImageCapture(error(ImageCapture.ERROR_UNKNOWN), file)
                instanceof CameraError.Unknown);
        // No file, so the volume is not asked: only the cause can say the disc is full.
        CameraError io = CameraXModule.fromImageCapture(error(ImageCapture.ERROR_FILE_IO), null);
        assertTrue("a write that failed for no reason it gave: " + io,
                io instanceof CameraError.Unknown);
        ImageCaptureException full = new ImageCaptureException(ImageCapture.ERROR_FILE_IO,
                "Failed to write", new IOException("write failed: ENOSPC (No space left on device)"));
        CameraError storage = CameraXModule.fromImageCapture(full, file);
        assertTrue(storage instanceof CameraError.StorageFull);
        assertSame("the cause is kept", full, storage.getCause());
    }

    /** Each way a recording can finalize reads as a success or the error an app acts on. */
    @Test
    public void finalizeErrorsReadAsTheErrorsEveryBackendReports() throws Exception {
        File written = folder.newFile("a.mp4");
        File missing = new File(folder.getRoot(), "missing.mp4");

        assertNull(CameraXModule.fromFinalize(VideoRecordEvent.Finalize.ERROR_NONE, null, written));
        assertNull("a limit ends a recording that worked", CameraXModule.fromFinalize(
                VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED, null, written));
        assertNull(CameraXModule.fromFinalize(
                VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED, null, written));
        assertTrue("a recording that left no file failed", CameraXModule.fromFinalize(
                VideoRecordEvent.Finalize.ERROR_NONE, null, missing)
                instanceof CameraError.Unknown);
        assertTrue(CameraXModule.fromFinalize(
                VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE, null, written)
                instanceof CameraError.StorageFull);
        assertTrue(CameraXModule.fromFinalize(
                VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE, null, written)
                instanceof CameraError.CameraDisconnected);
        assertTrue(CameraXModule.fromFinalize(
                VideoRecordEvent.Finalize.ERROR_RECORDING_GARBAGE_COLLECTED, null, written)
                instanceof CameraError.Cancelled);
        IllegalStateException cause = new IllegalStateException("encoder died");
        CameraError encoding = CameraXModule.fromFinalize(
                VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED, cause, written);
        assertTrue(encoding instanceof CameraError.Unknown);
        assertSame(cause, encoding.getCause());
    }

    private static ImageCaptureException error(int code) {
        return new ImageCaptureException(code, "test", null);
    }
}
