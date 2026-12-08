package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.media.FakeImage;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.xlythe.view.camera.BusyCameraRetry;
import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResult;
import com.xlythe.view.camera.CaptureResultRecorder;
import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowMicrophoneRefusingMediaRecorder;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.mockito.Mockito;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowPausedAsyncTask;

import java.io.File;
import java.time.Duration;

/**
 * What Camera2 reports for each capture asked for with a result listener: the file and its
 * metadata when it works, and the same {@link CameraError} the other backends report for each way
 * it can fail.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class})
public class Camera2CaptureResultTest {
    /** The smallest JPEG that Exif can be written into. */
    private static final byte[] EMPTY_JPEG = {
            (byte) 0xFF, (byte) 0xD8, // SOI
            (byte) 0xFF, (byte) 0xD9, // EOI
    };

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private Application context;
    private FakeCamera2.TestCameraView cameraView;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(context);
        ShadowCallbackCameraCaptureSession.reset();
        // The picture's write runs on AsyncTask's pool; inline, it finishes within the test.
        ShadowPausedAsyncTask.overrideExecutor(Runnable::run);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        assertEquals(CameraView.Backend.CAMERA2, cameraView.getBackend());
    }

    @After
    public void tearDown() {
        cameraView.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    /** A picture asked of a camera never opened for want of permission says which one. */
    @Test
    public void aPictureWithoutTheCameraPermissionSaysSo() throws Exception {
        shadowOf(context).denyPermissions(Manifest.permission.CAMERA);
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        cameraView.takePicture(folder.newFile("a.jpg"), recorder);

        assertEquals(Manifest.permission.CAMERA,
                recorder.awaitError(CameraError.PermissionDenied.class).getPermission());
    }

    /** A picture asked of a camera that is simply closed is called off. */
    @Test
    public void aPictureOfAClosedCameraIsCancelled() throws Exception {
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        cameraView.takePicture(folder.newFile("a.jpg"), recorder);

        recorder.awaitError(CameraError.Cancelled.class);
    }

    /** A picture that worked hands back its file, the file's uri and the metadata read from it. */
    @Test
    public void aPictureThatWorkedHasItsFileAndMetadata() throws Exception {
        File file = folder.newFile("a.jpg");
        openCamera();
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        cameraView.takePicture(file, recorder);
        FakeCamera2.idleMainLooper();
        deliverFrame();

        CaptureResult.Success success = recorder.awaitSuccess();
        assertEquals(file, success.getFile());
        assertEquals(Uri.fromFile(file), success.getUri());
        MediaTags metadata = success.getMetadata();
        assertNotNull("the metadata is read from the file", metadata);
        assertEquals(MediaTags.FORMAT_JPEG, metadata.getFormat());
    }

    /** A picture past its shutter when the camera closes is finished, and comes back as one. */
    @Test
    public void aPictureTheCameraClosesUnderIsFinished() throws Exception {
        openCamera();
        CaptureResultRecorder recorder = new CaptureResultRecorder();
        cameraView.takePicture(folder.newFile("a.jpg"), recorder);
        FakeCamera2.idleMainLooper();
        assertNull(recorder.result());

        cameraView.close();
        FakeCamera2.idleMainLooper();
        deliverFrame();
        FakeCamera2.idleMainLooper();

        recorder.awaitSuccess();
    }

    /** A recorder that refuses the microphone, as it does without RECORD_AUDIO, says so. */
    @Test
    @Config(shadows = ShadowMicrophoneRefusingMediaRecorder.class)
    public void aRecordingWithoutTheMicrophoneSaysWhichPermission() throws Exception {
        openCamera();
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO);
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        cameraView.startRecording(folder.newFile("a.mp4"), recorder);
        FakeCamera2.idleMainLooper();

        assertEquals(Manifest.permission.RECORD_AUDIO,
                recorder.awaitError(CameraError.PermissionDenied.class).getPermission());
        assertFalse(cameraView.isRecording());
        // The refusal leaves the camera as it was (#529).
        FakeCamera2.idleMainLooper();
        assertEquals("one failure is reported", 1, recorder.results().size());
        assertTrue("the camera stays open", cameraView.isOpen());
        takeAPicture();
    }

    /**
     * A time-lapse records no sound, so a recorder that refuses the microphone records it, as
     * every backend does (#538).
     */
    @Test
    @Config(shadows = ShadowMicrophoneRefusingMediaRecorder.class)
    public void aTimeLapseRecordsWithoutTheMicrophone() throws Exception {
        openCamera();
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO);
        cameraView.setTimeLapseSpeed(8);
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        cameraView.startRecording(folder.newFile("a.mp4"), recorder);
        FakeCamera2.idleMainLooper();
        FakeCamera2.idleMainLooper();

        assertTrue("the time-lapse records: " + recorder.results(), cameraView.isRecording());
        assertTrue(recorder.results().isEmpty());
    }

    /**
     * A recorder that can't be prepared for any other reason fails its recording too, and the
     * camera goes on.
     */
    @Test
    @Config(shadows = ShadowMicrophoneRefusingMediaRecorder.class)
    public void aRecorderThatCannotBePreparedLeavesTheCameraOpen() throws Exception {
        openCamera();
        CaptureResultRecorder recording = new CaptureResultRecorder();

        cameraView.startRecording(folder.newFile("a.mp4"), recording);
        FakeCamera2.idleMainLooper();
        FakeCamera2.idleMainLooper();

        recording.awaitError();
        assertEquals("one failure is reported", 1, recording.results().size());
        assertFalse(cameraView.isRecording());
        assertTrue("the camera stays open", cameraView.isOpen());
        takeAPicture();
    }

    /**
     * Once a camera another app holds has refused every open in the retry window, a picture asked
     * of it says the camera is busy rather than merely closed.
     */
    @Test
    public void aPictureOfACameraHeldElsewhereSaysItIsBusy() throws Exception {
        CameraManager cameraManager = Mockito.mock(CameraManager.class);
        CameraCharacteristics back = Mockito.mock(CameraCharacteristics.class);
        Mockito.when(cameraManager.getCameraIdList()).thenReturn(new String[] {"back"});
        Mockito.when(cameraManager.getCameraCharacteristics("back")).thenReturn(back);
        Mockito.when(back.get(CameraCharacteristics.LENS_FACING))
                .thenReturn(CameraCharacteristics.LENS_FACING_BACK);
        Mockito.doThrow(new CameraAccessException(CameraAccessException.CAMERA_IN_USE))
                .when(cameraManager).openCamera(
                        eq("back"), any(CameraDevice.StateCallback.class), any(Handler.class));
        Context cameraContext = new ContextWrapper(context) {
            @Override
            public Object getSystemService(String name) {
                return Context.CAMERA_SERVICE.equals(name)
                        ? cameraManager : super.getSystemService(name);
            }
        };
        FakeCamera2.TestCameraView busyView = new FakeCamera2.TestCameraView(cameraContext);
        busyView.layout(0, 0, 1080, 1920);
        try {
            busyView.open();
            FakeCamera2.idleMainLooper();
            shadowOf(Looper.getMainLooper())
                    .idleFor(Duration.ofMillis(BusyCameraRetry.WINDOW_MILLIS));
            CaptureResultRecorder recorder = new CaptureResultRecorder();

            busyView.takePicture(folder.newFile("a.jpg"), recorder);

            recorder.awaitError(CameraError.CameraBusy.class);
        } finally {
            busyView.close();
            FakeCamera2.idleMainLooper();
            busyView.release();
        }
    }

    /** Each of the device's own errors reads as the error an app acts on. */
    @Test
    public void deviceErrorsReadAsTheErrorsEveryBackendReports() {
        assertTrue(Camera2Errors.fromDeviceError(CameraDevice.StateCallback.ERROR_CAMERA_IN_USE)
                instanceof CameraError.CameraBusy);
        assertTrue(Camera2Errors.fromDeviceError(
                CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE)
                instanceof CameraError.CameraBusy);
        assertTrue(Camera2Errors.fromDeviceError(CameraDevice.StateCallback.ERROR_CAMERA_DEVICE)
                instanceof CameraError.CameraDisconnected);
        assertTrue(Camera2Errors.fromDeviceError(CameraDevice.StateCallback.ERROR_CAMERA_SERVICE)
                instanceof CameraError.CameraDisconnected);
        assertTrue(Camera2Errors.fromDeviceError(
                CameraDevice.StateCallback.ERROR_CAMERA_DISABLED)
                instanceof CameraError.Unknown);
    }

    /** A capture the camera flushed was called off; one it failed is an unknown failure. */
    @Test
    public void captureFailuresReadAsCancelledOrUnknown() {
        CaptureFailure flushed = Mockito.mock(CaptureFailure.class);
        Mockito.when(flushed.getReason()).thenReturn(CaptureFailure.REASON_FLUSHED);
        CaptureFailure failed = Mockito.mock(CaptureFailure.class);
        Mockito.when(failed.getReason()).thenReturn(CaptureFailure.REASON_ERROR);

        assertTrue(Camera2Errors.fromCaptureFailure(flushed) instanceof CameraError.Cancelled);
        assertTrue(Camera2Errors.fromCaptureFailure(failed) instanceof CameraError.Unknown);
        assertTrue(Camera2Errors.fromCaptureFailure(null) instanceof CameraError.Unknown);
    }

    private void openCamera() {
        cameraView.open();
        FakeCamera2.idleMainLooper();
        assertTrue("the camera opens", cameraView.isOpen());
    }

    /** Takes a picture and waits for it to be saved. */
    private void takeAPicture() throws Exception {
        CaptureResultRecorder picture = new CaptureResultRecorder();
        cameraView.takePicture(folder.newFile("after.jpg"), picture);
        FakeCamera2.idleMainLooper();
        deliverFrame();
        picture.awaitSuccess();
    }

    private void deliverFrame() {
        ImageReader reader = ShadowInjectableImageReader.latestReader();
        assertNotNull("the picture session should have made a reader", reader);
        ShadowInjectableImageReader.offerImage(reader, FakeImage.jpeg(1920, 1080, EMPTY_JPEG));
        FakeCamera2.idleMainLooper();
        FakeCamera2.idleMainLooper();
    }
}
