package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.os.Looper;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.time.Duration;
import java.util.EnumSet;
import java.util.List;

/**
 * The app's holds on exposure, white balance and focus, and its choice of metering, on the
 * Camera2 backend: each lock reaches the repeating request alone, waits for the camera to settle,
 * focus is held with a trigger, and exposure meters where the app chose.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class LocksAndMeteringTest {
    /** The fake back camera's active array. */
    private static final Rect ARRAY = new Rect(0, 0, 4000, 3000);

    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, new int[] {
                        CameraCharacteristics.CONTROL_AF_MODE_OFF,
                        CameraCharacteristics.CONTROL_AF_MODE_AUTO,
                        CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE});
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    /** Holding exposure holds it alone, and letting go frees it. */
    @Test
    public void holdingExposureHoldsItAlone() {
        open();

        module.setAppExposureLocked(true);
        FakeCamera2.idleMainLooper();
        assertTrue(module.isAppExposureLocked());
        assertEquals(Boolean.TRUE, repeating().get(CaptureRequest.CONTROL_AE_LOCK));
        assertNull(repeating().get(CaptureRequest.CONTROL_AWB_LOCK));

        module.setAppExposureLocked(false);
        FakeCamera2.idleMainLooper();
        assertNull(repeating().get(CaptureRequest.CONTROL_AE_LOCK));
    }

    /** Holding white balance holds it alone. */
    @Test
    public void holdingWhiteBalanceHoldsItAlone() {
        open();

        module.setAppWhiteBalanceLocked(true);
        FakeCamera2.idleMainLooper();
        assertTrue(module.isAppWhiteBalanceLocked());
        assertTrue(module.canLockWhiteBalance());
        assertEquals(Boolean.TRUE, repeating().get(CaptureRequest.CONTROL_AWB_LOCK));
        assertNull(repeating().get(CaptureRequest.CONTROL_AE_LOCK));
    }

    /**
     * A camera that has just opened holds its exposure only once it says it has settled, so the
     * hold keeps what it reached rather than its first guess.
     */
    @Test
    public void aHoldWaitsForExposureToSettle() {
        ShadowCallbackCameraCaptureSession.setAeState(CaptureResult.CONTROL_AE_STATE_SEARCHING);
        module.setAppExposureLocked(true);
        open();
        deliverFrames();
        assertNull("not while it is still metering",
                repeating().get(CaptureRequest.CONTROL_AE_LOCK));

        ShadowCallbackCameraCaptureSession.setAeState(CaptureResult.CONTROL_AE_STATE_CONVERGED);
        deliverFrames();

        assertEquals(Boolean.TRUE, repeating().get(CaptureRequest.CONTROL_AE_LOCK));
    }

    /** A camera that never says it has settled holds what it has after a moment. */
    @Test
    public void aCameraThatNeverSettlesHoldsAfterAMoment() {
        ShadowCallbackCameraCaptureSession.setAeState(CaptureResult.CONTROL_AE_STATE_SEARCHING);
        module.setAppExposureLocked(true);
        open();
        deliverFrames();
        assertNull(repeating().get(CaptureRequest.CONTROL_AE_LOCK));

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        FakeCamera2.idleMainLooper();

        assertEquals(Boolean.TRUE, repeating().get(CaptureRequest.CONTROL_AE_LOCK));
    }

    /** Holding focus sends one trigger that holds it, and letting go one that frees it. */
    @Test
    public void holdingFocusTriggersAndLettingGoCancels() {
        open();
        int before = triggers(CaptureRequest.CONTROL_AF_TRIGGER_START);

        module.setAppFocusLocked(true);
        FakeCamera2.idleMainLooper();
        assertEquals(before + 1, triggers(CaptureRequest.CONTROL_AF_TRIGGER_START));

        module.setAppFocusLocked(true);
        FakeCamera2.idleMainLooper();
        assertEquals("holding twice triggers once",
                before + 1, triggers(CaptureRequest.CONTROL_AF_TRIGGER_START));

        module.setAppFocusLocked(false);
        FakeCamera2.idleMainLooper();
        assertEquals(1, triggers(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL));
    }

    /**
     * A focus asked for while focus is held lets go, focuses on the new point and holds there.
     */
    @Test
    public void aFocusWhileHeldMovesTheHold() {
        open();
        module.setAppFocusLocked(true);
        FakeCamera2.idleMainLooper();
        int starts = triggers(CaptureRequest.CONTROL_AF_TRIGGER_START);

        module.focus(new Rect(-100, -100, 100, 100), new Rect(-150, -150, 150, 150));
        FakeCamera2.idleMainLooper();

        assertEquals(1, triggers(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL));
        assertEquals(starts + 1, triggers(CaptureRequest.CONTROL_AF_TRIGGER_START));
    }

    /** Centre-weighted meters the middle 40% of the frame. */
    @Test
    public void centreWeightedMetersTheMiddle() {
        open();

        module.setMetering(CameraView.Metering.CENTER_WEIGHTED);
        FakeCamera2.idleMainLooper();

        MeteringRectangle[] regions = repeating().get(CaptureRequest.CONTROL_AE_REGIONS);
        assertNotNull(regions);
        assertEquals(1, regions.length);
        assertEquals(new Rect(1200, 900, 2800, 2100), regions[0].getRect());
        assertEquals(MeteringRectangle.METERING_WEIGHT_MAX, regions[0].getMeteringWeight());
    }

    /** With room for a second region, the whole frame meters behind the middle. */
    @Test
    public void centreWeightedAddsTheWholeFrameWhereItCan() {
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.CONTROL_MAX_REGIONS_AE, 3);
        module.setMetering(CameraView.Metering.CENTER_WEIGHTED);
        open();

        MeteringRectangle[] regions = repeating().get(CaptureRequest.CONTROL_AE_REGIONS);
        assertNotNull(regions);
        assertEquals(2, regions.length);
        assertEquals(ARRAY, regions[1].getRect());
        assertEquals(100, regions[1].getMeteringWeight());
    }

    /** A spot meters a small region where focus was last asked for, and focus looks there too. */
    @Test
    public void aSpotMetersThePointFocusedOn() {
        open();
        module.setMetering(CameraView.Metering.SPOT);

        module.focus(new Rect(400, 400, 600, 600), new Rect(350, 350, 650, 650));
        FakeCamera2.idleMainLooper();

        MeteringRectangle[] exposure = repeating().get(CaptureRequest.CONTROL_AE_REGIONS);
        assertNotNull(exposure);
        assertEquals(1, exposure.length);
        // 500 across the -1000 to 1000 range is three quarters of the way, a 4% spot round it.
        assertEquals(new Rect(2920, 2190, 3080, 2310), exposure[0].getRect());
        MeteringRectangle[] focus = repeating().get(CaptureRequest.CONTROL_AF_REGIONS);
        assertNotNull(focus);
        assertEquals(1, focus.length);
        assertEquals(new Rect(2700, 2025, 3300, 2475), focus[0].getRect());
    }

    /** The whole frame meters the tapped point, as it always did. */
    @Test
    public void theWholeFrameMetersTheTappedPoint() {
        open();

        module.focus(new Rect(400, 400, 600, 600), new Rect(350, 350, 650, 650));
        FakeCamera2.idleMainLooper();

        assertArrayEquals(repeating().get(CaptureRequest.CONTROL_AF_REGIONS),
                repeating().get(CaptureRequest.CONTROL_AE_REGIONS));
    }

    /** Every metering is offered on a camera that takes exposure regions, and only the whole frame otherwise. */
    @Test
    public void meteringIsOfferedWhereTheCameraTakesRegions() {
        open();
        assertEquals(EnumSet.allOf(CameraView.Metering.class), module.getSupportedMetering());

        module.close();
        FakeCamera2.idleMainLooper();
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.CONTROL_MAX_REGIONS_AE, 0);
        open();
        assertEquals(EnumSet.of(CameraView.Metering.MATRIX), module.getSupportedMetering());
        assertFalse(module.getSupportedMetering().contains(CameraView.Metering.SPOT));
    }

    /** The settled states, each its own: exposure's flash-required counts, white balance has none. */
    @Test
    public void whatCountsAsSettled() {
        assertTrue(Camera2Module.exposureSettled(null));
        assertTrue(Camera2Module.exposureSettled(CaptureResult.CONTROL_AE_STATE_CONVERGED));
        assertTrue(Camera2Module.exposureSettled(CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED));
        assertTrue(Camera2Module.exposureSettled(CaptureResult.CONTROL_AE_STATE_LOCKED));
        assertFalse(Camera2Module.exposureSettled(CaptureResult.CONTROL_AE_STATE_SEARCHING));
        assertFalse(Camera2Module.exposureSettled(CaptureResult.CONTROL_AE_STATE_PRECAPTURE));
        assertTrue(Camera2Module.whiteBalanceSettled(null));
        assertTrue(Camera2Module.whiteBalanceSettled(CaptureResult.CONTROL_AWB_STATE_CONVERGED));
        assertFalse(Camera2Module.whiteBalanceSettled(CaptureResult.CONTROL_AWB_STATE_SEARCHING));
    }

    private void open() {
        module.open();
        FakeCamera2.idleMainLooper();
    }

    /** Delivers a few frames of the repeating request, and runs what they set off. */
    private static void deliverFrames() {
        for (int i = 0; i < 3; i++) {
            ShadowCallbackCameraCaptureSession.deliverRepeatingFrame();
            FakeCamera2.idleMainLooper();
        }
    }

    /** How many one-off captures carried this focus trigger. */
    private static int triggers(int trigger) {
        int count = 0;
        List<CaptureRequest> captures = ShadowCallbackCameraCaptureSession.getCaptures();
        for (CaptureRequest capture : captures) {
            Integer value = capture.get(CaptureRequest.CONTROL_AF_TRIGGER);
            if (value != null && value == trigger) {
                count++;
            }
        }
        return count;
    }

    private static CaptureRequest repeating() {
        CaptureRequest request = ShadowCallbackCameraCaptureSession.getLastRepeatingRequest();
        assertNotNull("expected a repeating request", request);
        return request;
    }
}
