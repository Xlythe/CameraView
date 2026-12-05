package com.xlythe.view.camera.ui;

import android.os.Build;
import android.view.HapticFeedbackConstants;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;
import androidx.annotation.UiThread;

/**
 * The library's haptics: a single tick when something is found and its highlight lands, a
 * lighter one as a drag passes a detent, and a long press when a hold starts a recording. Each
 * goes through {@link View#performHapticFeedback}, so the system's touch feedback setting and the
 * view's {@code android:hapticFeedbackEnabled} decide whether it's felt, and no permission is
 * needed.
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class Haptics {
    private Haptics() {}

    /** The feedback for something found: a confirmation, where the system has one. */
    public static int foundFeedback() {
        if (Build.VERSION.SDK_INT >= 30) {
            return HapticFeedbackConstants.CONFIRM;
        }
        if (Build.VERSION.SDK_INT >= 23) {
            return HapticFeedbackConstants.CONTEXT_CLICK;
        }
        return HapticFeedbackConstants.VIRTUAL_KEY;
    }

    /** Ticks once for something found. */
    @UiThread
    public static void found(@NonNull View view) {
        view.performHapticFeedback(foundFeedback());
    }

    /**
     * The feedback for a drag passing a detent, such as a crop frame snapping to an edge or a
     * proportion: lighter than {@link #foundFeedback()}, since one drag can pass many.
     */
    public static int detentFeedback() {
        return Build.VERSION.SDK_INT >= 21 ? HapticFeedbackConstants.CLOCK_TICK
                : HapticFeedbackConstants.VIRTUAL_KEY;
    }

    /** Ticks lightly as a drag passes a detent. */
    @UiThread
    public static void detent(@NonNull View view) {
        view.performHapticFeedback(detentFeedback());
    }

    /** Feels like a long press, for a hold that starts a recording. */
    @UiThread
    public static void held(@NonNull View view) {
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
    }
}
