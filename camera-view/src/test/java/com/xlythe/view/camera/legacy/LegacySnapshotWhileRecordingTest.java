package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.hardware.Camera;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;

import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResult;
import com.xlythe.view.camera.CaptureResultRecorder;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowJpegCamera;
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
import org.robolectric.shadows.ShadowCamcorderProfile;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPausedAsyncTask;

import java.io.File;

/**
 * A picture asked for during a recording on the old camera API: taken where the camera's
 * parameters say it takes video snapshots, and refused where they don't, with the recording going
 * on either way.
 *
 * <p>Robolectric runs no GL, so a recording here is the camera's own, as on a back camera whose
 * recording has no other shape. A recording drawn through GL, whose picture is its next frame,
 * runs only on a device.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowJpegCamera.class,
        ShadowListingCamcorderProfile.class})
public class LegacySnapshotWhileRecordingTest {
    /** The old camera API's parameter for whether a picture can be taken while recording. */
    private static final String VIDEO_SNAPSHOT_SUPPORTED = "video-snapshot-supported";

    /** Where each test's captures go, deleted afterwards. */
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The application, which holds the permissions. */
    private Application context;
    /** The view under test, on the old camera API. */
    private CameraView cameraView;

    @Before
    public void setUp() {
        ShadowJpegCamera.reset();
        context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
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

    /**
     * A camera that takes video snapshots says so, and takes a picture during a recording while
     * the recording goes on.
     */
    @Test
    public void aCameraThatTakesVideoSnapshotsTakesAPictureWhileItRecords() throws Exception {
        givenVideoSnapshots("true");
        openCamera();
        assertTrue("the camera's parameters say it can",
                cameraView.isSnapshotWhileRecordingSupported());
        CaptureResultRecorder recording = new CaptureResultRecorder();
        cameraView.startRecording(folder.newFile("a.mp4"), recording);
        idle();
        assertTrue(cameraView.isRecording());
        CaptureResultRecorder picture = new CaptureResultRecorder();

        cameraView.takePicture(folder.newFile("a.jpg"), picture);
        idle();

        CaptureResult.Success taken = picture.awaitSuccess();
        assertTrue("the picture is written", taken.getFile().length() > 0);
        assertEquals(1, ShadowJpegCamera.getPicturesTaken());
        assertTrue("the recording goes on", cameraView.isRecording());
        assertTrue("the recording has not ended: " + recording.results(),
                recording.results().isEmpty());
    }

    /**
     * A camera whose parameters don't offer video snapshots says it can't, and refuses a picture
     * during a recording as unsupported, without asking the camera, while the recording goes on.
     */
    @Test
    public void aCameraWithoutVideoSnapshotsRefusesAPictureWhileItRecords() throws Exception {
        givenVideoSnapshots("false");
        openCamera();
        assertFalse(cameraView.isSnapshotWhileRecordingSupported());
        CaptureResultRecorder recording = new CaptureResultRecorder();
        cameraView.startRecording(folder.newFile("a.mp4"), recording);
        idle();
        CaptureResultRecorder picture = new CaptureResultRecorder();

        cameraView.takePicture(folder.newFile("a.jpg"), picture);
        idle();

        picture.awaitError(CameraError.UnsupportedFeature.class);
        assertEquals("the camera is never asked", 0, ShadowJpegCamera.getPicturesTaken());
        assertTrue("the recording goes on", cameraView.isRecording());
    }

    /** Without a recording, a camera without video snapshots takes pictures as ever. */
    @Test
    public void aCameraWithoutVideoSnapshotsTakesPicturesOutsideARecording() throws Exception {
        givenVideoSnapshots("false");
        openCamera();
        CaptureResultRecorder picture = new CaptureResultRecorder();

        cameraView.takePicture(folder.newFile("a.jpg"), picture);
        idle();

        picture.awaitSuccess();
        assertEquals(1, ShadowJpegCamera.getPicturesTaken());
    }

    /** Makes the back camera's parameters answer this for video snapshots. */
    private static void givenVideoSnapshots(String supported) {
        Camera camera = Camera.open(0);
        try {
            Camera.Parameters parameters = camera.getParameters();
            parameters.set(VIDEO_SNAPSHOT_SUPPORTED, supported);
            camera.setParameters(parameters);
        } finally {
            camera.release();
        }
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

    /** Recorder profiles for the camera, which MediaRecorder setup reads. */
    private static void addRecorderProfiles() {
        for (int quality : new int[] {
                CamcorderProfile.QUALITY_LOW,
                CamcorderProfile.QUALITY_HIGH,
                CamcorderProfile.QUALITY_480P,
                CamcorderProfile.QUALITY_720P,
                CamcorderProfile.QUALITY_1080P,
        }) {
            ShadowCamcorderProfile.addProfile(0, quality,
                    ShadowCamcorderProfile.createProfile(30, quality,
                            MediaRecorder.OutputFormat.MPEG_4, MediaRecorder.VideoEncoder.H264,
                            8_000_000, 30, 1280, 720, MediaRecorder.AudioEncoder.AAC, 96_000,
                            44_100, 1));
        }
    }
}
