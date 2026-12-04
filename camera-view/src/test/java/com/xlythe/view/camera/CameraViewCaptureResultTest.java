package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.graphics.Bitmap;
import android.hardware.Camera;
import android.provider.MediaStore;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.viewer.MediaView;
import com.xlythe.view.camera.viewer.MediaViewTestHooks;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowSlowPictureCamera;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPausedAsyncTask;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;

/**
 * What the view itself decides about a capture's result, whatever the backend: confirmation,
 * filing in the gallery, and the captures it refuses before a backend is asked. Driven on the old
 * camera API, whose camera the test hands each picture to.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowAvailableTextureView.class, ShadowSlowPictureCamera.class})
public class CameraViewCaptureResultTest {
    /**
     * A small picture the camera hands back. Encoded rather than written by hand, since the
     * confirmation decodes it, and CI's decoder is the platform's real one.
     */
    private static byte[] jpeg() {
        Bitmap bitmap = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bytes);
        bitmap.recycle();
        return bytes.toByteArray();
    }

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private Application context;
    private CameraView cameraView;

    @Before
    public void setUp() {
        ShadowSlowPictureCamera.reset();
        context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        info.orientation = 90;
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(0, info);
        // The picture's write, and the confirmation's decode, run on AsyncTask's pool.
        ShadowPausedAsyncTask.overrideExecutor(Runnable::run);

        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        cameraView = new CameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        cameraView.open();
        idle();
        assertTrue(cameraView.isOpen());
    }

    @After
    public void tearDown() {
        cameraView.close();
        idle();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
    }

    /** A picture waiting for confirmation is reported once confirmed, and not before. */
    @Test
    public void aConfirmedPictureIsReportedOnceConfirmed() throws Exception {
        cameraView.setImageConfirmationEnabled(true);
        File file = folder.newFile("a.jpg");
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        cameraView.takePicture(file, recorder);
        ShadowSlowPictureCamera.deliverPicture(jpeg());
        idle();
        assertTrue(cameraView.isImageConfirmationPending());
        assertNull("nothing is reported before it is confirmed", recorder.result());

        cameraView.confirmPicture();

        assertEquals(file, recorder.awaitSuccess().getFile());
    }

    /** A picture rejected at confirmation is called off, and its file is gone. */
    @Test
    public void aRejectedPictureIsCancelled() throws Exception {
        // Read inline, the confirmation has let go of the file before the rejection deletes it,
        // which Windows refuses while a worker still reads it.
        for (int i = 0; i < cameraView.getChildCount(); i++) {
            if (cameraView.getChildAt(i) instanceof MediaView) {
                MediaViewTestHooks.workInline((MediaView) cameraView.getChildAt(i));
            }
        }
        cameraView.setImageConfirmationEnabled(true);
        File file = folder.newFile("a.jpg");
        CaptureResultRecorder recorder = new CaptureResultRecorder();
        cameraView.takePicture(file, recorder);
        ShadowSlowPictureCamera.deliverPicture(jpeg());
        idle();

        cameraView.rejectPicture();

        recorder.awaitError(CameraError.Cancelled.class);
        assertFalse(file.exists());
    }

    /**
     * A picture taken without a file is filed where the gallery looks and comes back by its
     * content uri, with no file, since the gallery owns it.
     */
    @Test
    public void aPictureWithoutAFileComesBackByItsGalleryUri() {
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        cameraView.takePicture(recorder);
        ShadowSlowPictureCamera.deliverPicture(jpeg());

        CaptureResult.Success success = recorder.awaitSuccess();
        assertNull(success.getFile());
        assertTrue(success.getUri().toString()
                .startsWith(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString()));
        assertEquals(1, success.getUris().size());
    }

    /** A picture the gallery refuses fails, as a capture that never got there. */
    @Test
    public void aPictureTheGalleryRefusesFails() {
        Robolectric.buildContentProvider(CameraViewFilingTest.RefusingMediaProvider.class)
                .create(MediaStore.AUTHORITY);
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        cameraView.takePicture(recorder);
        ShadowSlowPictureCamera.deliverPicture(jpeg());

        CameraError error = recorder.awaitError();
        // A refusal is put down to the volume only when it has next to no room left.
        assertTrue(String.valueOf(error), error instanceof CameraError.Unknown
                || error instanceof CameraError.StorageFull);
        assertTrue(error.getCause() instanceof IOException);
    }

    /**
     * A picture or a recording asked for during a burst is called off before any backend is
     * asked, since the burst has the camera.
     */
    @Test
    public void capturesDuringABurstAreCancelled() throws Exception {
        cameraView.startBurst(folder.newFolder("burst"), 3, new CameraView.OnBurstListener() {
            @Override
            public void onBurstFinished(int count) {}
        });
        CaptureResultRecorder picture = new CaptureResultRecorder();
        CaptureResultRecorder recording = new CaptureResultRecorder();
        int requests = ShadowSlowPictureCamera.getRequestCount();

        cameraView.takePicture(folder.newFile("a.jpg"), picture);
        startRecording(folder.newFile("a.mp4"), recording);

        picture.awaitError(CameraError.Cancelled.class);
        recording.awaitError(CameraError.Cancelled.class);
        assertEquals("the camera was not asked", requests, ShadowSlowPictureCamera.getRequestCount());
        cameraView.stopBurst();
    }

    /** Below API 29 a capture that cannot be filed without the storage permission says so. */
    @Test
    @Config(sdk = 28)
    public void filingWithoutTheStoragePermissionSaysWhichOne() throws Exception {
        shadowOf(context).denyPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        File capture = folder.newFile("a.jpg");

        CameraError error = MediaStoreSaver.filingError(context, capture,
                new IOException("open failed: EACCES (Permission denied)"));

        assertTrue(error instanceof CameraError.PermissionDenied);
        assertEquals(Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ((CameraError.PermissionDenied) error).getPermission());
    }

    /** With the permission, a capture that cannot be filed for want of room says so. */
    @Test
    @Config(sdk = 28)
    public void filingWithTheStoragePermissionReadsTheCause() throws Exception {
        shadowOf(context).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        File capture = folder.newFile("a.jpg");

        assertTrue(MediaStoreSaver.filingError(context, capture,
                new IOException("write failed: ENOSPC (No space left on device)"))
                instanceof CameraError.StorageFull);
    }

    private void startRecording(@NonNull File file, CameraView.OnCaptureResultListener listener) {
        cameraView.startRecording(file, listener);
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }
}
