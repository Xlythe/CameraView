package com.xlythe.sample.camera;

import static org.junit.Assert.assertNotNull;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;

import androidx.appcompat.view.ContextThemeWrapper;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * The call's layout holds every view CallFragment and the library's CameraFragment look up, in
 * portrait and in landscape, so that turning the phone mid-call never leaves one of them null.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 33)
public class CallFragmentLayoutTest {
    /** Every id CallFragment finds a view by, each used without a null check. */
    private static final int[] IDS = {
            R.id.far_side,
            R.id.call_controls,
            R.id.captions,
            R.id.mute,
            R.id.captions_button,
            R.id.hang_up,
            com.xlythe.view.camera.R.id.layout_camera,
            com.xlythe.view.camera.R.id.layout_permissions,
            com.xlythe.view.camera.R.id.request_permissions,
            com.xlythe.view.camera.R.id.camera,
            com.xlythe.view.camera.R.id.toggle,
    };

    @Test
    @Config(qualifiers = "en-port")
    public void thePortraitLayoutHasEveryViewTheFragmentFinds() {
        assertHasEveryId("portrait");
    }

    @Test
    @Config(qualifiers = "en-land")
    public void theLandscapeLayoutHasEveryViewTheFragmentFinds() {
        assertHasEveryId("landscape");
    }

    private static void assertHasEveryId(String orientation) {
        Context context = new ContextThemeWrapper(RuntimeEnvironment.getApplication(),
                R.style.AppTheme);
        View root = LayoutInflater.from(context).inflate(R.layout.fragment_call, null, false);
        for (int id : IDS) {
            assertNotNull(orientation + " has " + context.getResources().getResourceEntryName(id),
                    root.findViewById(id));
        }
    }
}
