package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.CameraView;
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

/**
 * Manual focus on the Camera2 backend: autofocus off with the lens distance on every request, held
 * to the lens's range, autofocus again at auto, and a tap that meters without refocusing.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class ManualFocusCamera2Test {
    /** The closest the fake lens focuses: 10 cm. */
    private static final float CLOSEST = 10f;

    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;

    /** Focus requests the view reported. */
    private final List<RectF> requested = new ArrayList<>();

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        giveTheLens(CLOSEST, CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        cameraView.setFocusListener(new CameraView.FocusListener() {
            @Override
            public void onFocusRequested(@NonNull RectF area) {
                requested.add(area);
            }

            @Override
            public void onFocusCompleted(@NonNull RectF area, boolean locked) {}
        });
        module = new Camera2Module(cameraView);
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    /** The lens's range is reported once it opens, and nothing before. */
    @Test
    public void theLensReportsItsRange() {
        assertFalse(module.isManualFocusSupported());
        assertEquals(0f, module.getMinimumFocusDistance(), 0f);
        open();
        assertTrue(module.isManualFocusSupported());
        assertEquals(CLOSEST, module.getMinimumFocusDistance(), 0f);
        assertTrue(module.isFocusDistanceCalibrated());
    }

    /** A distance asked for before opening turns autofocus off on the first request. */
    @Test
    public void aDistanceReachesTheRequest() {
        module.setFocusDistance(2f);
        open();
        CaptureRequest repeating = repeating();
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_AF_MODE_OFF),
                repeating.get(CaptureRequest.CONTROL_AF_MODE));
        assertEquals(2f, repeating.get(CaptureRequest.LENS_FOCUS_DISTANCE), 0f);
    }

    /** A distance closer than the lens focuses is taken at the closest; the request is kept. */
    @Test
    public void aDistancePastTheLensIsHeldToIt() {
        open();
        module.setFocusDistance(25f);
        FakeCamera2.idleMainLooper();
        assertEquals(CLOSEST, repeating().get(CaptureRequest.LENS_FOCUS_DISTANCE), 0f);
        assertEquals(25f, module.getFocusDistance(), 0f);
    }

    /** Back to auto, autofocus runs again and the lens is no longer told where to go. */
    @Test
    public void backToAutoTheCameraFocuses() {
        open();
        module.setFocusDistance(0f);
        FakeCamera2.idleMainLooper();
        assertEquals(0f, repeating().get(CaptureRequest.LENS_FOCUS_DISTANCE), 0f);

        module.setFocusDistance(CameraView.FOCUS_DISTANCE_AUTO);
        FakeCamera2.idleMainLooper();
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE),
                repeating().get(CaptureRequest.CONTROL_AF_MODE));
        assertNull(repeating().get(CaptureRequest.LENS_FOCUS_DISTANCE));
    }

    /** Focused by hand, a tap meters where it lands but reports no focus, since none happens. */
    @Test
    public void aTapMetersWithoutRefocusing() {
        open();
        module.setFocusDistance(1f);
        FakeCamera2.idleMainLooper();

        module.focus(new Rect(-100, -100, 100, 100), new Rect(-200, -200, 200, 200));
        FakeCamera2.idleMainLooper();

        CaptureRequest repeating = repeating();
        assertNotNull("the tap meters", repeating.get(CaptureRequest.CONTROL_AE_REGIONS));
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_AF_MODE_OFF),
                repeating.get(CaptureRequest.CONTROL_AF_MODE));
        assertTrue("no focus is reported", requested.isEmpty());
    }

    /** A fixed-focus lens can't be focused by hand, and keeps focusing itself. */
    @Test
    public void aFixedFocusLensIsNotFocusedByHand() {
        giveTheLens(0f, CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED);
        module.setFocusDistance(2f);
        open();
        assertFalse(module.isManualFocusSupported());
        assertFalse(module.isFocusDistanceCalibrated());
        assertNotEquals(Integer.valueOf(CaptureRequest.CONTROL_AF_MODE_OFF),
                repeating().get(CaptureRequest.CONTROL_AF_MODE));
    }

    /** Gives the back lens a closest focus and a calibration, and lets autofocus be turned off. */
    private void giveTheLens(float closest, int calibration) {
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, new int[] {
                        CameraMetadata.CONTROL_AF_MODE_OFF,
                        CameraMetadata.CONTROL_AF_MODE_AUTO,
                        CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                        CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO});
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE, closest);
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION, calibration);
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
