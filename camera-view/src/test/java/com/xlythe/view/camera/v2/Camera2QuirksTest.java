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

    /** Has Build describe a phone, under a device name no quirk names. */
    private static void phone(String manufacturer, String brand, String model) {
        phone(manufacturer, brand, model, "generic");
    }

    /** Has Build describe a phone. */
    private static void phone(String manufacturer, String brand, String model, String device) {
        ShadowBuild.setManufacturer(manufacturer);
        ShadowBuild.setBrand(brand);
        ShadowBuild.setModel(model);
        ShadowBuild.setDevice(device);
    }
}
