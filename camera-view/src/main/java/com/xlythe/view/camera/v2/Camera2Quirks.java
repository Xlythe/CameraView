package com.xlythe.view.camera.v2;

import android.hardware.camera2.CameraCharacteristics;
import android.os.Build;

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
