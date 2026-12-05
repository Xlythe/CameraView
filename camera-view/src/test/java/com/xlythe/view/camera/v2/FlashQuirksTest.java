package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.os.Looper;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowStopCountingCameraCaptureSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * The device quirks that change how the Camera2 backend fires the flash, run through the real
 * capture machinery: on a phone a quirk names, what it changes, and on a phone none names,
 * nothing.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowStopCountingCameraCaptureSession.class})
public class FlashQuirksTest {
    private final Context context = RuntimeEnvironment.getApplication();
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    /** Where a picture is written. */
    private File output;

    @Before
    public void setUp() {
        ShadowStopCountingCameraCaptureSession.reset();
        output = new File(context.getCacheDir(), "flash-quirks.jpg");
    }

    @After
    public void tearDown() {
        if (module != null) {
            module.close();
            FakeCamera2.idleMainLooper();
            cameraView.release();
        }
        output.delete();
        ShadowStopCountingCameraCaptureSession.reset();
    }

    /** A Galaxy A3 (2015) crashes after an auto-flash picture, so auto flash is plain auto. */
    @Test
    public void aGalaxyA3sAutoFlashIsPlainAutoExposure() throws Exception {
        phone("samsung", "samsung", "SM-A300F");
        openBackCamera(CameraView.Flash.AUTO);

        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_AE_MODE_ON),
                repeating().get(CaptureRequest.CONTROL_AE_MODE));
    }

    /** A Galaxy J7's auto flash is plain auto on its front camera only. */
    @Test
    public void aGalaxyJ7sAutoFlashIsPlainAutoExposureOnItsFrontCamera() throws Exception {
        phone("samsung", "samsung", "SM-J700F");
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        module.setFlash(CameraView.Flash.AUTO);
        module.setLensFacing(CameraView.LensFacing.FRONT);
        module.open();
        FakeCamera2.idleMainLooper();
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_AE_MODE_ON),
                repeating().get(CaptureRequest.CONTROL_AE_MODE));

        module.setLensFacing(CameraView.LensFacing.BACK);
        FakeCamera2.idleMainLooper();

        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH),
                repeating().get(CaptureRequest.CONTROL_AE_MODE));
    }

    /** Every other phone's auto flash is the camera's own, as before. */
    @Test
    public void anUnlistedPhonesAutoFlashIsTheCamerasOwn() throws Exception {
        openBackCamera(CameraView.Flash.AUTO);

        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH),
                repeating().get(CaptureRequest.CONTROL_AE_MODE));
    }

    /**
     * A Pixel 4a's flash fires too late, so the torch lights the picture: lit on the preview,
     * left to settle without metering, lit on the picture, and put out once it is in.
     */
    @Test
    public void aPixel4aLightsTheTorchForAFlashPicture() throws Exception {
        phone("Google", "google", "Pixel 4a");
        openBackCamera(CameraView.Flash.ON);
        ShadowCallbackCameraCaptureSession.setAeState(CaptureResult.CONTROL_AE_STATE_SEARCHING);

        module.takePicture(output);
        FakeCamera2.idleMainLooper();

        assertTorchLit("the preview", repeating());
        assertEquals("nothing meters", 0, precaptureTriggers().size());
        assertEquals("and the picture waits for exposure to settle", 0, stills().size());

        ShadowCallbackCameraCaptureSession.setResultValue(
                CaptureResult.FLASH_MODE, CaptureResult.FLASH_MODE_TORCH);
        ShadowCallbackCameraCaptureSession.setAeState(CaptureResult.CONTROL_AE_STATE_CONVERGED);
        ShadowCallbackCameraCaptureSession.deliverRepeatingFrame();
        FakeCamera2.idleMainLooper();

        assertEquals(1, stills().size());
        assertTorchLit("the picture", stills().get(0));
        assertEquals("the flash strategy is back",
                Integer.valueOf(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH),
                repeating().get(CaptureRequest.CONTROL_AE_MODE));
        assertFalse("and the torch out", isTorchLit(repeating()));
    }

    /** A picture whose exposure never settles under the torch is taken anyway, late. */
    @Test
    public void aPictureThatNeverSettlesUnderTheTorchIsTakenAnyway() throws Exception {
        phone("Google", "google", "Pixel 5");
        openBackCamera(CameraView.Flash.ON);
        ShadowCallbackCameraCaptureSession.setAeState(CaptureResult.CONTROL_AE_STATE_SEARCHING);

        module.takePicture(output);
        FakeCamera2.idleMainLooper();
        assertEquals(0, stills().size());

        shadowOf(Looper.getMainLooper())
                .idleFor(Duration.ofMillis(PictureSession.TORCH_SETTLE_TIMEOUT_MILLIS));

        assertEquals(1, stills().size());
        assertTorchLit("the picture", stills().get(0));
        assertFalse("the torch goes out after", isTorchLit(repeating()));
    }

    /** Every other phone meters with a pre-flash and fires the flash, as before. */
    @Test
    public void anUnlistedPhoneMetersAndFiresTheFlash() throws Exception {
        openBackCamera(CameraView.Flash.ON);

        module.takePicture(output);
        FakeCamera2.idleMainLooper();

        assertEquals(1, precaptureTriggers().size());
        assertEquals(1, stills().size());
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH),
                stills().get(0).get(CaptureRequest.CONTROL_AE_MODE));
        for (CaptureRequest request : ShadowCallbackCameraCaptureSession.getRepeatingRequests()) {
            assertFalse("the torch is never lit", isTorchLit(request));
        }
        assertTrue("and the preview never stops",
                ShadowStopCountingCameraCaptureSession.getStops().isEmpty());
    }

    /**
     * A Galaxy S24's flash underexposes through its ultra-wide, so while the ultra-wide streams
     * the torch lights the picture, and auto-exposure still meters for it.
     */
    @Test
    public void aGalaxyS24LightsTheTorchOnItsUltraWide() throws Exception {
        phone("samsung", "samsung", "SM-S921B");
        ShadowCallbackCameraCaptureSession.setResultValue(
                CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID, "2");
        openLogicalBackCamera(CameraView.Flash.ON);

        module.takePicture(output);
        FakeCamera2.idleMainLooper();

        assertEquals("auto-exposure meters", 1, precaptureTriggers().size());
        assertTorchLit("with the torch lit", precaptureTriggers().get(0));
        assertEquals(1, stills().size());
        assertTorchLit("the picture", stills().get(0));
        assertFalse("the torch goes out after", isTorchLit(repeating()));
    }

    /** On its main lens it fires the flash as any phone does. */
    @Test
    public void aGalaxyS24FiresTheFlashOnItsMainLens() throws Exception {
        phone("samsung", "samsung", "SM-S921B");
        ShadowCallbackCameraCaptureSession.setResultValue(
                CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID, "5");
        openLogicalBackCamera(CameraView.Flash.ON);

        module.takePicture(output);
        FakeCamera2.idleMainLooper();

        assertEquals(1, stills().size());
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH),
                stills().get(0).get(CaptureRequest.CONTROL_AE_MODE));
        for (CaptureRequest request : ShadowCallbackCameraCaptureSession.getRepeatingRequests()) {
            assertFalse("the torch is never lit", isTorchLit(request));
        }
    }

    /**
     * A Galaxy A71 5G never completes a flash picture while the preview repeats, so the preview
     * stops just before the picture and starts again once it is in.
     */
    @Test
    public void aGalaxyA715GStopsThePreviewForAFlashPicture() throws Exception {
        phone("samsung", "samsung", "SM-A716B");
        openBackCamera(CameraView.Flash.ON);
        int repeating = ShadowCallbackCameraCaptureSession.getRepeatingRequests().size();

        module.takePicture(output);
        FakeCamera2.idleMainLooper();

        List<Integer> stops = ShadowStopCountingCameraCaptureSession.getStops();
        assertEquals("one stop", 1, stops.size());
        assertEquals("after metering, before the picture",
                precaptureTriggers().size(), (int) stops.get(0));
        assertEquals(1, stills().size());
        assertEquals("the preview starts again once the picture is in",
                repeating + 1, ShadowCallbackCameraCaptureSession.getRepeatingRequests().size());
    }

    /** It doesn't stop for a picture without the flash. */
    @Test
    public void aGalaxyA715GKeepsThePreviewForAPictureWithoutTheFlash() throws Exception {
        phone("samsung", "samsung", "SM-A716B");
        openBackCamera(CameraView.Flash.OFF);

        module.takePicture(output);
        FakeCamera2.idleMainLooper();

        assertEquals(1, stills().size());
        assertTrue(ShadowStopCountingCameraCaptureSession.getStops().isEmpty());
    }

    private void openBackCamera(CameraView.Flash flash) {
        FakeCamera2.addBackAndFrontCameras(context);
        open(flash);
    }

    private void openLogicalBackCamera(CameraView.Flash flash) throws Exception {
        FakeCamera2.addLogicalBackCamera(context);
        open(flash);
    }

    private void open(CameraView.Flash flash) {
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        module.setFlash(flash);
        module.open();
        FakeCamera2.idleMainLooper();
    }

    /** The request the camera is repeating. */
    private static CaptureRequest repeating() {
        CaptureRequest request = ShadowCallbackCameraCaptureSession.getLastRepeatingRequest();
        assertNotNull("a repeating request", request);
        return request;
    }

    /** One-off requests that started auto-exposure's metering. */
    private static List<CaptureRequest> precaptureTriggers() {
        List<CaptureRequest> triggers = new ArrayList<>();
        for (CaptureRequest request : ShadowCallbackCameraCaptureSession.getCaptures()) {
            Integer trigger = request.get(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER);
            if (trigger != null && trigger == CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START) {
                triggers.add(request);
            }
        }
        return triggers;
    }

    /** One-off requests carrying a picture, which are the only ones that set a JPEG quality. */
    private static List<CaptureRequest> stills() {
        List<CaptureRequest> stills = new ArrayList<>();
        for (CaptureRequest request : ShadowCallbackCameraCaptureSession.getCaptures()) {
            if (request.get(CaptureRequest.JPEG_QUALITY) != null) {
                stills.add(request);
            }
        }
        return stills;
    }

    private static boolean isTorchLit(CaptureRequest request) {
        Integer flashMode = request.get(CaptureRequest.FLASH_MODE);
        Integer aeMode = request.get(CaptureRequest.CONTROL_AE_MODE);
        return flashMode != null && flashMode == CaptureRequest.FLASH_MODE_TORCH
                && aeMode != null && aeMode == CaptureRequest.CONTROL_AE_MODE_ON;
    }

    private static void assertTorchLit(String what, CaptureRequest request) {
        assertTrue(what + " carries the torch under plain auto-exposure", isTorchLit(request));
    }

    /** Has Build describe a phone. */
    private static void phone(String manufacturer, String brand, String model) {
        ShadowBuild.setManufacturer(manufacturer);
        ShadowBuild.setBrand(brand);
        ShadowBuild.setModel(model);
    }
}
