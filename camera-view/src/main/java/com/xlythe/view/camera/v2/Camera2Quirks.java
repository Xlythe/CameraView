package com.xlythe.view.camera.v2;

import android.hardware.camera2.CameraCharacteristics;
import android.os.Build;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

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
     * Whether the phone comes from a maker, by its manufacturer or its brand, as CameraX's Device
     * asks: a phone sold under a sub-brand, such as a Poco made by Xiaomi, names one in each.
     */
    @AnyThread
    private static boolean isFrom(@NonNull String maker) {
        return maker.equalsIgnoreCase(Build.MANUFACTURER) || maker.equalsIgnoreCase(Build.BRAND);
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
}
