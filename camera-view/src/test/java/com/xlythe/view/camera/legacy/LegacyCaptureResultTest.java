package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.hardware.Camera;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Looper;

import com.xlythe.view.camera.BusyCameraRetry;
import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResult;
import com.xlythe.view.camera.CaptureResultRecorder;
import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowBusyCamera;
import com.xlythe.view.camera.shadow.ShadowCallbackDroppingCamera;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.shadow.ShadowMicrophoneRefusingMediaRecorder;
import com.xlythe.view.camera.shadow.ShadowSlowPictureCamera;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamcorderProfile;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPausedAsyncTask;

import java.io.File;
import java.time.Duration;

/**
 * What the old camera API reports for each capture asked for with a result listener: the file
 * and its metadata when it works, and the same {@link CameraError} the other backends report for
 * each way it can fail.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowListingCamcorderProfile.class})
public class LegacyCaptureResultTest {
    /** The smallest JPEG that Exif can be written into. */
    private static final byte[] EMPTY_JPEG = {
            (byte) 0xFF, (byte) 0xD8, // SOI
            (byte) 0xFF, (byte) 0xD9, // EOI
    };

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private Application context;
    private CameraView cameraView;

    @Before
    public void setUp() {
        ShadowSlowPictureCamera.reset();
        ShadowBusyCamera.reset();
        context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
        addCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT);
        addRecorderProfiles();
        // The picture's write runs on AsyncTask's pool; inline, it finishes within the test.
        ShadowPausedAsyncTask.overrideExecutor(Runnable::run);

        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        cameraView = new CameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
    }

    @After
    public void tearDown() {
        cameraView.close();
        idle();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
    }

    /** A picture asked of a camera never opened for want of permission says which one. */
    @Test
    public void aPictureWithoutTheCameraPermissionSaysSo() throws Exception {
        shadowOf(context).denyPermissions(Manifest.permission.CAMERA);
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        cameraView.takePicture(folder.newFile("a.jpg"), recorder);

        CameraError.PermissionDenied error =
                recorder.awaitError(CameraError.PermissionDenied.class);
        assertEquals(Manifest.permission.CAMERA, error.getPermission());
    }

    /** A picture asked of a camera that is simply closed is called off. */
    @Test
    public void aPictureOfAClosedCameraIsCancelled() throws Exception {
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        cameraView.takePicture(folder.newFile("a.jpg"), recorder);

        recorder.awaitError(CameraError.Cancelled.class);
    }

    /**
     * A picture that worked hands back its file, the file's uri, and the metadata read from it,
     * and the image listener still hears of it.
     */
    @Test
    @Config(shadows = ShadowSlowPictureCamera.class)
    public void aPictureThatWorkedHasItsFileAndMetadata() throws Exception {
        File file = folder.newFile("a.jpg");
        File[] captured = new File[1];
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}

            @SuppressWarnings("deprecation")
            @Override public void onImageCaptured(File picture) {
                captured[0] = picture;
            }
        });
        openCamera();
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        cameraView.takePicture(file, recorder);
        ShadowSlowPictureCamera.deliverPicture(EMPTY_JPEG);

        CaptureResult.Success success = recorder.awaitSuccess();
        assertEquals(file, success.getFile());
        assertEquals(Uri.fromFile(file), success.getUri());
        assertEquals(1, success.getUris().size());
        MediaTags metadata = success.getMetadata();
        assertNotNull("the metadata is read from the file", metadata);
        assertEquals(MediaTags.FORMAT_JPEG, metadata.getFormat());
        assertEquals("the deprecated callback still hears of it", file, captured[0]);
    }

    /**
     * A second picture asked for while the first is being taken is called off, and the first
     * still reaches its own listener once it lands: each result goes to the request it answers.
     */
    @Test
    @Config(shadows = ShadowSlowPictureCamera.class)
    public void aPictureAskedForDuringAnotherIsCancelledAndTheFirstStillArrives()
            throws Exception {
        File first = folder.newFile("first.jpg");
        openCamera();
        CaptureResultRecorder firstResult = new CaptureResultRecorder();
        CaptureResultRecorder secondResult = new CaptureResultRecorder();

        cameraView.takePicture(first, firstResult);
        cameraView.takePicture(folder.newFile("second.jpg"), secondResult);

        secondResult.awaitError(CameraError.Cancelled.class);
        assertNull("the first is still being taken", firstResult.result());

        ShadowSlowPictureCamera.deliverPicture(EMPTY_JPEG);
        assertEquals(first, firstResult.awaitSuccess().getFile());
        assertEquals(1, secondResult.results().size());
    }

    /** A picture past its shutter when the camera closes is finished, and comes back as one. */
    @Test
    @Config(shadows = ShadowSlowPictureCamera.class)
    public void aPictureTheCameraClosesUnderIsFinished() throws Exception {
        openCamera();
        CaptureResultRecorder recorder = new CaptureResultRecorder();
        cameraView.takePicture(folder.newFile("a.jpg"), recorder);
        assertNull(recorder.result());

        cameraView.close();
        idle();
        ShadowSlowPictureCamera.deliverPicture(EMPTY_JPEG);
        idle();

        recorder.awaitSuccess();
    }

    /** A picture that cannot be written says why, with the writer's own error as the cause. */
    @Test
    @Config(shadows = ShadowSlowPictureCamera.class)
    public void aPictureThatCannotBeWrittenCarriesTheCause() throws Exception {
        File nowhere = new File(new File(folder.getRoot(), "missing"), "a.jpg");
        openCamera();
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        cameraView.takePicture(nowhere, recorder);
        ShadowSlowPictureCamera.deliverPicture(EMPTY_JPEG);

        CameraError error = recorder.awaitError(CameraError.Unknown.class);
        assertTrue("the writer's error is kept: " + error.getCause(),
                error.getCause() instanceof java.io.IOException);
        assertFalse(nowhere.exists());
    }

    /**
     * Once a camera held by another app has been refused for the whole retry window, a picture
     * asked of it says the camera is busy rather than merely closed.
     */
    @Test
    @Config(shadows = ShadowBusyCamera.class)
    public void aPictureOfACameraHeldElsewhereSaysItIsBusy() throws Exception {
        ShadowBusyCamera.refuseNextOpens(Integer.MAX_VALUE);
        cameraView.open();
        idle();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(BusyCameraRetry.WINDOW_MILLIS));
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        cameraView.takePicture(folder.newFile("a.jpg"), recorder);

        recorder.awaitError(CameraError.CameraBusy.class);
    }

    /**
     * A recorder that refuses the microphone, as it does without RECORD_AUDIO, says so, and the
     * camera it was handed comes back able to take pictures.
     */
    @Test
    @Config(shadows = {
            ShadowMicrophoneRefusingMediaRecorder.class,
            ShadowCallbackDroppingCamera.class})
    public void aRecordingWithoutTheMicrophoneSaysWhichPermission() throws Exception {
        openCamera();
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO);
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        startRecording(folder.newFile("a.mp4"), recorder);

        CameraError.PermissionDenied error =
                recorder.awaitError(CameraError.PermissionDenied.class);
        assertEquals(Manifest.permission.RECORD_AUDIO, error.getPermission());
        assertFalse("nothing is left recording", cameraView.isRecording());
        // The refusal leaves the camera as it was, as on Camera2 (#529).
        idle();
        assertEquals("one failure is reported", 1, recorder.results().size());
        assertTrue("the camera stays open", cameraView.isOpen());
        CaptureResultRecorder picture = new CaptureResultRecorder();
        cameraView.takePicture(folder.newFile("a.jpg"), picture);
        ShadowSlowPictureCamera.deliverPicture(EMPTY_JPEG);
        picture.awaitSuccess();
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

        startRecording(folder.newFile("a.mp4"), recorder);
        idle();

        assertTrue("the time-lapse records: " + recorder.results(), cameraView.isRecording());
        assertTrue(recorder.results().isEmpty());
    }

    /**
     * A recording the view asks for without sound leaves the microphone alone, so a recorder that
     * refuses it records, as camera-compose's bridge records a video without sound.
     */
    @Test
    @Config(shadows = ShadowMicrophoneRefusingMediaRecorder.class)
    public void aRecordingWithoutSoundRecordsWithoutTheMicrophone() throws Exception {
        cameraView.close();
        cameraView = new CameraView(context) {
            @Override
            protected boolean recordsSound() {
                return false;
            }
        };
        cameraView.layout(0, 0, 1080, 1920);
        openCamera();
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO);
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        startRecording(folder.newFile("a.mp4"), recorder);
        idle();

        assertTrue("it records: " + recorder.results(), cameraView.isRecording());
        assertTrue(recorder.results().isEmpty());
    }

    /**
     * A recording tells the view once its recorder starts, after startRecording returns, which
     * camera-compose's bridge waits for before it counts the time recorded.
     */
    @Test
    public void aRecordingSaysWhenItsRecorderStarts() throws Exception {
        int[] started = new int[1];
        cameraView.close();
        cameraView = new CameraView(context) {
            @Override
            protected void onRecordingStarted() {
                started[0]++;
            }
        };
        cameraView.layout(0, 0, 1080, 1920);
        openCamera();
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        startRecording(folder.newFile("a.mp4"), recorder);
        idle();

        assertTrue("it records: " + recorder.results(), cameraView.isRecording());
        assertEquals(1, started[0]);
    }

    /** A recording asked of a closed camera is called off, as a picture is. */
    @Test
    public void aRecordingOfAClosedCameraIsCancelled() throws Exception {
        CaptureResultRecorder recorder = new CaptureResultRecorder();

        startRecording(folder.newFile("a.mp4"), recorder);

        recorder.awaitError(CameraError.Cancelled.class);
    }

    /**
     * A second recording asked for while one runs is called off without touching the first,
     * which this backend once replaced with a second recorder writing over it.
     */
    @Test
    public void aSecondRecordingIsCancelledAndTheFirstCarriesOn() throws Exception {
        openCamera();
        CaptureResultRecorder first = new CaptureResultRecorder();
        CaptureResultRecorder second = new CaptureResultRecorder();
        startRecording(folder.newFile("first.mp4"), first);
        assertTrue(cameraView.isRecording());

        startRecording(folder.newFile("second.mp4"), second);

        second.awaitError(CameraError.Cancelled.class);
        assertTrue("the first recording carries on", cameraView.isRecording());
        assertNull(first.result());
    }

    private void startRecording(File file, CameraView.OnCaptureResultListener listener) {
        cameraView.startRecording(file, listener);
    }

    private void openCamera() {
        cameraView.open();
        idle();
        assertTrue("the camera opens", cameraView.isOpen());
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }

    private static void addCamera(int id, int facing) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = 90;
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(id, info);
    }

    /** Recorder profiles for both cameras, which MediaRecorder setup reads. */
    private static void addRecorderProfiles() {
        for (int cameraId : new int[] {0, 1}) {
            for (int quality : new int[] {
                    CamcorderProfile.QUALITY_LOW,
                    CamcorderProfile.QUALITY_HIGH,
                    CamcorderProfile.QUALITY_480P,
                    CamcorderProfile.QUALITY_720P,
                    CamcorderProfile.QUALITY_1080P,
            }) {
                ShadowCamcorderProfile.addProfile(cameraId, quality,
                        ShadowCamcorderProfile.createProfile(30, quality,
                                MediaRecorder.OutputFormat.MPEG_4, MediaRecorder.VideoEncoder.H264,
                                8_000_000, 30, 1280, 720, MediaRecorder.AudioEncoder.AAC, 96_000,
                                44_100, 1));
            }
        }
    }
}
