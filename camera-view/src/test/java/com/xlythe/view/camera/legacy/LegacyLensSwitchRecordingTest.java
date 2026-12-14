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
import android.net.Uri;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResultsAccess;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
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

import java.io.File;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A lens switch asked of a view on the old camera API during a recording, which that API cannot
 * carry the recording through: it waits for the recording to be reported, and the recording runs
 * on.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowListingCamcorderProfile.class})
public class LegacyLensSwitchRecordingTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The view under test, on the old camera API. */
    private CameraView cameraView;
    /** Whether the recording has been reported, either way. */
    private final AtomicBoolean reported = new AtomicBoolean();

    @Before
    public void setUp() {
        Application context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
        addCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT);
        for (int cameraId : new int[] {0, 1}) {
            for (int quality : new int[] {CamcorderProfile.QUALITY_LOW,
                    CamcorderProfile.QUALITY_HIGH, CamcorderProfile.QUALITY_720P}) {
                ShadowCamcorderProfile.addProfile(cameraId, quality,
                        ShadowCamcorderProfile.createProfile(30, quality,
                                MediaRecorder.OutputFormat.MPEG_4,
                                MediaRecorder.VideoEncoder.H264, 8_000_000, 30, 1280, 720,
                                MediaRecorder.AudioEncoder.AAC, 96_000, 44_100, 1));
            }
        }
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        cameraView = new CameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        assertEquals(CameraView.Backend.LEGACY, cameraView.getBackend());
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

    /** The old API says it cannot carry a recording through a switch. */
    @Test
    public void theOldApiSaysItCannotSwitchWhileRecording() throws Exception {
        assertFalse(cameraView.isLensSwitchWhileRecordingSupported());
        record();
        assertFalse(cameraView.isLensSwitchWhileRecordingSupported());
    }

    /** A toggle during a recording leaves the recording running, and happens once it is reported. */
    @Test
    public void aToggleWaitsForTheRecording() throws Exception {
        record();

        cameraView.toggleCamera();
        idle();
        assertTrue("the recording runs on", cameraView.isRecording());
        assertEquals(CameraView.LensFacing.BACK, cameraView.getLensFacing());

        cameraView.stopRecording();
        awaitReport();
        assertFalse(cameraView.isRecording());
        CaptureResultsAccess.idleUntil(LegacyLensSwitchRecordingTest::idle,
                () -> cameraView.getLensFacing() == CameraView.LensFacing.FRONT);
        assertEquals(CameraView.LensFacing.FRONT, cameraView.getLensFacing());
    }

    /** Closing the camera drops a switch that was waiting, so the camera reopens as it was. */
    @Test
    public void closingDropsAWaitingSwitch() throws Exception {
        record();
        cameraView.toggleCamera();
        idle();

        cameraView.close();
        idle();
        cameraView.open();
        idle();

        assertTrue(cameraView.isOpen());
        assertEquals(CameraView.LensFacing.BACK, cameraView.getLensFacing());
    }

    private void record() throws Exception {
        cameraView.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
            @Override public void onVideoConfirmation() {}

            @Override public void onVideoSaved(@NonNull Uri uri) {
                reported.set(true);
            }

            @Override public void onVideoCaptured(File file) {
                reported.set(true);
            }

            @Override public void onFailure() {
                reported.set(true);
            }
        });
        cameraView.startRecording(folder.newFile("a.mp4"));
        idle();
        assertTrue("the recording should have started", cameraView.isRecording());
    }

    /**
     * Waits for the recording to be reported, and for whatever waited on the report. Its motion
     * track is written on a thread of its own, and the report comes back to the main thread
     * after, by way of the reporting thread.
     */
    private void awaitReport() throws Exception {
        CaptureResultsAccess.idleUntil(LegacyLensSwitchRecordingTest::idle, reported::get);
        assertTrue("the recording was never reported", reported.get());
        CaptureResultsAccess.awaitReports();
        idle();
    }

    private static void addCamera(int id, int facing) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = 90;
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(id, info);
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }
}
