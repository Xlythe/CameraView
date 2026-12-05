package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.util.Range;
import android.util.Size;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;
import org.robolectric.shadows.ShadowSystemProperties;

import java.util.Arrays;
import java.util.List;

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

    @Test
    public void autoFlashIsPlainAutoExposureOnThePhonesCameraXNames() throws Exception {
        for (String model : new String[] {"SM-A300F", "SM-A300FU", "SM-A3009", "SM-J510FN"}) {
            phone("samsung", "samsung", model);
            assertTrue(model, Camera2Quirks.AUTO_FLASH_CRASHES.matches(back));
            assertTrue(model + " on any camera", Camera2Quirks.disablesAutoFlash(front()));
        }
        phone("TCL", "Alcatel", "5059X");
        assertTrue("the Alcatel 1X", Camera2Quirks.disablesAutoFlash(back));
        phone("samsung", "samsung", "SM-J700F");
        assertTrue("the Galaxy J7's front camera", Camera2Quirks.disablesAutoFlash(front()));
        assertFalse("and not its back camera", Camera2Quirks.disablesAutoFlash(back));
        phone("samsung", "samsung", "SM-A310F");
        assertFalse("the Galaxy A3 (2016)", Camera2Quirks.disablesAutoFlash(back));
        phone("samsung", "samsung", "SM-J510F");
        assertFalse("a J5 (2016) model CameraX doesn't name",
                Camera2Quirks.disablesAutoFlash(back));
    }

    @Test
    public void thePreviewStopsForAFlashPictureOnlyOnTheGalaxyA715G() {
        phone("samsung", "samsung", "SM-A716B");
        assertTrue(Camera2Quirks.FLASH_STILL_NEEDS_PREVIEW_STOPPED.matches(back));
        phone("samsung", "samsung", "SM-A716U1");
        assertTrue("in each region", Camera2Quirks.FLASH_STILL_NEEDS_PREVIEW_STOPPED.matches(back));
        phone("samsung", "samsung", "SM-A715F");
        assertFalse("the Galaxy A71 (4G)",
                Camera2Quirks.FLASH_STILL_NEEDS_PREVIEW_STOPPED.matches(back));
    }

    @Test
    public void theTorchLightsFlashPicturesOnTheBackCamerasCameraXNames() throws Exception {
        String[][] phones = {
                {"Google", "google", "Pixel 3a"}, {"Google", "google", "Pixel 3a XL"},
                {"Google", "google", "Pixel 4"}, {"Google", "google", "Pixel 4 XL"},
                {"Google", "google", "Pixel 4a"}, {"Google", "google", "Pixel 4a (5G)"},
                {"Google", "google", "Pixel 5"}, {"Google", "google", "Pixel 5a"},
                {"samsung", "samsung", "SM-A320FL"}, {"motorola", "motorola", "moto g(20)"},
                {"itel", "Itel", "itel L6006"}, {"realme", "realme", "RMX3231"},
                {"samsung", "samsung", "SM-N920C"}, {"vivo", "vivo", "vivo 1610"},
                {"samsung", "samsung", "SM-G930V"}, {"samsung", "samsung", "SM-G935T"},
                {"samsung", "samsung", "SM-J530F"}, {"samsung", "samsung", "SM-G610F"},
                {"itel", "Itel", "itel W6004"}, {"samsung", "samsung", "SM-J700M"},
        };
        for (String[] phone : phones) {
            phone(phone[0], phone[1], phone[2]);
            assertTrue(phone[2], Camera2Quirks.usesTorchAsFlash(back));
        }
        phone("samsung", "samsung", "SM-G935F");
        assertFalse("the S7 edge sold in Europe, which CameraX doesn't name",
                Camera2Quirks.usesTorchAsFlash(back));
    }

    @Test
    public void theTorchLightsOnlyTheCamerasEachQuirkNames() throws Exception {
        phone("Google", "google", "Pixel 4a");
        assertFalse("a Pixel 4a's front camera", Camera2Quirks.usesTorchAsFlash(front()));
        phone("samsung", "samsung", "SM-J700F");
        assertTrue("a Galaxy J7's front camera", Camera2Quirks.usesTorchAsFlash(front()));
        assertFalse("and not its back camera", Camera2Quirks.usesTorchAsFlash(back));
        phone("samsung", "samsung", "SM-J700M");
        assertTrue("the J7 (SM-J700M) on either camera",
                Camera2Quirks.usesTorchAsFlash(front()) && Camera2Quirks.usesTorchAsFlash(back));
        phone("Google", "google", "Pixel 6");
        assertFalse("the Pixel 6", Camera2Quirks.usesTorchAsFlash(back));
        phone("samsung", "samsung", "SM-A325F");
        assertFalse("the Galaxy A32", Camera2Quirks.usesTorchAsFlash(back));
        phone("samsung", "samsung", "SM-N950F");
        assertFalse("the Note 8", Camera2Quirks.usesTorchAsFlash(back));
        phone("Google", "google", "Pixel 4a");
        assertFalse("without the camera, which it depends on",
                Camera2Quirks.usesTorchAsFlash(null));
    }

    @Test
    public void theUltraWideQuirkNamesOnlyTheGalaxyS24sBackCamera() throws Exception {
        phone("samsung", "samsung", "SM-S921B");
        assertTrue(Camera2Quirks.ULTRA_WIDE_FLASH_UNDEREXPOSES.matches(back));
        assertFalse("not its front camera",
                Camera2Quirks.ULTRA_WIDE_FLASH_UNDEREXPOSES.matches(front()));
        assertFalse("nor among the quirks that always light the torch",
                Camera2Quirks.usesTorchAsFlash(back));
        phone("samsung", "samsung", "SM-S926B");
        assertFalse("the Galaxy S24+", Camera2Quirks.ULTRA_WIDE_FLASH_UNDEREXPOSES.matches(back));
        phone("samsung", "samsung", "SM-S938B");
        assertFalse("the Galaxy S25 Ultra",
                Camera2Quirks.ULTRA_WIDE_FLASH_UNDEREXPOSES.matches(back));
    }

    @Test
    public void aSamsungLegacyCameraWaitsForOneFrameBeforeAStill() {
        phone("samsung", "samsung", "SM-J120H");
        assertFalse("not at the FULL level", Camera2Quirks.STILL_FAILS_BEFORE_THE_FIRST_FRAME
                .matches(back));
        assertEquals(0, Camera2Quirks.repeatingFramesBeforeStill(back));
        legacy(FakeCamera2.BACK_ID);
        assertTrue(Camera2Quirks.STILL_FAILS_BEFORE_THE_FIRST_FRAME.matches(back));
        assertEquals(1, Camera2Quirks.repeatingFramesBeforeStill(back));
        phone("motorola", "motorola", "moto g(5)");
        assertFalse("another maker's LEGACY camera",
                Camera2Quirks.STILL_FAILS_BEFORE_THE_FIRST_FRAME.matches(back));
        assertEquals(0, Camera2Quirks.repeatingFramesBeforeStill(back));
    }

    @Test
    @Config(sdk = 33)
    public void aPixel6Or7WaitsForTenFramesBeforeAStillBeforeApi34() {
        for (String device : new String[] {"oriole", "raven", "bluejay", "panther", "cheetah",
                "lynx"}) {
            phone("Google", "google", "Pixel", device);
            assertTrue(device, Camera2Quirks.STILL_FAILS_BEFORE_TEN_FRAMES.matches(back));
            assertEquals(device, 10, Camera2Quirks.repeatingFramesBeforeStill(back));
        }
        phone("Google", "google", "Pixel 8 Pro", "husky");
        assertEquals("the Pixel 8 Pro", 0, Camera2Quirks.repeatingFramesBeforeStill(back));
    }

    @Test
    public void aPixel6WaitsForNoFramesFromApi34() {
        phone("Google", "google", "Pixel 6", "oriole");
        assertFalse(Camera2Quirks.STILL_FAILS_BEFORE_TEN_FRAMES.matches(back));
        assertEquals(0, Camera2Quirks.repeatingFramesBeforeStill(back));
    }

    @Test
    public void aLegacyCameraAsksForTheRangeThatReachesLowestAt30() {
        FakeCamera2.setCharacteristic(RuntimeEnvironment.getApplication(), FakeCamera2.BACK_ID,
                CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, new Range[] {
                        new Range<>(15, 15), new Range<>(15, 30), new Range<>(7, 30),
                        new Range<>(30, 30), new Range<>(24, 24)});
        assertNull("not at the FULL level", Camera2Quirks.aeTargetFpsRange(back));
        legacy(FakeCamera2.BACK_ID);
        assertEquals(new Range<>(7, 30), Camera2Quirks.aeTargetFpsRange(back));
        assertNull("without the camera", Camera2Quirks.aeTargetFpsRange(null));
    }

    @Test
    public void aLegacyCameraOnAndroid5PublishesItsRangesInThousands() {
        legacy(FakeCamera2.BACK_ID);
        FakeCamera2.setCharacteristic(RuntimeEnvironment.getApplication(), FakeCamera2.BACK_ID,
                CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, new Range[] {
                        new Range<>(30000, 30000), new Range<>(10000, 30000)});
        assertEquals(new Range<>(10, 30), Camera2Quirks.aeTargetFpsRange(back));
    }

    @Test
    public void aLegacyCameraWithNoRangeAt30AsksForNone() {
        legacy(FakeCamera2.BACK_ID);
        FakeCamera2.setCharacteristic(RuntimeEnvironment.getApplication(), FakeCamera2.BACK_ID,
                CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, new Range[] {
                        new Range<>(15, 15), new Range<>(15, 24)});
        assertNull(Camera2Quirks.aeTargetFpsRange(back));
    }

    @Test
    @Config(sdk = 32)
    public void aSamsungFrontCameraMirrorsItsFocusRegionBeforeApi33() throws Exception {
        phone("samsung", "samsung", "SM-G991B");
        assertTrue(Camera2Quirks.FRONT_FOCUS_REGION_MIRRORED.matches(front()));
        assertFalse("not its back camera",
                Camera2Quirks.FRONT_FOCUS_REGION_MIRRORED.matches(back));
        phone("Google", "google", "Pixel 6");
        assertFalse("another maker's front camera",
                Camera2Quirks.FRONT_FOCUS_REGION_MIRRORED.matches(front()));
    }

    @Test
    @Config(sdk = 33)
    public void aSamsungFrontCameraFocusesWhereAskedFromApi33() throws Exception {
        phone("samsung", "samsung", "SM-G991B");
        assertFalse(Camera2Quirks.FRONT_FOCUS_REGION_MIRRORED.matches(front()));
    }

    @Test
    public void anUnlistedPhoneGetsExactlyTheSizesItOffers() {
        Size[] sizes = {new Size(4000, 3000), new Size(1920, 1080), new Size(1280, 720)};
        for (Camera2Quirks.Output output : Camera2Quirks.Output.values()) {
            assertSame(output.name(), sizes, Camera2Quirks.outputSizes(back, "0", output, sizes));
            assertNull(Camera2Quirks.verifiedSize(back, output));
        }
        assertSame(sizes, Camera2Quirks.recordingSizes(back, "0", sizes));
    }

    @Test
    public void aOnePlus6LeavesOutTheJpegSizesItFramesWrong() throws Exception {
        phone("OnePlus", "OnePlus", "ONEPLUS A6003", "OnePlus6");
        Size[] sizes = {new Size(4160, 3120), new Size(4000, 3000), new Size(4000, 2250)};
        assertEquals(Arrays.asList(new Size(4000, 2250)), Arrays.asList(
                Camera2Quirks.outputSizes(back, "0", Camera2Quirks.Output.JPEG, sizes)));
        assertSame("its front camera", sizes,
                Camera2Quirks.outputSizes(front(), "1", Camera2Quirks.Output.JPEG, sizes));
        assertSame("a preview", sizes,
                Camera2Quirks.outputSizes(back, "0", Camera2Quirks.Output.PRIVATE, sizes));
    }

    @Test
    public void aGalaxyJ7PrimeLeavesOutTheSizesItStretchesFromApi27() throws Exception {
        phone("samsung", "samsung", "SM-G610F", "on7xelte");
        Size[] sizes = {new Size(1920, 1080), new Size(1440, 1080), new Size(1280, 720)};
        assertEquals(Arrays.asList(new Size(1440, 1080), new Size(1280, 720)), Arrays.asList(
                Camera2Quirks.outputSizes(back, "0", Camera2Quirks.Output.PRIVATE, sizes)));
        Size[] square = {new Size(1920, 1920), new Size(1440, 1080)};
        assertEquals(Arrays.asList(new Size(1440, 1080)), Arrays.asList(
                Camera2Quirks.outputSizes(front(), "1", Camera2Quirks.Output.YUV, square)));
    }

    @Test
    @Config(sdk = 26)
    public void aGalaxyJ7PrimeKeepsItsSizesBeforeApi27() {
        phone("samsung", "samsung", "SM-G610F", "on7xelte");
        Size[] sizes = {new Size(1920, 1080), new Size(1280, 720)};
        assertSame(sizes,
                Camera2Quirks.outputSizes(back, "0", Camera2Quirks.Output.PRIVATE, sizes));
    }

    @Test
    public void theOtherPhonesLeaveOutTheirOwnSizes() throws Exception {
        phone("Xiaomi", "Redmi", "Redmi Note 9 Pro", "joyeuse");
        assertEquals(Arrays.asList(new Size(4000, 3000)), Arrays.asList(Camera2Quirks.outputSizes(
                back, "0", Camera2Quirks.Output.JPEG,
                new Size[] {new Size(9280, 6944), new Size(4000, 3000)})));
        phone("HUAWEI", "HUAWEI", "ANE-LX1", "HWANE");
        assertEquals(Arrays.asList(new Size(1280, 720)), Arrays.asList(Camera2Quirks.outputSizes(
                back, "0", Camera2Quirks.Output.YUV,
                new Size[] {new Size(720, 720), new Size(400, 400), new Size(1280, 720)})));
        phone("samsung", "samsung", "SM-A057G", "a05s");
        assertEquals(Arrays.asList(new Size(1920, 1080)), Arrays.asList(Camera2Quirks.outputSizes(
                back, "0", Camera2Quirks.Output.YUV,
                new Size[] {new Size(3840, 2160), new Size(1920, 1080)})));
        phone("samsung", "samsung", "SM-E145F", "a05s");
        assertEquals("the Galaxy F14, which shares its device name", 2,
                Camera2Quirks.outputSizes(back, "0", Camera2Quirks.Output.YUV,
                        new Size[] {new Size(3840, 2160), new Size(1920, 1080)}).length);
        phone("HMD Global", "Nokia", "Nokia 7 plus", "B2N_sprout");
        assertEquals(Arrays.asList(new Size(1920, 1080)), Arrays.asList(Camera2Quirks.outputSizes(
                back, "0", Camera2Quirks.Output.YUV,
                new Size[] {new Size(4032, 3024), new Size(1920, 1080)})));
        phone("samsung", "samsung", "SM-F936B", "q4q");
        assertEquals(Arrays.asList(new Size(640, 480)), Arrays.asList(Camera2Quirks.outputSizes(
                front(), "1", Camera2Quirks.Output.YUV,
                new Size[] {new Size(1920, 1080), new Size(1280, 720), new Size(640, 480)})));
    }

    @Test
    public void aMotoE5PlayGetsBackTheSizesItLeavesOut() {
        phone("motorola", "motorola", "moto e5 play");
        Size[] sizes = {new Size(1920, 1080), new Size(1280, 720), new Size(640, 480)};
        List<Size> preview = Arrays.asList(
                Camera2Quirks.outputSizes(back, "0", Camera2Quirks.Output.PRIVATE, sizes));
        assertTrue(preview.containsAll(Arrays.asList(new Size(1440, 1080), new Size(960, 720))));
        assertSame("a JPEG", sizes,
                Camera2Quirks.outputSizes(back, "0", Camera2Quirks.Output.JPEG, sizes));
        assertEquals("and records at them in place of its profiles' sizes",
                Arrays.asList(new Size(640, 480), new Size(1440, 1080), new Size(960, 720)),
                Arrays.asList(Camera2Quirks.recordingSizes(back, "0", sizes)));
    }

    @Test
    public void recordingsLeaveOutTheSizesEachPhoneRecordsWrong() throws Exception {
        Size[] sizes = {new Size(3840, 2160), new Size(1920, 1080), new Size(1280, 720),
                new Size(640, 480)};
        phone("samsung", "samsung", "SM-J530F");
        assertEquals("the Galaxy J5 (2017) at 1080p", Arrays.asList(new Size(3840, 2160),
                new Size(1280, 720), new Size(640, 480)),
                Arrays.asList(Camera2Quirks.recordingSizes(back, "0", sizes)));
        phone("samsung", "samsung", "SM-J400G");
        assertEquals("the Galaxy J4 at 4K too", Arrays.asList(new Size(1280, 720),
                new Size(640, 480)), Arrays.asList(Camera2Quirks.recordingSizes(back, "0", sizes)));
        phone("HUAWEI", "HUAWEI", "HMA-L29");
        assertEquals("the Mate 20 at 4K", 3, Camera2Quirks.recordingSizes(back, "0", sizes).length);
        phone("vivo", "vivo", "vivo 1820");
        assertEquals("the Vivo Y91i at 720p and 1080p", Arrays.asList(new Size(3840, 2160),
                new Size(640, 480)), Arrays.asList(Camera2Quirks.recordingSizes(back, "0", sizes)));
        phone("HUAWEI", "HUAWEI", "JNY-LX1");
        assertEquals("the P40 Lite's front camera", 2,
                Camera2Quirks.recordingSizes(front(), "1", sizes).length);
        assertSame("and not its back camera", sizes,
                Camera2Quirks.recordingSizes(back, "0", sizes));
        phone("OPPO", "OPPO", "PHT110");
        assertEquals("the Oppo PHT110's back camera at 4K", 3,
                Camera2Quirks.recordingSizes(back, "0", sizes).length);
        assertSame("and not its front camera", sizes,
                Camera2Quirks.recordingSizes(front(), "1", sizes));
    }

    @Test
    @Config(sdk = 26)
    public void aGalaxyJ7PrimeRecords1080pBeforeApi27() {
        phone("samsung", "samsung", "SM-G610M", "on7xelte");
        Size[] sizes = {new Size(1920, 1080), new Size(1280, 720)};
        assertEquals(2, Camera2Quirks.recordingSizes(back, "0", sizes).length);
    }

    @Test
    @Config(sdk = 26)
    public void theCroppingPhonesTakeTheSizesCameraXTested() {
        phone("samsung", "samsung", "SM-J710MN");
        assertEquals(new Size(1920, 1080),
                Camera2Quirks.verifiedSize(back, Camera2Quirks.Output.PRIVATE));
        assertEquals(new Size(1280, 720),
                Camera2Quirks.verifiedSize(back, Camera2Quirks.Output.YUV));
        assertEquals(new Size(3264, 1836),
                Camera2Quirks.verifiedSize(back, Camera2Quirks.Output.JPEG));
    }

    @Test
    public void theCroppingPhonesWithAnApiBoundTakeTheirOwnSizesAfterIt() {
        phone("samsung", "samsung", "SM-J710MN");
        assertNull(Camera2Quirks.verifiedSize(back, Camera2Quirks.Output.PRIVATE));
        phone("samsung", "samsung", "SM-T580");
        assertEquals("one without a bound", new Size(1920, 1080),
                Camera2Quirks.verifiedSize(back, Camera2Quirks.Output.PRIVATE));
    }

    @Test
    public void rawIsBrokenOnTheOppoA5sBackCameraAndBesideAJpegOnTheReno10Pro()
            throws Exception {
        phone("OPPO", "OPPO", "CPH1931");
        assertTrue(Camera2Quirks.RAW_IS_BROKEN.matches(back));
        assertFalse("not its front camera", Camera2Quirks.RAW_IS_BROKEN.matches(front()));
        phone("OPPO", "OPPO", "CPH2525", "OP56DBL1");
        assertTrue(Camera2Quirks.RAW_BESIDE_JPEG_FAILS.matches(back));
        assertFalse(Camera2Quirks.RAW_IS_BROKEN.matches(back));
        phone("OPPO", "OPPO", "CPH2531");
        assertFalse("the Reno10", Camera2Quirks.RAW_BESIDE_JPEG_FAILS.matches(back));
    }

    @Test
    public void anUnlistedPhonesJpegIsSavedAsTheCameraWroteIt() {
        byte[] padded = padded(1000);
        assertSame(padded, Camera2Quirks.repairJpeg(padded));
        byte[] stray = withStrayBytes();
        assertSame(stray, Camera2Quirks.repairJpeg(stray));
    }

    @Test
    public void aGalaxyA52sPaddedJpegIsTrimmedAfterItsEnd() {
        phone("samsung", "samsung", "SM-A525F");
        assertArrayEquals(JPEG, Camera2Quirks.repairJpeg(padded(1000)));
        phone("vivo", "vivo", "V2045");
        assertArrayEquals("the Vivo X60", JPEG, Camera2Quirks.repairJpeg(padded(1000)));
        byte[] unended = Arrays.copyOf(JPEG, JPEG.length - 2);
        assertSame("one with no end marker is left as it is", unended,
                Camera2Quirks.repairJpeg(unended));
    }

    @Test
    public void anotherSamsungsJpegIsTrimmedOnlyPast10Megabytes() {
        phone("samsung", "samsung", "SM-S911B");
        byte[] small = padded(1000);
        assertSame(small, Camera2Quirks.repairJpeg(small));
        assertArrayEquals(JPEG, Camera2Quirks.repairJpeg(padded(10_000_000)));
        phone("vivo", "vivo", "V2219");
        byte[] large = padded(10_000_000);
        assertSame("nor another Vivo's", large, Camera2Quirks.repairJpeg(large));
    }

    @Test
    public void aGalaxyA24sJpegLosesTheBytesBeforeItsRealStart() {
        phone("samsung", "samsung", "SM-A245F", "a24");
        assertArrayEquals(JPEG, Camera2Quirks.repairJpeg(withStrayBytes()));
        byte[] clean = JPEG.clone();
        assertSame("one whose segments lead to its image is left alone", clean,
                Camera2Quirks.repairJpeg(clean));
        phone("samsung", "samsung", "SM-G973F", "beyond1");
        byte[] stray = withStrayBytes();
        assertSame("the Galaxy S10, which CameraX doesn't name", stray,
                Camera2Quirks.repairJpeg(stray));
    }

    /** A JPEG: its start, a quantisation table segment, its scan, image data and its end. */
    private static final byte[] JPEG = {
            (byte) 0xFF, (byte) 0xD8,
            (byte) 0xFF, (byte) 0xDB, 0x00, 0x04, 0x01, 0x02,
            (byte) 0xFF, (byte) 0xDA, 0x00, 0x04, 0x03, 0x04,
            0x12, 0x34, (byte) 0xFF, 0x00, 0x56,
            (byte) 0xFF, (byte) 0xD9};

    /** {@link #JPEG} followed by this many zeros, as a padding camera writes it. */
    private static byte[] padded(int zeros) {
        return Arrays.copyOf(JPEG, JPEG.length + zeros);
    }

    /** {@link #JPEG} behind a start marker and bytes that aren't a segment, as an A24 writes it. */
    private static byte[] withStrayBytes() {
        byte[] stray = {(byte) 0xFF, (byte) 0xD8, 0x00, 0x11, 0x22, 0x33};
        byte[] jpeg = Arrays.copyOf(stray, stray.length + JPEG.length);
        System.arraycopy(JPEG, 0, jpeg, stray.length, JPEG.length);
        return jpeg;
    }

    @Test
    public void aNewSessionNeedsTheCameraReopenedOnThePhonesCameraXNames() {
        Camera2Quirks quirk = Camera2Quirks.NEW_SESSION_NEEDS_REOPEN;
        phone("samsung", "samsung", "SM-J730F", "j7y17lte", "samsungexynos7870");
        assertTrue("an Exynos 7870 Samsung", quirk.matches(back));
        phone("samsung", "samsung", "SM-J260F", "j2corelte", "generic");
        ShadowBuild.setBoard("universal7570");
        assertTrue("an Exynos 7570 one, by its board", quirk.matches(back));
        ShadowBuild.setBoard("generic");
        phone("samsung", "samsung", "SM-G960U", "starqlteue", "qcom");
        assertTrue("the Snapdragon Galaxy S9", quirk.matches(back));
        phone("samsung", "samsung", "SM-G965U1", "generic", "qcom");
        assertTrue("the Snapdragon S9+, by its model", quirk.matches(back));
        phone("Sony", "Sony", "XQ-DQ72", "XQ-DQ72");
        assertTrue("the Xperia 1 V", quirk.matches(back));
        phone("Sony", "docomo", "SO-51D", "SO-51D");
        assertTrue("its carrier model", quirk.matches(back));
        assertTrue("on any camera", Camera2Quirks.reopensForNewSession(null, false));
    }

    @Test
    public void aNewSessionKeepsTheCameraOpenOnThePhonesBesideThem() {
        Camera2Quirks quirk = Camera2Quirks.NEW_SESSION_NEEDS_REOPEN;
        phone("samsung", "samsung", "SM-G960F", "starlte", "samsungexynos9810");
        assertFalse("the Exynos Galaxy S9", quirk.matches(back));
        phone("Google", "google", "Pixel 6", "oriole", "oriole");
        assertFalse("the Pixel 6", quirk.matches(back));
        assertFalse(Camera2Quirks.reopensForNewSession(back, true));
    }

    @Test
    @Config(sdk = 34)
    public void aPhotoModeSwitchNeedsTheCameraReopenedOnASamsungToApi34() {
        phone("samsung", "samsung", "SM-S928B", "e3q");
        assertTrue(Camera2Quirks.PHOTO_MODE_SWITCH_NEEDS_REOPEN.matches(back));
        assertTrue(Camera2Quirks.reopensForNewSession(back, true));
        assertFalse("not for a session without one",
                Camera2Quirks.reopensForNewSession(back, false));
        phone("Xiaomi", "Xiaomi", "23116PN5BC", "houji");
        assertTrue("the Xiaomi 14", Camera2Quirks.reopensForNewSession(back, true));
        phone("Xiaomi", "Xiaomi", "24030PN60G", "aurora");
        assertTrue("the Xiaomi 14 Ultra", Camera2Quirks.reopensForNewSession(back, true));
    }

    @Test
    public void aPhotoModeSwitchKeepsTheCameraOpenOnASamsungFromApi35() {
        phone("samsung", "samsung", "SM-S938B", "pa3q");
        assertFalse(Camera2Quirks.reopensForNewSession(back, true));
    }

    @Test
    @Config(sdk = 29)
    public void aLegacyCameraIsReopenedForANewSessionUpToApi32() throws Exception {
        assertFalse("not at the FULL level", Camera2Quirks.reopensForNewSession(back, false));
        legacy(FakeCamera2.BACK_ID);
        assertTrue(Camera2Quirks.LEGACY_NEW_SESSION_NEEDS_REOPEN.matches(back));
        phone("motorola", "motorola", "moto e20");
        assertTrue("the Moto E20's front camera",
                Camera2Quirks.LEGACY_NEW_SESSION_NEEDS_REOPEN.matches(front()));
    }

    @Test
    @Config(sdk = 33)
    public void aLegacyCameraKeepsItsCameraOpenFromApi33() throws Exception {
        legacy(FakeCamera2.BACK_ID);
        assertFalse(Camera2Quirks.LEGACY_NEW_SESSION_NEEDS_REOPEN.matches(back));
        phone("motorola", "motorola", "moto e20");
        assertTrue("the Moto E20's front camera on any API",
                Camera2Quirks.LEGACY_NEW_SESSION_NEEDS_REOPEN.matches(front()));
        FakeCamera2.setCharacteristic(RuntimeEnvironment.getApplication(), FakeCamera2.BACK_ID,
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL,
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL);
        assertFalse("and not its back camera",
                Camera2Quirks.LEGACY_NEW_SESSION_NEEDS_REOPEN.matches(back));
    }

    @Test
    public void aPixelWhoseBuildDoesNotReportTheFixHasNoUltraHdr() {
        phone("Google", "google", "Pixel 9", "tokay");
        ShadowBuild.setFingerprint(
                "google/tokay/tokay:17/CP1A.260405.005/1234567:user/release-keys");
        assertTrue(Camera2Quirks.ULTRA_HDR_TONE_WRONG.matches(back));
    }

    @Test
    public void aPixelBuildListedAsFixedKeepsUltraHdr() {
        phone("Google", "google", "Pixel 9", "tokay");
        ShadowBuild.setFingerprint(
                "google/tokay/tokay:16/BP3A.250905.014/13873947:user/release-keys");
        assertFalse(Camera2Quirks.ULTRA_HDR_TONE_WRONG.matches(back));
    }

    @Test
    public void aPixelWhoseSystemReportsTheFixKeepsUltraHdr() {
        phone("Google", "google", "Pixel 6 Pro", "raven");
        ShadowBuild.setFingerprint(
                "google/raven/raven:17/CP1A.260405.005/1234567:user/release-keys");
        // The platform's answer: alias 5, bit 5 of the first long.
        ShadowSystemProperties.override("ro.build.backported_fixes.alias_bitset.long_list", "32");
        assertFalse(Camera2Quirks.ULTRA_HDR_TONE_WRONG.matches(back));
        ShadowSystemProperties.override("ro.build.backported_fixes.alias_bitset.long_list", "16");
        assertTrue("another alias's fix isn't this one",
                Camera2Quirks.ULTRA_HDR_TONE_WRONG.matches(back));
    }

    @Test
    @Config(sdk = 33)
    public void aPixelBeforeApi34KeepsUltraHdr() {
        phone("Google", "google", "Pixel 7", "panther");
        assertFalse(Camera2Quirks.ULTRA_HDR_TONE_WRONG.matches(back));
    }

    @Test
    public void anotherMakersPhoneKeepsUltraHdr() {
        phone("samsung", "samsung", "SM-S938B", "pa3q");
        assertFalse(Camera2Quirks.ULTRA_HDR_TONE_WRONG.matches(back));
        phone("Google", "Google", "Pixel 9", "tokay");
        assertFalse("a brand that isn't exactly google, as core-backported-fixes asks",
                Camera2Quirks.ULTRA_HDR_TONE_WRONG.matches(back));
    }

    /** Has a camera report the LEGACY hardware level. */
    private static void legacy(String cameraId) {
        FakeCamera2.setCharacteristic(RuntimeEnvironment.getApplication(), cameraId,
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL,
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY);
    }

    /** The front camera's characteristics. */
    private static CameraCharacteristics front() throws Exception {
        return RuntimeEnvironment.getApplication().getSystemService(CameraManager.class)
                .getCameraCharacteristics(FakeCamera2.FRONT_ID);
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
