package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResultsAccess;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * A lens switch asked of a Camera2 view during a recording, which Camera2 cannot carry the
 * recording through: it waits for the recording to be reported, and the recording runs on.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class})
public class Camera2LensSwitchRecordingTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The view under test, on Camera2. */
    private FakeCamera2.TestCameraView cameraView;

    @Before
    public void setUp() {
        Application context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(context);
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        assertEquals(CameraView.Backend.CAMERA2, cameraView.getBackend());
        cameraView.open();
        FakeCamera2.idleMainLooper();
        assertTrue(cameraView.isOpen());
    }

    @After
    public void tearDown() {
        cameraView.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    /** Camera2 says it cannot carry a recording through a switch, before or during one. */
    @Test
    public void camera2SaysItCannotSwitchWhileRecording() throws Exception {
        assertFalse(cameraView.isLensSwitchWhileRecordingSupported());
        record();
        assertFalse(cameraView.isLensSwitchWhileRecordingSupported());
    }

    /** A toggle during a recording leaves the recording running, and happens once it is reported. */
    @Test
    public void aToggleWaitsForTheRecording() throws Exception {
        record();

        cameraView.toggleCamera();
        FakeCamera2.idleMainLooper();
        assertTrue("the recording runs on", cameraView.isRecording());
        assertEquals(CameraView.LensFacing.BACK, cameraView.getLensFacing());

        stop();
        awaitLens(CameraView.LensFacing.FRONT);
        assertEquals(CameraView.LensFacing.FRONT, cameraView.getLensFacing());
    }

    /** Two toggles during a recording come back to the lens it was on. */
    @Test
    public void twoTogglesCancelOut() throws Exception {
        record();

        cameraView.toggleCamera();
        cameraView.toggleCamera();
        FakeCamera2.idleMainLooper();
        stop();

        assertEquals(CameraView.LensFacing.BACK, cameraView.getLensFacing());
    }

    /** A lens set during a recording waits for it the same way. */
    @Test
    public void aLensSetWaitsForTheRecording() throws Exception {
        record();

        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        FakeCamera2.idleMainLooper();
        assertTrue(cameraView.isRecording());
        assertEquals(CameraView.LensFacing.BACK, cameraView.getLensFacing());

        stop();
        awaitLens(CameraView.LensFacing.FRONT);
        assertEquals(CameraView.LensFacing.FRONT, cameraView.getLensFacing());
    }

    /** Closing the camera drops a switch that was waiting, so the camera reopens as it was. */
    @Test
    public void closingDropsAWaitingSwitch() throws Exception {
        record();
        cameraView.toggleCamera();
        FakeCamera2.idleMainLooper();

        cameraView.close();
        FakeCamera2.idleMainLooper();
        cameraView.open();
        FakeCamera2.idleMainLooper();

        assertTrue(cameraView.isOpen());
        assertEquals(CameraView.LensFacing.BACK, cameraView.getLensFacing());
    }

    /** Idles until the camera is on the lens, for ten seconds at most. */
    private void awaitLens(CameraView.LensFacing lens) throws Exception {
        CaptureResultsAccess.idleUntil(FakeCamera2::idleMainLooper,
                () -> cameraView.getLensFacing() == lens);
    }

    private void record() throws Exception {
        cameraView.startRecording(folder.newFile("a.mp4"));
        FakeCamera2.idleMainLooper();
        assertTrue("the recording should have started", cameraView.isRecording());
    }

    /**
     * Stops the recording and waits for its report, which comes back to the main thread from the
     * reporting thread, and for whatever waited on it.
     */
    private void stop() throws Exception {
        cameraView.stopRecording();
        FakeCamera2.idleMainLooper();
        assertFalse(cameraView.isRecording());
        CaptureResultsAccess.awaitReports();
        FakeCamera2.idleMainLooper();
    }
}
