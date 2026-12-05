package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.util.Range;

import com.xlythe.view.camera.CameraReadings;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The app's ISO and exposure time on the Camera2 backend: auto-exposure off with both on every
 * request, one worked out from what the camera last metered, a long exposure the picture's alone,
 * and the readings of each frame handed to the view.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class ManualExposureCamera2Test {
    /** A sixtieth of a second, in nanoseconds. */
    private static final long SIXTIETH = 16_666_667L;

    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, new int[] {
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE,
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR});
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE, new Range<>(50, 3200));
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE,
                new Range<>(100_000L, 30_000_000_000L));
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    /** The camera's ranges are reported once it opens, and nothing before. */
    @Test
    public void theRangesAreTheCamerasOwn() {
        assertFalse(module.isManualExposureSupported());
        open();
        assertTrue(module.isManualExposureSupported());
        assertEquals(50, module.getMinIso());
        assertEquals(3200, module.getMaxIso());
        assertEquals(100_000L, module.getMinExposureTimeNanos());
        assertEquals(30_000_000_000L, module.getMaxExposureTimeNanos());
    }

    /** Both set turn auto-exposure off and are on the repeating request as they are. */
    @Test
    public void bothSetAreAskedForAsTheyAre() {
        open();

        module.setIso(400);
        module.setExposureTimeNanos(SIXTIETH);
        FakeCamera2.idleMainLooper();

        CaptureRequest repeating = repeating();
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_AE_MODE_OFF),
                repeating.get(CaptureRequest.CONTROL_AE_MODE));
        assertEquals(Integer.valueOf(400), repeating.get(CaptureRequest.SENSOR_SENSITIVITY));
        assertEquals(Long.valueOf(SIXTIETH), repeating.get(CaptureRequest.SENSOR_EXPOSURE_TIME));
        assertEquals(Long.valueOf(SessionImpl.THIRTIETH_NANOS),
                repeating.get(CaptureRequest.SENSOR_FRAME_DURATION));
    }

    /** Back to auto, auto-exposure runs again. */
    @Test
    public void backToAutoTheCameraExposes() {
        open();
        module.setIso(400);
        FakeCamera2.idleMainLooper();

        module.setIso(0);
        FakeCamera2.idleMainLooper();

        assertNull(repeating().get(CaptureRequest.SENSOR_SENSITIVITY));
        assertFalse(Integer.valueOf(CaptureRequest.CONTROL_AE_MODE_OFF)
                .equals(repeating().get(CaptureRequest.CONTROL_AE_MODE)));
    }

    /** With only the ISO set, the exposure time keeps the light the camera last metered. */
    @Test
    public void anIsoAloneKeepsTheMeteredLight() {
        ShadowCallbackCameraCaptureSession.setResultValue(CaptureResult.SENSOR_SENSITIVITY, 100);
        ShadowCallbackCameraCaptureSession.setResultValue(CaptureResult.SENSOR_EXPOSURE_TIME,
                SIXTIETH);
        open();
        deliverFrames();

        module.setIso(200);
        FakeCamera2.idleMainLooper();

        Long time = repeating().get(CaptureRequest.SENSOR_EXPOSURE_TIME);
        assertNotNull(time);
        assertEquals(SIXTIETH / 2, time, 1);
    }

    /**
     * A long exposure is the picture's: the preview holds its frames to a fifteenth of a second
     * and raises the ISO to make up the light.
     */
    @Test
    public void aLongExposureIsHeldToAFrameInThePreview() {
        open();

        module.setIso(100);
        module.setExposureTimeNanos(TimeUnit.SECONDS.toNanos(2));
        FakeCamera2.idleMainLooper();

        CaptureRequest repeating = repeating();
        assertEquals(Long.valueOf(SessionImpl.PREVIEW_FRAME_NANOS),
                repeating.get(CaptureRequest.SENSOR_EXPOSURE_TIME));
        assertEquals(Integer.valueOf(3000), repeating.get(CaptureRequest.SENSOR_SENSITIVITY));
        assertEquals(TimeUnit.SECONDS.toNanos(2),
                module.manualExposure(0).exposureTimeNanos);
    }

    /** Each frame's readings reach the view's listener, as the camera reports them. */
    @Test
    public void theReadingsReachTheListener() {
        List<CameraReadings> heard = new ArrayList<>();
        cameraView.setOnCameraReadingsListener(heard::add);
        ShadowCallbackCameraCaptureSession.setResultValue(CaptureResult.SENSOR_SENSITIVITY, 320);
        ShadowCallbackCameraCaptureSession.setResultValue(CaptureResult.SENSOR_EXPOSURE_TIME,
                SIXTIETH);
        ShadowCallbackCameraCaptureSession.setResultValue(CaptureResult.LENS_FOCUS_DISTANCE, 2f);
        open();

        deliverFrames();

        assertFalse("readings are heard", heard.isEmpty());
        CameraReadings readings = heard.get(heard.size() - 1);
        assertEquals(320, readings.getIso());
        assertEquals(SIXTIETH, readings.getExposureTime(TimeUnit.NANOSECONDS));
        assertEquals(2f, readings.getFocusDistance(), 0f);
        assertEquals("one reading for frames that said the same", 1, heard.size());
    }

    private void open() {
        module.open();
        FakeCamera2.idleMainLooper();
    }

    private static void deliverFrames() {
        for (int i = 0; i < 3; i++) {
            ShadowCallbackCameraCaptureSession.deliverRepeatingFrame();
            FakeCamera2.idleMainLooper();
        }
    }

    private static CaptureRequest repeating() {
        CaptureRequest request = ShadowCallbackCameraCaptureSession.getLastRepeatingRequest();
        assertNotNull("expected a repeating request", request);
        return request;
    }
}
