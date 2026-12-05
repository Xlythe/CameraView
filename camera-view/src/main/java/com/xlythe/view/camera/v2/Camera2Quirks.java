package com.xlythe.view.camera.v2;

import android.hardware.camera2.CameraCharacteristics;
import android.os.Build;
import android.util.Range;
import android.util.Size;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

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
    },

    /**
     * Sizes the camera offers an output that it then gets wrong: a still framed unlike the
     * preview, a preview too bright, stretched or black, or frames distorted.
     *
     * <p>CameraX's ExcludedSupportedSizesQuirk (b/157448499, b/192129158, b/245495234,
     * b/303151423, b/365877975, b/436524501, b/460322307): the OnePlus 6 and 6T, the Huawei P20
     * Lite, the Galaxy J7 Prime and J7 from API 27, the Redmi Note 9 Pro, the Galaxy A05s, the
     * Nokia 7 plus and the Galaxy Z Fold4, each for its own cameras and outputs. Those sizes are
     * left out of what the camera offers.</p>
     */
    SIZES_BREAK_OUTPUTS {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return excludedSizePhone() != null;
        }
    },

    /**
     * Outputs at most sizes come out cropped by a quarter, and stretched or zoomed in.
     *
     * <p>CameraX's ExtraCroppingQuirk (b/190203334): the Galaxy Tab A (2016), J7 (2016) up to API
     * 26, A3 (2017), J5 Prime and J7 Prime (the SM-G610M up to API 26). The sizes CameraX tested
     * there are used instead: 1920x1080 for the preview, a recording or a stream, 1280x720 for
     * frames read on the CPU, and 3264x1836 for a JPEG.</p>
     */
    OUTPUTS_CROPPED_UNLESS_VERIFIED {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            if (!isFrom("Samsung")) {
                return false;
            }
            if (modelIsAnyOf("SM-T580", "SM-A320FL", "SM-G570M", "SM-G610F")) {
                return true;
            }
            return modelIsAnyOf("SM-J710MN", "SM-G610M") && Build.VERSION.SDK_INT <= 26;
        }
    },

    /**
     * Sizes the camera can stream without stretching that it leaves out of what it offers.
     *
     * <p>CameraX's ExtraSupportedOutputSizeQuirk (b/241876294, b/299075294): the Moto E5 Play,
     * whose 1440x1080 and 960x720 are put back for the preview, a recording and a stream.</p>
     */
    SIZES_MISSING {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return isFrom("Motorola") && modelIs("moto e5 play");
        }
    },

    /**
     * Recordings at 1080p, and on the Galaxy J4 at 4K too, come out stretched.
     *
     * <p>CameraX's ExcludeStretchedVideoQualityQuirk (b/202792648, b/245495234, b/303054522): the
     * Galaxy J2, J4, J5 (2017), J6 and J7 Nxt, and the J7 Prime (SM-G610M) and J7 (SM-J710MN) from
     * API 27. Those sizes are left out of what a recording can be.</p>
     */
    RECORDINGS_STRETCH {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return brandIs("Samsung") && (modelIsAnyOf("SM-J260F", "SM-J400G", "SM-J530F",
                    "SM-J600G", "SM-J701F") || (modelIsAnyOf("SM-G610M", "SM-J710MN")
                            && Build.VERSION.SDK_INT >= 27));
        }
    },

    /**
     * The camera produces no frames for a recording at sizes it says it can record.
     *
     * <p>CameraX's ReportedVideoQualityNotSupportedQuirk (b/202080832, b/242526718, b/250807400,
     * b/317935034): 4K on the Huawei Mate 20 and Mate 20 Pro, 720p and 1080p on the Vivo Y91i,
     * 720p and 1080p on the Huawei P40 Lite's front camera, and 4K on the Oppo PHT110's back
     * camera. Those sizes are left out of what a recording can be.</p>
     */
    RECORDINGS_FAIL_AT_SOME_SIZES {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return !unrecordableSizes(characteristics).isEmpty();
        }
    },

    /**
     * Recordings at the sizes the recorder's profiles give come out stretched.
     *
     * <p>CameraX's StretchedVideoResolutionQuirk (b/299075294): the Moto E5 Play, which records
     * 640x480, 960x720 and 1440x1080 in their place. Those profile sizes are left out of what a
     * recording can be, and the sizes the phone leaves out are put back (see
     * {@link #SIZES_MISSING}).</p>
     */
    PROFILE_SIZES_STRETCH {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return brandIs("motorola") && modelIs("moto e5 play");
        }
    },

    /**
     * The back camera says it writes RAW, but its RAW frames come out the wrong size.
     *
     * <p>CameraX's UnsupportedFormatsQuirk (b/532824830): the Oppo A5 (2020), whose back camera
     * then writes no DNG.</p>
     */
    RAW_IS_BROKEN {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return manufacturerIs("OPPO") && (modelIs("CPH1931") || deviceIs("OP4B79L1"))
                    && (characteristics == null || isBack(characteristics));
        }
    },

    /**
     * A session with a full-size RAW and a full-size JPEG fails to configure.
     *
     * <p>CameraX's SimultaneousRawJpegNotSupportedQuirk (b/549577267, b/546416253): the Oppo
     * Reno10 Pro 5G, which then writes a DNG or a JPEG but not both from one picture.</p>
     */
    RAW_BESIDE_JPEG_FAILS {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return deviceIs("op56dbl1") || modelIs("cph2525");
        }
    },

    /**
     * The camera's JPEG carries stray bytes before the image proper, so that its segments don't
     * lead to its image data and nothing can read it, or rewrite its Exif.
     *
     * <p>CameraX's IncorrectJpegMetadataQuirk (b/309005680, b/356428987): the Galaxy A24, S10e and
     * S10+. Where a JPEG's segments don't lead to its image data, everything before its second
     * start-of-image marker is dropped.</p>
     */
    JPEG_HAS_STRAY_BYTES {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return brandIs("Samsung")
                    && (deviceIs("A24") || deviceIs("BEYOND0") || deviceIs("BEYOND2"));
        }
    },

    /**
     * The camera pads its JPEG with zeros after the image, to some 32 MB.
     *
     * <p>CameraX's LargeJpegImageQuirk (b/288828159, b/299069235): every Samsung, and the Vivo
     * S16, X60 and X60 Pro. Whatever follows a JPEG's end-of-image marker is dropped: always on
     * the models CameraX found padding, which are listed in {@link #alwaysTrimsJpeg}, and on any
     * other Samsung once the JPEG is past 10 MB.</p>
     */
    JPEG_IS_PADDED {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return brandIs("Samsung") || alwaysTrimsJpeg();
        }
    },

    /**
     * A new session on an open camera crashes or stalls its HAL.
     *
     * <p>CameraX's CloseCameraDeviceOnCameraGraphCloseQuirk (b/282871038, b/369300443,
     * b/425588561, b/426104225, b/369291594, b/385881561, b/445897456), for the phones it names
     * unconditionally: the Samsungs on an Exynos 7570 or 7870, the Snapdragon Galaxy S9 and S9+,
     * and the Xperia 1 V. The camera is closed and opened again for every new session there.
     * CameraX names Oppo, OnePlus, Realme and Vivo phones too, for the close it defers, which we
     * never do.</p>
     */
    NEW_SESSION_NEEDS_REOPEN {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return (isFrom("Samsung") && (hardwareOrBoardContains("7570")
                    || hardwareOrBoardContains("7870")
                    || deviceStartsWith("starqlte") || deviceStartsWith("star2qlte")
                    || modelStartsWithAnyOf("sm-g960u", "sm-g9600", "sm-g960w", "sm-g965u",
                            "sm-g9650", "sm-g965w")))
                    || (isFrom("Sony") && (deviceStartsWith("XQ-DQ") || deviceStartsWith("SO")
                            || deviceStartsWith("A301SO")));
        }
    },

    /**
     * Switching to or from a photo mode's session on an open camera can black the preview out.
     *
     * <p>CameraX's CloseCameraDeviceOnCameraGraphCloseQuirk again, for the phones it names only
     * with Extensions: Samsung from API 31 to 34, and the Xiaomi 14 and 14 Ultra. The camera is
     * closed and opened again there for a session that runs a photo mode, or follows one.</p>
     */
    PHOTO_MODE_SWITCH_NEEDS_REOPEN {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return (isFrom("Samsung") && Build.VERSION.SDK_INT >= 31
                    && Build.VERSION.SDK_INT <= 34)
                    || (isFrom("Xiaomi") && (deviceIs("aurora") || deviceIs("houji")));
        }
    },

    /**
     * A new session on an open LEGACY camera deadlocks the framework, or crashes it.
     *
     * <p>camera2-pipe's Camera2Quirks.shouldCloseCameraBeforeCreatingCaptureSession (b/237341513,
     * b/359062845, b/342263275, b/379347826): every LEGACY camera up to API 32, and the Moto
     * E20's front camera. The camera is closed and opened again for every new session there,
     * which also keeps a LEGACY camera from configuring one surface into a second session.</p>
     */
    LEGACY_NEW_SESSION_NEEDS_REOPEN {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            return (Build.VERSION.SDK_INT <= 32 && isLegacy(characteristics))
                    || (brandIs("motorola") && modelIs("moto e20") && isFront(characteristics));
        }
    },

    /**
     * Ultra HDR pictures come out with an abnormal colour tone.
     *
     * <p>CameraX's PixelJpegRSupportedQuirk (b/436119518, known issue 398591036): every Google
     * phone from API 34 whose build doesn't report the issue fixed. Ultra HDR reports unsupported
     * there. Whether the build reports it fixed is asked as androidx.core:core-backported-fixes
     * 1.0.0, which CameraX asks, has it: its fingerprint is one of the Pixel 9 and 10 builds that
     * library lists in {@link #ULTRA_HDR_FIXED_FINGERPRINTS}, or the system says so. That library
     * reads the system's answer from a hidden property; we ask the public
     * {@code Build.getBackportedFixStatus} instead, from API 37, so a build of API 36.1, where it
     * arrived, that only says so there keeps Ultra HDR off.</p>
     */
    ULTRA_HDR_TONE_WRONG {
        @Override
        boolean matches(@Nullable CameraCharacteristics characteristics) {
            // As core-backported-fixes asks it: the brand exactly, in lower case.
            return "google".equals(Build.BRAND) && Build.VERSION.SDK_INT >= 34
                    && !isUltraHdrToneFixed();
        }
    };

    /**
     * The alias the platform knows the issue {@link #ULTRA_HDR_TONE_WRONG} is about by, 398591036,
     * which is what {@code Build.getBackportedFixStatus} takes: it answers only for an alias from
     * 1 to 1023, and calls anything else unknown.
     */
    private static final long ULTRA_HDR_TONE_ALIAS = 5;

    /**
     * The builds androidx.core:core-backported-fixes 1.0.0 lists as having the fix for
     * {@link #ULTRA_HDR_TONE_WRONG}, which can't say so themselves.
     */
    private static final Set<String> ULTRA_HDR_FIXED_FINGERPRINTS = new HashSet<>(Arrays.asList(
            "google/blazer/blazer:16/BD3A.250721.001.B7/13955164:user/release-keys",
            "google/caiman/caiman:16/BP3A.250905.014/13873947:user/release-keys",
            "google/comet/comet:16/BP3A.250905.014/13873947:user/release-keys",
            "google/frankel/frankel:16/BD3A.250721.001.B7/13955164:user/release-keys",
            "google/komodo/komodo:16/BP3A.250905.014/13873947:user/release-keys",
            "google/mustang/mustang:16/BD3A.250721.001.B7/13955164:user/release-keys",
            "google/tokay/tokay:16/BP3A.250905.014/13873947:user/release-keys",
            "google/blazer/blazer:16/BD3A.251005.003.W3/14147046:user/release-keys",
            "google/blazer/blazer:16/BD3A.251005.003.J5/14147083:user/release-keys",
            "google/caiman/caiman:16/BP3A.251005.004.B1/14042072:user/release-keys",
            "google/comet/comet:16/BP3A.251005.004.B1/14042072:user/release-keys",
            "google/frankel/frankel:16/BD3A.251005.003.W3/14147046:user/release-keys",
            "google/frankel/frankel:16/BD3A.251005.003.J5/14147083:user/release-keys",
            "google/komodo/komodo:16/BP3A.251005.004.B1/14042072:user/release-keys",
            "google/mustang/mustang:16/BD3A.251005.003.J5/14147083:user/release-keys",
            "google/mustang/mustang:16/BD3A.251005.003.W3/14147046:user/release-keys",
            "google/rango/rango:16/BD3A.251005.003.W3/14147046:user/release-keys",
            "google/rango/rango:16/BD3A.251005.003.J5/14147083:user/release-keys",
            "google/tokay/tokay:16/BP3A.251005.004.B1/14042072:user/release-keys",
            "google/blazer/blazer:16/BD3A.251105.010.E1/14337626:user/release-keys",
            "google/blazer/blazer:16/BD3A.251105.010.F1/14341671:user/release-keys",
            "google/blazer/blazer:16/BD3A.251105.010.J3/14341896:user/release-keys",
            "google/caiman/caiman:16/BP3A.251105.015/14339231:user/release-keys",
            "google/comet/comet:16/BP3A.251105.015/14339231:user/release-keys",
            "google/frankel/frankel:16/BD3A.251105.010.E1/14337626:user/release-keys",
            "google/frankel/frankel:16/BD3A.251105.010.F1/14341671:user/release-keys",
            "google/frankel/frankel:16/BD3A.251105.010.J3/14341896:user/release-keys",
            "google/komodo/komodo:16/BP3A.251105.015/14339231:user/release-keys",
            "google/mustang/mustang:16/BD3A.251105.010.E1/14337626:user/release-keys",
            "google/mustang/mustang:16/BD3A.251105.010.F1/14341671:user/release-keys",
            "google/mustang/mustang:16/BD3A.251105.010.J3/14341896:user/release-keys",
            "google/rango/rango:16/BD3A.251105.010.E1/14337626:user/release-keys",
            "google/rango/rango:16/BD3A.251105.010.F1/14341671:user/release-keys",
            "google/rango/rango:16/BD3A.251105.010.J3/14341896:user/release-keys",
            "google/tokay/tokay:16/BP3A.251105.015/14339231:user/release-keys",
            "google/blazer/blazer:16/BD4A.251205.006.A1/14402117:user/release-keys",
            "google/blazer/blazer:16/BD4A.251205.006/14401865:user/release-keys",
            "google/blazer/blazer:16/BP4A.251205.006.C1/14402245:user/release-keys",
            "google/caiman/caiman:16/BP4A.251205.006.A1/14402117:user/release-keys",
            "google/caiman/caiman:16/BP4A.251205.006/14401865:user/release-keys",
            "google/comet/comet:16/BD4A.251205.006.A1/14402117:user/release-keys",
            "google/comet/comet:16/BD4A.251205.006/14401865:user/release-keys",
            "google/frankel/frankel:16/BD4A.251205.006.A1/14402117:user/release-keys",
            "google/frankel/frankel:16/BD4A.251205.006/14401865:user/release-keys",
            "google/frankel/frankel:16/BP4A.251205.006.C1/14402245:user/release-keys",
            "google/komodo/komodo:16/BP4A.251205.006.A1/14402117:user/release-keys",
            "google/komodo/komodo:16/BP4A.251205.006/14401865:user/release-keys",
            "google/mustang/mustang:16/BD4A.251205.006.A1/14402117:user/release-keys",
            "google/mustang/mustang:16/BD4A.251205.006/14401865:user/release-keys",
            "google/mustang/mustang:16/BP4A.251205.006.C1/14402245:user/release-keys",
            "google/rango/rango:16/BD4A.251205.006.A1/14402117:user/release-keys",
            "google/rango/rango:16/BP4A.251205.006.C1/14402245:user/release-keys",
            "google/rango/rango:16/BD4A.251205.006/14401865:user/release-keys",
            "google/tokay/tokay:16/BP4A.251205.006.A1/14402117:user/release-keys",
            "google/tokay/tokay:16/BP4A.251205.006/14401865:user/release-keys"));

    /**
     * The size past which a JPEG from a Samsung that CameraX hasn't caught padding is checked for
     * it anyway, since no JPEG from a phone is that large.
     */
    private static final int LARGE_JPEG_BYTES = 10_000_000;

    /** The kinds of output CameraX's size quirks tell apart. */
    enum Output {
        /** A surface the camera draws in its own format: the preview, a recorder, an encoder. */
        PRIVATE,
        /** YUV_420_888 frames, read on the CPU. */
        YUV,
        /** A JPEG still. */
        JPEG
    }

    /** The phones {@link #SIZES_BREAK_OUTPUTS} names, each with its own sizes to leave out. */
    private enum ExcludedSizePhone {
        /** The OnePlus 6. */
        ONEPLUS_6,
        /** The OnePlus 6T. */
        ONEPLUS_6T,
        /** The Huawei P20 Lite. */
        HUAWEI_P20_LITE,
        /** The Galaxy J7 Prime, from API 27. */
        SAMSUNG_J7_PRIME,
        /** The Galaxy J7, from API 27. */
        SAMSUNG_J7,
        /** The Redmi Note 9 Pro. */
        REDMI_NOTE_9_PRO,
        /** The Galaxy A05s. */
        SAMSUNG_A05S,
        /** The Nokia 7 plus. */
        NOKIA_7_PLUS,
        /** The Galaxy Z Fold4. */
        SAMSUNG_Z_FOLD_4
    }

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
     * The sizes a camera offers an output, with the ones this phone gets wrong left out and the
     * ones it leaves out put back. Every other phone gets exactly the sizes it was given.
     *
     * @param cameraId the camera, which CameraX names its sizes by
     * @param sizes what the camera's stream configuration map offers, or null for nothing
     */
    @AnyThread
    @NonNull
    static Size[] outputSizes(@Nullable CameraCharacteristics characteristics,
            @NonNull String cameraId, @NonNull Output output, @Nullable Size[] sizes) {
        List<Size> list = sizes == null ? new ArrayList<>() : new ArrayList<>(Arrays.asList(sizes));
        if (output == Output.PRIVATE && SIZES_MISSING.matches(characteristics)) {
            for (Size size : new Size[] {new Size(1440, 1080), new Size(960, 720)}) {
                if (!list.contains(size)) {
                    list.add(size);
                }
            }
        }
        ExcludedSizePhone phone = excludedSizePhone();
        if (phone != null) {
            list.removeAll(excludedSizes(phone, cameraId, output));
        }
        if (sizes != null && list.size() == sizes.length
                && list.containsAll(Arrays.asList(sizes))) {
            return sizes;
        }
        return list.toArray(new Size[0]);
    }

    /**
     * The sizes a camera offers a recording, which are {@link #outputSizes} for a private output
     * less the ones this phone records wrong.
     */
    @AnyThread
    @NonNull
    static Size[] recordingSizes(@Nullable CameraCharacteristics characteristics,
            @NonNull String cameraId, @Nullable Size[] sizes) {
        Size[] offered = outputSizes(characteristics, cameraId, Output.PRIVATE, sizes);
        List<Size> excluded = new ArrayList<>(unrecordableSizes(characteristics));
        if (RECORDINGS_STRETCH.matches(characteristics)) {
            excluded.add(new Size(1920, 1080));
            if (modelIs("SM-J400G")) {
                excluded.add(new Size(3840, 2160));
            }
        }
        if (PROFILE_SIZES_STRETCH.matches(characteristics)) {
            excluded.add(new Size(720, 480));
            excluded.add(new Size(1280, 720));
            excluded.add(new Size(1920, 1080));
        }
        if (excluded.isEmpty()) {
            return offered;
        }
        List<Size> list = new ArrayList<>(Arrays.asList(offered));
        list.removeAll(excluded);
        return list.toArray(new Size[0]);
    }

    /**
     * The one size CameraX tested for an output on a phone whose outputs are cropped at others,
     * which is used in place of any other there; null on every other phone.
     */
    @AnyThread
    @Nullable
    static Size verifiedSize(@Nullable CameraCharacteristics characteristics,
            @NonNull Output output) {
        if (!OUTPUTS_CROPPED_UNLESS_VERIFIED.matches(characteristics)) {
            return null;
        }
        switch (output) {
            case PRIVATE:
                return new Size(1920, 1080);
            case YUV:
                return new Size(1280, 720);
            case JPEG:
            default:
                return new Size(3264, 1836);
        }
    }

    /**
     * Whether the camera is closed and opened again for a new session on this phone and camera,
     * rather than the session created on it while it stays open.
     *
     * @param photoMode whether the new session, or the one it replaces, runs a photo mode
     */
    @AnyThread
    static boolean reopensForNewSession(@Nullable CameraCharacteristics characteristics,
            boolean photoMode) {
        return NEW_SESSION_NEEDS_REOPEN.matches(characteristics)
                || LEGACY_NEW_SESSION_NEEDS_REOPEN.matches(characteristics)
                || (photoMode && PHOTO_MODE_SWITCH_NEEDS_REOPEN.matches(characteristics));
    }

    /**
     * The JPEG to save from the bytes the camera wrote, with stray bytes before its start and
     * padding after its end dropped on the phones that write them; on every other phone, the
     * bytes given. For a plain JPEG only: an Ultra HDR JPEG's gain map follows its end marker.
     */
    @AnyThread
    @NonNull
    static byte[] repairJpeg(@NonNull byte[] jpeg) {
        byte[] repaired = jpeg;
        if (JPEG_HAS_STRAY_BYTES.matches(null) && startOfScan(repaired) < 0) {
            int start = indexOf(repaired, (byte) 0xD8, 2);
            if (start > 0) {
                repaired = Arrays.copyOfRange(repaired, start, repaired.length);
            }
        }
        if (JPEG_IS_PADDED.matches(null)
                && (alwaysTrimsJpeg() || repaired.length > LARGE_JPEG_BYTES)) {
            int scan = startOfScan(repaired);
            int end = scan < 0 ? -1 : indexOf(repaired, (byte) 0xD9, scan + 2);
            if (end > 0 && end + 2 < repaired.length) {
                repaired = Arrays.copyOf(repaired, end + 2);
            }
        }
        return repaired;
    }

    /**
     * Where a JPEG's start-of-scan marker is, found by walking its segments from just past its
     * start-of-image marker, as CameraX walks them; -1 where they don't lead there.
     */
    @AnyThread
    private static int startOfScan(@NonNull byte[] jpeg) {
        int position = 2;
        while (position + 4 <= jpeg.length && jpeg[position] == (byte) 0xFF) {
            if (jpeg[position + 1] == (byte) 0xDA) {
                return position;
            }
            int length = ((jpeg[position + 2] & 0xFF) << 8) | (jpeg[position + 3] & 0xFF);
            position += length + 2;
        }
        return -1;
    }

    /** Where the first 0xFF followed by this marker byte is, from an offset on; -1 for none. */
    @AnyThread
    private static int indexOf(@NonNull byte[] jpeg, byte marker, int from) {
        for (int i = from; i + 1 < jpeg.length; i++) {
            if (jpeg[i] == (byte) 0xFF && jpeg[i + 1] == marker) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Whether this phone is one whose JPEGs CameraX always trims after their end, rather than
     * only once they are past 10 MB.
     */
    @AnyThread
    private static boolean alwaysTrimsJpeg() {
        return (brandIs("Samsung") && modelIsAnyOf(
                // The Galaxy A5 (2017), A52, A70, A71, A72, M51, S7 (T, V), S22 and S22+.
                "SM-A520F", "SM-A520L", "SM-A520K", "SM-A520S", "SM-A520X", "SM-A520W",
                "SM-A525F", "SM-A525M", "SM-A705F", "SM-A705FN", "SM-A705GM", "SM-A705MN",
                "SM-A7050", "SM-A705W", "SM-A705YN", "SM-A705U", "SM-A715F", "SM-A715F/DS",
                "SM-A715F/DSM", "SM-A715F/DSN", "SM-A715W", "SM-A715X", "SM-A725F", "SM-A725M",
                "SM-M515F", "SM-M515F/DSN", "SM-G930T", "SM-G930V", "SM-S901B", "SM-S901B/DS",
                "SM-S906B"))
                || (brandIs("Vivo") && modelIsAnyOf("V2244A", "V2045", "V2046"));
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

    /** Which phone {@link #SIZES_BREAK_OUTPUTS} names this is, or null for none of them. */
    @AnyThread
    @Nullable
    private static ExcludedSizePhone excludedSizePhone() {
        if (isFrom("OnePlus") && deviceIs("OnePlus6")) {
            return ExcludedSizePhone.ONEPLUS_6;
        }
        if (isFrom("OnePlus") && deviceIs("OnePlus6T")) {
            return ExcludedSizePhone.ONEPLUS_6T;
        }
        if (isFrom("Huawei") && deviceIs("HWANE")) {
            return ExcludedSizePhone.HUAWEI_P20_LITE;
        }
        if (isFrom("Samsung") && deviceIs("ON7XELTE") && Build.VERSION.SDK_INT >= 27) {
            return ExcludedSizePhone.SAMSUNG_J7_PRIME;
        }
        if (isFrom("Samsung") && deviceIs("J7XELTE") && Build.VERSION.SDK_INT >= 27) {
            return ExcludedSizePhone.SAMSUNG_J7;
        }
        if (isFrom("Redmi") && deviceIs("joyeuse")) {
            return ExcludedSizePhone.REDMI_NOTE_9_PRO;
        }
        // The A05s's device name is shared with the Galaxy F14, which uses another chip, so the
        // model is asked as well, as CameraX asks it.
        if (isFrom("Samsung") && deviceIs("a05s") && modelContains("SM-A057")) {
            return ExcludedSizePhone.SAMSUNG_A05S;
        }
        if (isFrom("Nokia") && (deviceIs("B2N") || deviceIs("B2N_sprout"))) {
            return ExcludedSizePhone.NOKIA_7_PLUS;
        }
        if (isFrom("Samsung") && (deviceIs("q4q") || deviceIs("SCG16") || deviceIs("SC-55C"))) {
            return ExcludedSizePhone.SAMSUNG_Z_FOLD_4;
        }
        return null;
    }

    /** The sizes one of the phones {@link #SIZES_BREAK_OUTPUTS} names gets wrong for an output. */
    @AnyThread
    @NonNull
    private static List<Size> excludedSizes(@NonNull ExcludedSizePhone phone,
            @NonNull String cameraId, @NonNull Output output) {
        boolean back = "0".equals(cameraId);
        boolean front = "1".equals(cameraId);
        switch (phone) {
            case ONEPLUS_6:
            case ONEPLUS_6T:
                return back && output == Output.JPEG
                        ? sizes(4160, 3120, 4000, 3000) : Collections.emptyList();
            case HUAWEI_P20_LITE:
                return back && output != Output.JPEG
                        ? sizes(720, 720, 400, 400) : Collections.emptyList();
            case SAMSUNG_J7_PRIME:
                if (back && output == Output.PRIVATE) {
                    return sizes(4128, 3096, 4128, 2322, 3088, 3088, 3264, 2448, 3264, 1836,
                            2048, 1536, 2048, 1152, 1920, 1080);
                } else if (back && output == Output.YUV) {
                    return sizes(4128, 2322, 3088, 3088, 3264, 2448, 3264, 1836, 2048, 1536,
                            2048, 1152, 1920, 1080);
                } else if (front && output != Output.JPEG) {
                    return sizes(3264, 2448, 3264, 1836, 2448, 2448, 1920, 1920, 2048, 1536,
                            2048, 1152, 1920, 1080);
                }
                return Collections.emptyList();
            case SAMSUNG_J7:
                if (back && output == Output.PRIVATE) {
                    return sizes(4128, 3096, 4128, 2322, 3088, 3088, 3264, 2448, 3264, 1836,
                            2048, 1536, 2048, 1152, 1920, 1080);
                } else if (back && output == Output.YUV) {
                    return sizes(2048, 1536, 2048, 1152, 1920, 1080);
                } else if (front && output != Output.JPEG) {
                    return sizes(2576, 1932, 2560, 1440, 1920, 1920, 2048, 1536, 2048, 1152,
                            1920, 1080);
                }
                return Collections.emptyList();
            case REDMI_NOTE_9_PRO:
                return back && output == Output.JPEG
                        ? sizes(9280, 6944) : Collections.emptyList();
            case SAMSUNG_A05S:
                return output == Output.YUV
                        ? sizes(3840, 2160, 3264, 2448, 3200, 2400, 2688, 1512, 2592, 1944,
                                2592, 1940, 1920, 1440)
                        : Collections.emptyList();
            case NOKIA_7_PLUS:
                return output == Output.YUV
                        ? sizes(4032, 3024, 4000, 3000, 3264, 2448, 3200, 2400, 3024, 3024,
                                2976, 2976, 2448, 2448)
                        : Collections.emptyList();
            case SAMSUNG_Z_FOLD_4:
                // 177x144 is as CameraX lists it.
                return front && output == Output.YUV
                        ? sizes(1280, 720, 1920, 1080, 2304, 1296, 640, 360, 177, 144, 2336, 1080,
                                2400, 1080, 1920, 824, 1088, 1088, 1728, 1728, 2736, 2736, 1824,
                                712)
                        : Collections.emptyList();
            default:
                return Collections.emptyList();
        }
    }

    /** The sizes of a recording a phone and camera produce no frames for, or none. */
    @AnyThread
    @NonNull
    private static List<Size> unrecordableSizes(@Nullable CameraCharacteristics characteristics) {
        if (brandIs("Huawei") && (modelIs("HMA-L29") || modelIs("LYA-AL00"))) {
            return sizes(3840, 2160);
        }
        if (brandIs("Vivo") && modelIs("vivo 1820")) {
            return sizes(1280, 720, 1920, 1080);
        }
        if (manufacturerIs("Huawei") && modelIsAnyOf("JNY-L21A", "JNY-L01A", "JNY-L21B",
                "JNY-L22A", "JNY-L02A", "JNY-L22B", "JNY-LX1") && isFront(characteristics)) {
            return sizes(1920, 1080, 1280, 720);
        }
        if (brandIs("OPPO") && modelIs("PHT110") && isBack(characteristics)) {
            return sizes(3840, 2160);
        }
        return Collections.emptyList();
    }

    /** Sizes from their widths and heights, in pairs. */
    @AnyThread
    @NonNull
    private static List<Size> sizes(int... widthsAndHeights) {
        List<Size> sizes = new ArrayList<>(widthsAndHeights.length / 2);
        for (int i = 0; i + 1 < widthsAndHeights.length; i += 2) {
            sizes.add(new Size(widthsAndHeights[i], widthsAndHeights[i + 1]));
        }
        return sizes;
    }

    /** Whether the phone's model contains this, ignoring case. */
    @AnyThread
    private static boolean modelContains(@NonNull String part) {
        String model = Build.MODEL;
        return model != null && model.toUpperCase(Locale.US).contains(part.toUpperCase(Locale.US));
    }

    /** Whether the phone's manufacturer is this one, ignoring case. */
    @AnyThread
    private static boolean manufacturerIs(@NonNull String manufacturer) {
        return manufacturer.equalsIgnoreCase(Build.MANUFACTURER);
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

    /** Whether this build has the fix for {@link #ULTRA_HDR_TONE_WRONG}, as far as it says. */
    @AnyThread
    private static boolean isUltraHdrToneFixed() {
        if (ULTRA_HDR_FIXED_FINGERPRINTS.contains(Build.FINGERPRINT)) {
            return true;
        }
        return Build.VERSION.SDK_INT >= 37 && Build.getBackportedFixStatus(ULTRA_HDR_TONE_ALIAS)
                == Build.BACKPORTED_FIX_STATUS_FIXED;
    }

    /** Whether the phone's hardware or board name contains this, ignoring case. */
    @AnyThread
    private static boolean hardwareOrBoardContains(@NonNull String part) {
        String wanted = part.toLowerCase(Locale.US);
        return (Build.HARDWARE != null && Build.HARDWARE.toLowerCase(Locale.US).contains(wanted))
                || (Build.BOARD != null && Build.BOARD.toLowerCase(Locale.US).contains(wanted));
    }

    /** Whether the phone's device name starts with this, ignoring case. */
    @AnyThread
    private static boolean deviceStartsWith(@NonNull String prefix) {
        String device = Build.DEVICE;
        return device != null && device.regionMatches(true, 0, prefix, 0, prefix.length());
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
