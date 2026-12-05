package com.xlythe.sample.camera;

import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Color;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * The camera's controls sit over the preview, so each one's icon or text has to read over a
 * white scene, the brightest the preview gets: on a round button, a zoom or mode pill, or the
 * pro panel, all filled with camera_control.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 33)
public class CameraContrastTest {
    /** WCAG's least contrast for text, and for an icon. */
    private static final double TEXT = 4.5;
    private static final double ICON = 3;

    @Test
    public void controlsReadOverAWhiteScene() {
        Context context = RuntimeEnvironment.getApplication();
        @ColorInt int behind = ColorUtils.compositeColors(
                ContextCompat.getColor(context, R.color.camera_control), Color.WHITE);
        assertReads("a white icon on a round button", Color.WHITE, behind, ICON);
        assertReads("a mode's name, a zoom stop or a pro value", Color.WHITE, behind, TEXT);
        // The chosen mode is dark on a white pill.
        @ColorInt int chosen = ContextCompat.getColorStateList(context, R.color.mode_tab_text)
                .getColorForState(new int[] {android.R.attr.state_selected}, Color.TRANSPARENT);
        assertReads("the chosen mode", ColorUtils.compositeColors(chosen, Color.WHITE),
                Color.WHITE, TEXT);
    }

    private static void assertReads(@NonNull String name, @ColorInt int foreground,
            @ColorInt int background, double least) {
        double contrast = ColorUtils.calculateContrast(foreground, background);
        assertTrue(name + ": " + String.format("%.2f", contrast) + ":1", contrast >= least);
    }
}
