package com.xlythe.view.camera.v2;

import android.hardware.camera2.CameraCharacteristics;
import android.os.Build;
import android.util.Range;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

/**
 * The workarounds our Camera2 backend applies on particular phones, ported from the device quirks
 * CameraX 1.7.0 ships.
 *
 * <p>Each one names the phones, and where it matters the cameras, it applies to, matched on
 * {@link Build} and the camera's characteristics the way CameraX matches them. The code it changes
 * asks it at the one place that code acts, so a phone none of them names runs exactly what it ran
 * before.</p>
 *
 * <p>Build is read each time a quirk is asked rather than once, so that a test can set it.</p>
 */
@RequiresApi(21)
enum Camera2Quirks {
    /**
     * Reading {@link CameraCharacteristics#CONTROL_ZOOM_RATIO_RANGE} throws an AssertionError,
     * which nothing that calls {@link CameraCharacteristics#get} expects.
     *
     * <p>CameraX's ControlZoomRatioRangeAssertionErrorQuirk (b/231701345): the JioPhone Next, the
     * Galaxy A02s and the Vivo V2039. CameraX catches the error on every phone, as we do, since a
     * phone that throws it would otherwise crash as its camera opens. This only says whether the
     * phone is known to.</p>
     */
    ZOOM_RATIO_RANGE_THROWS {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return (isFrom("Jio") && modelStartsWith("LS1542QW"))
                    || (isFrom("Samsung")
                            && (modelStartsWith("SM-A025") || modelIs("SM-S124DL")))
                    || (isFrom("Vivo") && modelIs("VIVO 2039"));
        }
    },

    /**
     * Aborting a session's captures as it is replaced crashes the camera's HAL.
     *
     * <p>CameraX's DisableAbortCapturesOnStopQuirk (b/356792947, b/431912245): every Tecno, the
     * Galaxy Note10+ (d2q) and the Poco X3 Pro. A session is closed there without aborting its
     * captures, which only means the next one waits for them to finish.</p>
     */
    ABORT_CAPTURES_CRASHES {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return isFrom("Tecno") || isFrom("Tecno-mobile")
                    || (isFrom("Samsung") && deviceIs("d2q"))
                    || (isFrom("Poco") && modelIs("M2102J20SG"));
        }
    },

    /**
     * A picture taken while recording never arrives, or the camera errors taking it.
     *
     * <p>CameraX's ImageCaptureFailedWhenVideoCaptureIsBoundQuirk (b/239369953, b/331754902,
     * b/338869048, b/339555742, b/336925549, b/380802479): the Blu Studio X10, the Itel W6004,
     * the Vivo 1805, the Positivo Twist 2 Pro, the Pixel 4 XL on API 29, the Moto E13, the Galaxy
     * Tab A8, the Galaxy A53 and every phone on a UniSoc chip. CameraX gives the preview and the
     * recording one stream there, so that the still has room. We record without a still instead,
     * as we do on LEGACY hardware, so that a snapshot is refused up front rather than lost. (On
     * the first four CameraX also sends the preview's capture intent, which only matters to the
     * still we leave out.)</p>
     */
    STILL_FAILS_BESIDE_RECORDING {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return (isFrom("Blu") && modelIs("studio x10"))
                    || (isFrom("Itel") && modelIs("itel w6004"))
                    || (isFrom("Vivo") && modelIs("vivo 1805"))
                    || (isFrom("Positivo") && modelIs("twist 2 pro"))
                    || (modelIs("pixel 4 xl") && Build.VERSION.SDK_INT == 29)
                    || (isFrom("Motorola") && modelIs("moto e13"))
                    || (isFrom("Samsung") && (deviceIs("gta8") || deviceIs("gta8wifi")))
                    || (isFrom("Samsung") && modelStartsWith("SM-A536"))
                    || isUniSoc();
        }
    },

    /**
     * A picture taken while the front camera records never arrives.
     *
     * <p>CameraX's ImageCaptureFailedForSpecificCombinationQuirk (b/359062845, b/259335612): the
     * OnePlus 12 and the Pixel 4a, 4a (5G), 5 and 5a, with a preview, a recording and a still on
     * camera 1, which on each of them is the front camera. We record there without a still.</p>
     */
    STILL_FAILS_BESIDE_FRONT_RECORDING {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            boolean phone = (brandIs("oneplus") && modelIs("cph2583"))
                    || (brandIs("google") && (modelIs("pixel 4a") || modelIs("pixel 4a (5g)")
                            || modelIs("pixel 5") || modelIs("pixel 5a")));
            return phone && isFront(characteristics);
        }
    },

    /**
     * Beside a stream on the record template, the camera sends any other stream only its first
     * few frames, so the preview freezes.
     *
     * <p>CameraX's AbnormalStreamWhenImageAnalysisBindWithTemplateRecordQuirk (b/395822788,
     * b/409478042): the Galaxy F55 and M55, which share the device name m55xq. A recording's
     * requests carry the preview's capture intent there.</p>
     */
    RECORD_TEMPLATE_STALLS_OTHER_STREAMS {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return isFrom("Samsung") && deviceIs("m55xq");
        }
    },

    /**
     * The preview lags behind while recording.
     *
     * <p>CameraX's PreviewDelayWhenVideoCaptureIsBoundQuirk (b/223643510): every Huawei, since
     * CameraX found too many models with it to list. A recording's requests carry the preview's
     * capture intent there.</p>
     */
    PREVIEW_LAGS_WHILE_RECORDING {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return isFrom("Huawei");
        }
    },

    /**
     * The preview stretches while recording.
     *
     * <p>CameraX's PreviewStretchWhenVideoCaptureIsBoundQuirk (b/227469801, b/274738266): the
     * Huawei P8 Lite, the Galaxy J3, J5, J7 and J1 Ace Neo, and the Oppo A37F. A recording's
     * requests carry the preview's capture intent there.</p>
     */
    PREVIEW_STRETCHES_WHILE_RECORDING {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return (isFrom("Huawei") && modelIs("HUAWEI ALE-L04"))
                    || (isFrom("Samsung") && (modelIs("sm-j320f") || modelIs("sm-j510fn")
                            || modelIs("sm-j700f") || modelIs("sm-j111f")))
                    || (isFrom("Oppo") && modelIs("A37F"));
        }
    },

    /**
     * Recordings on the front camera show obvious temporal noise under the record template.
     *
     * <p>CameraX's TemporalNoiseQuirk (b/316560705): the Pixel 8's front camera. A recording's
     * requests carry the preview's capture intent there.</p>
     */
    FRONT_RECORDING_IS_NOISY {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return modelIs("Pixel 8") && isFront(characteristics);
        }
    },

    /**
     * The record template underexposes the preview beside it.
     *
     * <p>CameraX's PreviewUnderExposureQuirk (b/359425774): every TCL, on every camera, since
     * the model first reported was one of many. A recording's requests are built from the
     * preview's template there, which carries the preview's capture intent too.</p>
     */
    RECORD_TEMPLATE_UNDEREXPOSES {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return brandIs("TCL");
        }
    },

    /**
     * Auto flash crashes the camera once the picture is taken.
     *
     * <p>CameraX's CrashWhenTakingPhotoWithAutoFlashAEModeQuirk (b/157535165, b/161730578,
     * b/194046401): the Galaxy A3 (2015), the Galaxy J5 (2016) and the Alcatel 1X. Auto flash is
     * plain auto-exposure there, which never fires the flash.</p>
     */
    AUTO_FLASH_CRASHES {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return modelIsAnyOf("SM-A3000", "SM-A3009", "SM-A300F", "SM-A300FU", "SM-A300G",
                    "SM-A300H", "SM-A300M", "SM-A300X", "SM-A300XU", "SM-A300XZ", "SM-A300Y",
                    "SM-A300YZ", "SM-J510FN", "5059X");
        }
    },

    /**
     * A picture taken with auto flash fails on the front camera.
     *
     * <p>CameraX's ImageCaptureFailWithAutoFlashQuirk (b/228800360, b/443619467): the Galaxy J7's
     * front camera. Auto flash is plain auto-exposure there.</p>
     */
    AUTO_FLASH_FAILS_ON_FRONT {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return modelIsAnyOf("sm-j700f", "sm-j710f", "sm-j700m") && isFront(characteristics);
        }
    },

    /**
     * A picture that fires the flash in the dark never completes while the preview repeats.
     *
     * <p>CameraX's StillCaptureFlashStopRepeatingQuirk (b/172036589): the Galaxy A71 5G. The
     * preview stops for the picture there, and starts again once it is taken.</p>
     */
    FLASH_STILL_NEEDS_PREVIEW_STOPPED {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return isFrom("Samsung") && modelStartsWith("SM-A716");
        }
    },

    /**
     * Auto flash takes over a second to fire, and its pictures come out blurred, dark or
     * overexposed.
     *
     * <p>CameraX's FlashTooSlowQuirk (b/211474332, b/286190938, b/280221967, b/296814664,
     * b/296816175): the Pixel 3a and 3a XL, every Pixel 4 and 5, the Galaxy A3 (2017), the Moto
     * G20, the Itel A48 and the Realme C11 (2021), on the back camera. The torch lights the
     * picture there instead.</p>
     */
    FLASH_TOO_SLOW {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return modelStartsWithAnyOf("PIXEL 3A", "PIXEL 4", "PIXEL 5", "SM-A320",
                    "MOTO G(20)", "ITEL L6006", "RMX3231") && isBack(characteristics);
        }
    },

    /**
     * The camera stops responding when it fires the flash for a picture in the dark.
     *
     * <p>CameraX's CameraNoResponseWhenEnablingFlashQuirk (b/193336562, b/194046401): every
     * Galaxy Note 5, the Galaxy J5 (2016) and the Vivo 1610, on the back camera. The torch lights
     * the picture there instead.</p>
     */
    FLASH_HANGS_THE_CAMERA {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return modelIsAnyOf("SM-N9200", "SM-N9208", "SAMSUNG-SM-N920A", "SM-N920C",
                    "SM-N920F", "SM-N920G", "SM-N920I", "SM-N920K", "SM-N920L", "SM-N920P",
                    "SM-N920R4", "SM-N920R6", "SM-N920R7", "SM-N920S", "SM-N920T", "SM-N920V",
                    "SM-N920W8", "SM-N920X", "SM-J510FN", "VIVO 1610")
                    && isBack(characteristics);
        }
    },

    /**
     * Pictures the flash fires for come out washed out.
     *
     * <p>CameraX's ImageCaptureWashedOutImageQuirk (b/176399765, b/181966663): the Galaxy S7 and
     * S7 edge, on the back camera. The torch lights the picture there instead.</p>
     */
    FLASH_WASHES_OUT {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return modelIsAnyOf("SM-G9300", "SM-G930R", "SM-G930A", "SM-G930V", "SM-G930T",
                    "SM-G930U", "SM-G930P", "SM-SC02H", "SM-SCV33", "SM-G9350", "SM-G935R",
                    "SM-G935A", "SM-G935V", "SM-G935T", "SM-G935U", "SM-G935P")
                    && isBack(characteristics);
        }
    },

    /**
     * Pictures the flash fires for come out underexposed, from the second one on.
     *
     * <p>CameraX's ImageCaptureWithFlashUnderexposureQuirk (b/228800282): the Galaxy A2 Core, J5
     * (2017), J6, J7 Neo, J7 Prime and J7 (2016), on the back camera. The torch lights the
     * picture there instead.</p>
     */
    FLASH_UNDEREXPOSES {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return modelIsAnyOf("sm-a260f", "sm-j530f", "sm-j600g", "sm-j701f", "sm-g610f",
                    "sm-j710mn") && isBack(characteristics);
        }
    },

    /**
     * The flash never fires.
     *
     * <p>CameraX's ImageCaptureFlashNotFireQuirk (b/228800360, b/443619467): the Itel W6004 and
     * the Galaxy J7 (SM-J700M), and the front camera of the Galaxy J7 (SM-J700F, SM-J710F). The
     * torch lights the picture there instead.</p>
     */
    FLASH_DOES_NOT_FIRE {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return modelIsAnyOf("itel w6004", "sm-j700m")
                    || (modelIsAnyOf("sm-j700f", "sm-j710f") && isFront(characteristics));
        }
    },

    /**
     * Pictures the flash fires for come out underexposed through the ultra-wide lens.
     *
     * <p>CameraX's UltraWideFlashCaptureUnderexposureQuirk (b/444590340): the Galaxy S24, on the
     * back camera. The torch lights the picture there instead, but only while the ultra-wide is
     * the lens in use, which the camera's results say; and unlike the older quirks, auto-exposure
     * still meters for the picture, with the torch lit.</p>
     */
    ULTRA_WIDE_FLASH_UNDEREXPOSES {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return modelStartsWith("sm-s921") && isBack(characteristics);
        }
    },

    /**
     * A still sent the moment the preview starts fails, or breaks the preview's request.
     *
     * <p>CameraX's QuickSuccessiveImageCaptureFailsRepeatingRequestQuirk (b/356792665): every
     * Samsung camera at the LEGACY hardware level. A picture there waits for the preview's first
     * frame.</p>
     */
    STILL_FAILS_BEFORE_THE_FIRST_FRAME {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return isFrom("Samsung") && isLegacy(characteristics);
        }
    },

    /**
     * A still sent too soon after the preview starts fails early.
     *
     * <p>camera2-pipe's Camera2Quirks.getRepeatingRequestFrameCountForCapture (b/287020251,
     * b/289284907): the Pixel 6, 6 Pro, 6a, 7, 7 Pro and 7a, before API 34. A picture there waits
     * for the preview's first ten frames, as CameraX makes it wait.</p>
     */
    STILL_FAILS_BEFORE_TEN_FRAMES {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return "Google".equalsIgnoreCase(Build.MANUFACTURER)
                    && Build.VERSION.SDK_INT < 34
                    && (deviceIs("oriole") || deviceIs("raven") || deviceIs("bluejay")
                            || deviceIs("panther") || deviceIs("cheetah") || deviceIs("lynx"));
        }
    },

    /**
     * The camera's own frame rate range holds it at 30 frames a second, which underexposes in
     * low light.
     *
     * <p>CameraX's AeFpsRangeLegacyQuirk (b/167425305): every camera at the LEGACY hardware level.
     * Its repeating requests ask for the range that tops out at 30 and reaches lowest, so that
     * exposure can lengthen in the dark, where nothing else asks for one.</p>
     */
    FRAME_RATE_UNDEREXPOSES {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return isLegacy(characteristics);
        }
    },

    /**
     * The front camera mirrors the region autofocus is asked to focus on, so it focuses on the
     * opposite side of the picture.
     *
     * <p>CameraX's AfRegionFlipHorizontallyQuirk (b/210548792): every Samsung front camera before
     * API 33, where Samsung fixed it. The focus region is mirrored there before it is asked for;
     * the exposure region, which isn't flipped, is left alone.</p>
     */
    FRONT_FOCUS_REGION_MIRRORED {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return isFrom("Samsung") && Build.VERSION.SDK_INT < 33 && isFront(characteristics);
        }
    };

    /**
     * Whether this workaround applies to this phone and, for one that depends on the camera, to
     * the camera these characteristics describe.
     *
     * @param characteristics the camera's characteristics, or null when they cannot be read, in
     *     which case a quirk that depends on the camera does not apply
     */
    @AnyThread
    abstract boolean matches(@Nullable CameraCharacteristics characteristics);

    /**
     * Whether a recording's requests carry the preview's capture intent, rather than the record
     * template's own, on this phone and camera. A TCL's are built from the preview's template,
     * so they carry its intent too.
     */
    @AnyThread
    static boolean recordsWithPreviewIntent(@Nullable CameraCharacteristics characteristics) {
        return RECORD_TEMPLATE_UNDEREXPOSES.matches(characteristics)
                || RECORD_TEMPLATE_STALLS_OTHER_STREAMS.matches(characteristics)
                || PREVIEW_LAGS_WHILE_RECORDING.matches(characteristics)
                || PREVIEW_STRETCHES_WHILE_RECORDING.matches(characteristics)
                || FRONT_RECORDING_IS_NOISY.matches(characteristics);
    }

    /**
     * How many of the preview's frames a picture waits for on this phone and camera, since a
     * still sent sooner fails there; 0 where it waits for none.
     */
    @AnyThread
    static int repeatingFramesBeforeStill(@Nullable CameraCharacteristics characteristics) {
        if (STILL_FAILS_BEFORE_TEN_FRAMES.matches(characteristics)) {
            return 10;
        }
        return STILL_FAILS_BEFORE_THE_FIRST_FRAME.matches(characteristics) ? 1 : 0;
    }

    /**
     * The frame rate range a repeating request asks for on this camera, where nothing else asks
     * for one, or null to leave it to the camera.
     *
     * <p>On a LEGACY camera, the range that tops out at 30 and reaches lowest, as CameraX picks
     * it. Android 5.0 and 5.1 publish these ranges multiplied by 1000, which this undoes.</p>
     */
    @AnyThread
    @Nullable
    static Range<Integer> aeTargetFpsRange(@Nullable CameraCharacteristics characteristics) {
        if (characteristics == null || !FRAME_RATE_UNDEREXPOSES.matches(characteristics)) {
            return null;
        }
        Range<Integer>[] ranges =
                characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null) {
            return null;
        }
        Range<Integer> picked = null;
        for (Range<Integer> range : ranges) {
            int lower = range.getLower() >= 1000 ? range.getLower() / 1000 : range.getLower();
            int upper = range.getUpper() >= 1000 ? range.getUpper() / 1000 : range.getUpper();
            if (upper == 30 && (picked == null || lower < picked.getLower())) {
                picked = new Range<>(lower, upper);
            }
        }
        return picked;
    }

    /**
     * Whether auto flash is plain auto-exposure on this phone and camera, since the flash firing
     * on its own breaks the picture.
     */
    @AnyThread
    static boolean disablesAutoFlash(@Nullable CameraCharacteristics characteristics) {
        return AUTO_FLASH_CRASHES.matches(characteristics)
                || AUTO_FLASH_FAILS_ON_FRONT.matches(characteristics);
    }

    /**
     * Whether the torch lights a flash picture on this phone and camera instead of the flash,
     * without auto-exposure metering for it first.
     *
     * <p>CameraX turns metering off for these older quirks because it was never tested on their
     * phones. The ultra-wide quirk, which keeps it, is asked separately, since it depends on the
     * lens in use as well.</p>
     */
    @AnyThread
    static boolean usesTorchAsFlash(@Nullable CameraCharacteristics characteristics) {
        return FLASH_TOO_SLOW.matches(characteristics)
                || FLASH_HANGS_THE_CAMERA.matches(characteristics)
                || FLASH_WASHES_OUT.matches(characteristics)
                || FLASH_UNDEREXPOSES.matches(characteristics)
                || FLASH_DOES_NOT_FIRE.matches(characteristics);
    }

    /**
     * Whether the phone comes from a maker, by its manufacturer or its brand, as CameraX's Device
     * asks: a phone sold under a sub-brand, such as a Poco made by Xiaomi, names one in each.
     */
    @AnyThread
    private static boolean isFrom(@NonNull String maker) {
        return maker.equalsIgnoreCase(Build.MANUFACTURER) || maker.equalsIgnoreCase(Build.BRAND);
    }

    /**
     * Whether the phone's brand is this one, ignoring case. CameraX asks the brand alone, rather
     * than the maker as well, for a few quirks.
     */
    @AnyThread
    private static boolean brandIs(@NonNull String brand) {
        return brand.equalsIgnoreCase(Build.BRAND);
    }

    /** Whether the phone's model is this one, ignoring case. */
    @AnyThread
    private static boolean modelIs(@NonNull String model) {
        return model.equalsIgnoreCase(Build.MODEL);
    }

    /** Whether the phone's model is any of these, ignoring case. */
    @AnyThread
    private static boolean modelIsAnyOf(@NonNull String... models) {
        for (String model : models) {
            if (modelIs(model)) {
                return true;
            }
        }
        return false;
    }

    /** Whether the phone's model starts with any of these, ignoring case. */
    @AnyThread
    private static boolean modelStartsWithAnyOf(@NonNull String... prefixes) {
        for (String prefix : prefixes) {
            if (modelStartsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the phone's model starts with this, ignoring case, which is how a model is matched
     * across its regional variants.
     */
    @AnyThread
    private static boolean modelStartsWith(@NonNull String prefix) {
        String model = Build.MODEL;
        return model != null && model.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    /** Whether the phone's device name, the code name of its design, is this one, ignoring case. */
    @AnyThread
    private static boolean deviceIs(@NonNull String device) {
        return device.equalsIgnoreCase(Build.DEVICE);
    }

    /**
     * Whether the phone runs on a UniSoc (formerly Spreadtrum) chip. Nothing says so directly, so
     * this asks what CameraX's Device asks: the chip's maker from API 31, and otherwise the
     * hardware name.
     */
    @AnyThread
    private static boolean isUniSoc() {
        return (Build.VERSION.SDK_INT >= 31
                        && "Spreadtrum".equalsIgnoreCase(Build.SOC_MANUFACTURER))
                || hardwareStartsWith("ums")
                || (isFrom("Itel") && hardwareStartsWith("sp"));
    }

    /** Whether the phone's hardware name starts with this, ignoring case. */
    @AnyThread
    private static boolean hardwareStartsWith(@NonNull String prefix) {
        String hardware = Build.HARDWARE;
        return hardware != null && hardware.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    /** Whether these characteristics describe a camera at the LEGACY hardware level. */
    @AnyThread
    private static boolean isLegacy(@Nullable CameraCharacteristics characteristics) {
        if (characteristics == null) {
            return false;
        }
        Integer level = characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        return level != null && level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY;
    }

    /** Whether these characteristics describe a back camera. */
    @AnyThread
    private static boolean isBack(@Nullable CameraCharacteristics characteristics) {
        if (characteristics == null) {
            return false;
        }
        Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
        return facing != null && facing == CameraCharacteristics.LENS_FACING_BACK;
    }

    /** Whether these characteristics describe a front camera. */
    @AnyThread
    private static boolean isFront(@Nullable CameraCharacteristics characteristics) {
        if (characteristics == null) {
            return false;
        }
        Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
        return facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
    }
}
