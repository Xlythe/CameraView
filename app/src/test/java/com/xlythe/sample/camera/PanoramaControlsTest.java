package com.xlythe.sample.camera;

import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.core.graphics.ColorUtils;

import com.google.android.material.button.MaterialButton;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * The panorama screen's controls sit on a scrim over the camera's preview, so each one's text has
 * to read against that scrim over a white scene, the brightest the preview gets, in a light theme
 * and a dark one alike.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 33)
public class PanoramaControlsTest {
    /** The least contrast a control's text may have against what's behind it. */
    private static final double MIN_CONTRAST = 4d;

    @Test
    public void theControlsReadOverABrightSceneInALightTheme() {
        assertControlsRead("notnight");
    }

    @Test
    public void theControlsReadOverABrightSceneInADarkTheme() {
        assertControlsRead("night");
    }

    private static void assertControlsRead(@NonNull String qualifier) {
        RuntimeEnvironment.setQualifiers("+" + qualifier);
        Context context = new ContextThemeWrapper(
                RuntimeEnvironment.getApplication(), R.style.AppTheme);
        View root = LayoutInflater.from(context).inflate(R.layout.fragment_panorama, null);
        View bar = (View) root.findViewById(R.id.panorama_status).getParent();
        int scrim = ((ColorDrawable) bar.getBackground()).getColor();
        @ColorInt int behind = ColorUtils.compositeColors(scrim, Color.WHITE);

        MaterialButton panorama = root.findViewById(R.id.panorama_mode_flat);
        MaterialButton photosphere = root.findViewById(R.id.panorama_mode_sphere);
        MaterialButton cancel = root.findViewById(R.id.panorama_cancel);
        MaterialButton start = root.findViewById(R.id.panorama_start);
        cancel.setVisibility(View.VISIBLE);
        start.setEnabled(true);

        assertTrue("the chosen mode", panorama.isChecked());
        assertReads("Panorama, chosen", panorama, behind);
        assertReads("Photosphere, not chosen", photosphere, behind);
        assertReads("Cancel", cancel, behind);
        assertReads("Start", start, behind);

        photosphere.setChecked(true);
        assertReads("Panorama, not chosen", panorama, behind);
        assertReads("Photosphere, chosen", photosphere, behind);

        // A sweep holds the modes, as the screen does while one runs; the one running still reads.
        panorama.setEnabled(false);
        photosphere.setEnabled(false);
        assertReads("Photosphere, chosen, during a sweep", photosphere, behind);
    }

    /** Asserts a button's text reads against its own fill, laid over what's behind it. */
    private static void assertReads(@NonNull String name, @NonNull MaterialButton button,
            @ColorInt int behind) {
        int[] state = button.getDrawableState();
        @ColorInt int fill = button.getBackgroundTintList() == null ? Color.TRANSPARENT
                : button.getBackgroundTintList().getColorForState(state, Color.TRANSPARENT);
        @ColorInt int background = ColorUtils.compositeColors(fill, behind);
        @ColorInt int text = ColorUtils.compositeColors(
                button.getTextColors().getColorForState(state, Color.TRANSPARENT), background);
        double contrast = ColorUtils.calculateContrast(text, background);
        assertTrue(name + ": " + String.format("%.2f", contrast) + ":1",
                contrast >= MIN_CONTRAST);
    }
}
