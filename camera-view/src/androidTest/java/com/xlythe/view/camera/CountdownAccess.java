package com.xlythe.view.camera;

import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;

/** Reaches the count CameraView shows from the test package's device tests. */
public final class CountdownAccess {
    private CountdownAccess() {}

    /**
     * The number the count last put on screen, formatted as it is drawn, or null before it has
     * shown one. A number stays here after it fades, until the next one is shown.
     */
    @UiThread
    @Nullable
    public static String shownNumber(@NonNull CameraView view) {
        for (int i = 0; i < view.getChildCount(); i++) {
            View child = view.getChildAt(i);
            if (child instanceof CountdownView) {
                return ((CountdownView) child).getText();
            }
        }
        throw new AssertionError("CameraView has no countdown");
    }
}
