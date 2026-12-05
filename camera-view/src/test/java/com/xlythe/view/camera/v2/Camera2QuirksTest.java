package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;

/**
 * Which phones each device quirk names: every phone CameraX names for it, and none of the phones
 * beside them that it doesn't.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class Camera2QuirksTest {
    /** The back camera's characteristics, for the quirks that depend on the camera. */
    private CameraCharacteristics back;

    @Before
    public void setUp() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        back = context.getSystemService(CameraManager.class)
                .getCameraCharacteristics(FakeCamera2.BACK_ID);
    }

    /** Robolectric's own phone is one no quirk names, which every other test relies on. */
    @Test
    public void noQuirkNamesAnUnlistedPhone() {
        for (Camera2Quirks quirk : Camera2Quirks.values()) {
            assertFalse(quirk + " with the camera", quirk.matches(back));
            assertFalse(quirk + " without it", quirk.matches(null));
        }
    }

    @Test
    public void theZoomRatioRangeThrowsOnTheThreePhonesCameraXNames() {
        phone("Jio", "Jio", "LS1542QWN");
        assertTrue("the JioPhone Next", Camera2Quirks.ZOOM_RATIO_RANGE_THROWS.matches(back));
        phone("samsung", "samsung", "SM-A025F");
        assertTrue("the Galaxy A02s", Camera2Quirks.ZOOM_RATIO_RANGE_THROWS.matches(back));
        phone("samsung", "samsung", "SM-A025M");
        assertTrue("in each region", Camera2Quirks.ZOOM_RATIO_RANGE_THROWS.matches(back));
        phone("samsung", "samsung", "SM-S124DL");
        assertTrue("and its US carrier model",
                Camera2Quirks.ZOOM_RATIO_RANGE_THROWS.matches(back));
        phone("vivo", "vivo", "vivo 2039");
        assertTrue("the Vivo V2039", Camera2Quirks.ZOOM_RATIO_RANGE_THROWS.matches(back));
        assertTrue("whatever the camera", Camera2Quirks.ZOOM_RATIO_RANGE_THROWS.matches(null));
    }

    @Test
    public void theZoomRatioRangeReadsOnThePhonesBesideThem() {
        phone("samsung", "samsung", "SM-A022F");
        assertFalse("the Galaxy A02", Camera2Quirks.ZOOM_RATIO_RANGE_THROWS.matches(back));
        phone("samsung", "samsung", "SM-S124");
        assertFalse("a model the carrier one only starts with",
                Camera2Quirks.ZOOM_RATIO_RANGE_THROWS.matches(back));
        phone("Google", "google", "SM-A025F");
        assertFalse("a Samsung model name on another maker's phone",
                Camera2Quirks.ZOOM_RATIO_RANGE_THROWS.matches(back));
        phone("vivo", "vivo", "V2039");
        assertFalse("the Vivo's other spelling, which CameraX doesn't name",
                Camera2Quirks.ZOOM_RATIO_RANGE_THROWS.matches(back));
    }

    @Test
    public void abortingCapturesCrashesOnTheThreeKindsOfPhoneCameraXNames() {
        phone("TECNO MOBILE LIMITED", "TECNO", "TECNO KJ5");
        assertTrue("any Tecno, by its brand", Camera2Quirks.ABORT_CAPTURES_CRASHES.matches(back));
        phone("Tecno-mobile", "Spark", "TECNO KJ5");
        assertTrue("or by its maker", Camera2Quirks.ABORT_CAPTURES_CRASHES.matches(back));
        phone("samsung", "samsung", "SM-N975U", "d2q");
        assertTrue("the Galaxy Note10+ (Snapdragon)",
                Camera2Quirks.ABORT_CAPTURES_CRASHES.matches(back));
        phone("Xiaomi", "POCO", "M2102J20SG");
        assertTrue("the Poco X3 Pro, which Xiaomi makes",
                Camera2Quirks.ABORT_CAPTURES_CRASHES.matches(back));
        assertTrue("whatever the camera", Camera2Quirks.ABORT_CAPTURES_CRASHES.matches(null));
    }

    @Test
    public void abortingCapturesIsSafeOnThePhonesBesideThem() {
        phone("samsung", "samsung", "SM-N975F", "d2s");
        assertFalse("the Galaxy Note10+ (Exynos)",
                Camera2Quirks.ABORT_CAPTURES_CRASHES.matches(back));
        phone("Xiaomi", "Xiaomi", "M2102J20SG");
        assertFalse("the X3 Pro's model under the Xiaomi brand, which CameraX doesn't name",
                Camera2Quirks.ABORT_CAPTURES_CRASHES.matches(back));
        phone("Xiaomi", "POCO", "M2007J20CG");
        assertFalse("the Poco X3 NFC", Camera2Quirks.ABORT_CAPTURES_CRASHES.matches(back));
    }

    @Test
    public void aStillFailsBesideARecordingOnThePhonesCameraXNames() {
        Camera2Quirks quirk = Camera2Quirks.STILL_FAILS_BESIDE_RECORDING;
        phone("BLU", "BLU", "Studio X10");
        assertTrue("the Blu Studio X10", quirk.matches(back));
        phone("itel", "Itel", "itel W6004");
        assertTrue("the Itel W6004", quirk.matches(back));
        phone("vivo", "vivo", "vivo 1805");
        assertTrue("the Vivo 1805", quirk.matches(back));
        phone("Positivo", "Positivo", "Twist 2 Pro");
        assertTrue("the Positivo Twist 2 Pro", quirk.matches(back));
        phone("motorola", "motorola", "moto e13");
        assertTrue("the Moto E13", quirk.matches(back));
        phone("samsung", "samsung", "SM-X200", "gta8wifi");
        assertTrue("the Galaxy Tab A8", quirk.matches(back));
        phone("samsung", "samsung", "SM-A536B");
        assertTrue("the Galaxy A53", quirk.matches(back));
        phone("samsung", "samsung", "SM-A536U1");
        assertTrue("in each region", quirk.matches(back));
        phone("samsung", "samsung", "SM-A035M", "a03", "ums9230_4h10");
        assertTrue("a phone on a UniSoc chip, by its hardware", quirk.matches(back));
        phone("itel", "Itel", "itel A70", "itel-A70", "sp9863a");
        assertTrue("an Itel on a UniSoc chip", quirk.matches(back));
        assertTrue("whatever the camera", quirk.matches(null));
    }

    @Test
    @Config(sdk = 29)
    public void andOnThePixel4XLOnApi29() {
        phone("Google", "google", "Pixel 4 XL");
        assertTrue(Camera2Quirks.STILL_FAILS_BESIDE_RECORDING.matches(back));
    }

    @Test
    @Config(sdk = 31)
    public void andOnAPhoneWhoseChipSaysUniSoc() {
        phone("Nokia", "Nokia", "Nokia C21");
        ShadowBuild.setSystemOnChipManufacturer("Spreadtrum");
        assertTrue(Camera2Quirks.STILL_FAILS_BESIDE_RECORDING.matches(back));
    }

    @Test
    public void aStillKeepsWorkingBesideARecordingOnThePhonesBesideThem() {
        Camera2Quirks quirk = Camera2Quirks.STILL_FAILS_BESIDE_RECORDING;
        phone("Google", "google", "Pixel 4 XL");
        assertFalse("the Pixel 4 XL after API 29", quirk.matches(back));
        phone("samsung", "samsung", "SM-A546B");
        assertFalse("the Galaxy A54", quirk.matches(back));
        phone("motorola", "motorola", "moto e14");
        assertFalse("the Moto E14", quirk.matches(back));
        phone("samsung", "samsung", "SM-S911B", "dm1q", "qcom");
        assertFalse("a Qualcomm phone", quirk.matches(back));
        phone("samsung", "samsung", "SM-A057F", "a05s", "sp9863a");
        assertFalse("a hardware name UniSoc uses only on an Itel", quirk.matches(back));
    }

    @Test
    public void aStillFailsBesideAFrontRecordingOnlyOnTheFrontCamera() throws Exception {
        Camera2Quirks quirk = Camera2Quirks.STILL_FAILS_BESIDE_FRONT_RECORDING;
        CameraCharacteristics front = RuntimeEnvironment.getApplication()
                .getSystemService(CameraManager.class)
                .getCameraCharacteristics(FakeCamera2.FRONT_ID);
        for (String model : new String[] {"Pixel 4a", "Pixel 4a (5G)", "Pixel 5", "Pixel 5a"}) {
            phone("Google", "google", model);
            assertTrue(model + "'s front camera", quirk.matches(front));
            assertFalse(model + "'s back camera", quirk.matches(back));
            assertFalse(model + " without its camera", quirk.matches(null));
        }
        phone("OnePlus", "OnePlus", "CPH2583");
        assertTrue("the OnePlus 12's front camera", quirk.matches(front));
        assertFalse("and not its back camera", quirk.matches(back));
        phone("Google", "google", "Pixel 6");
        assertFalse("the Pixel 6", quirk.matches(front));
        phone("OnePlus", "OnePlus", "CPH2581");
        assertFalse("the OnePlus 12R", quirk.matches(front));
    }

    @Test
    public void recordingsCarryThePreviewIntentOnThePhonesCameraXNames() throws Exception {
        CameraCharacteristics front = RuntimeEnvironment.getApplication()
                .getSystemService(CameraManager.class)
                .getCameraCharacteristics(FakeCamera2.FRONT_ID);
        phone("samsung", "samsung", "SM-M556B", "m55xq");
        assertTrue("the Galaxy M55",
                Camera2Quirks.RECORD_TEMPLATE_STALLS_OTHER_STREAMS.matches(back));
        phone("HUAWEI", "HUAWEI", "ELS-NX9");
        assertTrue("any Huawei", Camera2Quirks.PREVIEW_LAGS_WHILE_RECORDING.matches(back));
        phone("HUAWEI", "HUAWEI", "HUAWEI ALE-L04");
        assertTrue("the Huawei P8 Lite",
                Camera2Quirks.PREVIEW_STRETCHES_WHILE_RECORDING.matches(back));
        for (String model : new String[] {"SM-J320F", "SM-J510FN", "SM-J700F", "SM-J111F"}) {
            phone("samsung", "samsung", model);
            assertTrue(model, Camera2Quirks.PREVIEW_STRETCHES_WHILE_RECORDING.matches(back));
            assertTrue(model, Camera2Quirks.recordsWithPreviewIntent(back));
        }
        phone("OPPO", "OPPO", "A37f");
        assertTrue("the Oppo A37F",
                Camera2Quirks.PREVIEW_STRETCHES_WHILE_RECORDING.matches(back));
        phone("Google", "google", "Pixel 8");
        assertTrue("the Pixel 8's front camera",
                Camera2Quirks.FRONT_RECORDING_IS_NOISY.matches(front));
        assertTrue(Camera2Quirks.recordsWithPreviewIntent(front));
        assertFalse("and not its back camera",
                Camera2Quirks.FRONT_RECORDING_IS_NOISY.matches(back));
        assertFalse(Camera2Quirks.recordsWithPreviewIntent(back));
        phone("TCL", "TCL", "T790Y");
        assertTrue("any TCL", Camera2Quirks.RECORD_TEMPLATE_UNDEREXPOSES.matches(back));
        assertTrue("whose template carries the preview intent",
                Camera2Quirks.recordsWithPreviewIntent(back));
    }

    @Test
    public void recordingsKeepTheRecordIntentOnThePhonesBesideThem() throws Exception {
        CameraCharacteristics front = RuntimeEnvironment.getApplication()
                .getSystemService(CameraManager.class)
                .getCameraCharacteristics(FakeCamera2.FRONT_ID);
        phone("samsung", "samsung", "SM-M546B", "m54x");
        assertFalse("the Galaxy M54", Camera2Quirks.recordsWithPreviewIntent(back));
        phone("HONOR", "HONOR", "REA-NX9");
        assertFalse("an Honor, no longer a Huawei", Camera2Quirks.recordsWithPreviewIntent(back));
        phone("samsung", "samsung", "SM-J330F");
        assertFalse("the Galaxy J3 (2017)", Camera2Quirks.recordsWithPreviewIntent(back));
        phone("Google", "google", "Pixel 8 Pro");
        assertFalse("the Pixel 8 Pro", Camera2Quirks.recordsWithPreviewIntent(front));
        phone("TCL", "Alcatel", "5059X");
        assertFalse("an Alcatel that TCL makes, which CameraX doesn't name",
                Camera2Quirks.recordsWithPreviewIntent(back));
    }

    /** Has Build describe a phone, under a device name no quirk names. */
    private static void phone(String manufacturer, String brand, String model) {
        phone(manufacturer, brand, model, "generic");
    }

    /** Has Build describe a phone, on hardware no quirk names. */
    private static void phone(String manufacturer, String brand, String model, String device) {
        phone(manufacturer, brand, model, device, "generic");
    }

    /** Has Build describe a phone. */
    private static void phone(String manufacturer, String brand, String model, String device,
            String hardware) {
        ShadowBuild.setManufacturer(manufacturer);
        ShadowBuild.setBrand(brand);
        ShadowBuild.setModel(model);
        ShadowBuild.setDevice(device);
        ShadowBuild.setHardware(hardware);
    }
}
