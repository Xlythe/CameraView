package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;

import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;

/**
 * A recording on Camera2 asks for how far optical stabilisation moves the picture, with each
 * frame, only where the camera says it can tell, and the preview never does.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 37}, shadows = {ShadowCallbackCameraCaptureSession.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class OisDataTest {
    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    private File output;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        output = new File(context.getCacheDir(), "ois-data-test.mp4");
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    @Test
    public void onlyACameraThatOffersItIsAsked() throws Exception {
        CameraCharacteristics characteristics = context.getSystemService(CameraManager.class)
                .getCameraCharacteristics(FakeCamera2.BACK_ID);
        assertFalse("a camera that says nothing", Camera2Module.offersOisData(characteristics));

        offer(CameraCharacteristics.STATISTICS_OIS_DATA_MODE_OFF);
        assertFalse("one that can only say off", Camera2Module.offersOisData(characteristics));

        offer(CameraCharacteristics.STATISTICS_OIS_DATA_MODE_OFF,
                CameraCharacteristics.STATISTICS_OIS_DATA_MODE_ON);
        assertTrue(Camera2Module.offersOisData(characteristics));
        assertFalse(Camera2Module.offersOisData(null));
    }

    @Test
    public void aRecordingAsksWhereTheCameraCanTell() {
        offer(CameraCharacteristics.STATISTICS_OIS_DATA_MODE_OFF,
                CameraCharacteristics.STATISTICS_OIS_DATA_MODE_ON);
        open();
        assertNull("the preview does not ask",
                repeating().get(CaptureRequest.STATISTICS_OIS_DATA_MODE));

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue(module.isRecording());
        assertEquals(Integer.valueOf(CaptureRequest.STATISTICS_OIS_DATA_MODE_ON),
                repeating().get(CaptureRequest.STATISTICS_OIS_DATA_MODE));
    }

    @Test
    public void aRecordingDoesNotAskACameraThatCannotTell() {
        open();

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue(module.isRecording());
        assertNull(repeating().get(CaptureRequest.STATISTICS_OIS_DATA_MODE));
    }

    private void offer(int... modes) {
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES, modes);
    }

    private void open() {
        module.open();
        FakeCamera2.idleMainLooper();
    }

    private static CaptureRequest repeating() {
        CaptureRequest request = ShadowCallbackCameraCaptureSession.getLastRepeatingRequest();
        assertNotNull("expected a repeating request", request);
        return request;
    }
}
