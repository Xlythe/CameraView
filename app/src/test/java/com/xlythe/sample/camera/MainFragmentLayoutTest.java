package com.xlythe.sample.camera;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.RectF;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;

import androidx.appcompat.view.ContextThemeWrapper;
import androidx.fragment.app.Fragment;

import com.xlythe.view.camera.CameraView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;

/**
 * The camera screen's portrait and landscape layouts each hold every view MainFragment and the
 * library's CameraFragment look up, so that turning the phone never leaves one of them null.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 33)
public class MainFragmentLayoutTest {
    /**
     * Every id MainFragment finds a view by. Each is used without a null check, so a layout
     * without one crashes the screen as soon as the view is reached.
     */
    private static final int[] SAMPLE_IDS = {
            R.id.zoom_presets,
            R.id.exposure_control,
            R.id.exposure_slider,
            R.id.exposure_value,
            R.id.raw,
            R.id.hdr,
            R.id.motion_photo,
            R.id.palm_timer,
            R.id.speed,
            R.id.view_last,
            R.id.subject_box,
            R.id.burst,
    };

    /**
     * Every id the library's CameraFragment finds a view by that the sample has: the four it
     * requires, and the controls the sample gives it.
     */
    private static final int[] LIBRARY_IDS = {
            com.xlythe.view.camera.R.id.layout_camera,
            com.xlythe.view.camera.R.id.layout_permissions,
            com.xlythe.view.camera.R.id.request_permissions,
            com.xlythe.view.camera.R.id.camera,
            com.xlythe.view.camera.R.id.toggle,
            com.xlythe.view.camera.R.id.capture,
            com.xlythe.view.camera.R.id.cancel,
            com.xlythe.view.camera.R.id.confirm,
    };

    @Test
    @Config(qualifiers = "en-port")
    public void thePortraitLayoutHasEveryViewTheFragmentFinds() {
        View root = inflate();
        // The portrait layout lays the camera out with a RelativeLayout, the landscape one with
        // a LinearLayout, which says which of the two was inflated.
        assertTrue(root.findViewById(com.xlythe.view.camera.R.id.layout_camera)
                instanceof RelativeLayout);
        assertHasEveryId(root, "portrait");
    }

    @Test
    @Config(qualifiers = "en-land")
    public void theLandscapeLayoutHasEveryViewTheFragmentFinds() {
        View root = inflate();
        assertTrue(root.findViewById(com.xlythe.view.camera.R.id.layout_camera)
                instanceof LinearLayout);
        assertHasEveryId(root, "landscape");
    }

    /** In landscape, a subject the camera follows gets its box, rather than crashing the app. */
    @Test
    @Config(qualifiers = "en-land")
    public void aFollowedSubjectIsBoxedInLandscape() throws Exception {
        ActivityController<MainActivity> controller =
                Robolectric.buildActivity(MainActivity.class).setup();
        try {
            View view = mainFragment(controller.get()).requireView();
            assertTrue(view.findViewById(com.xlythe.view.camera.R.id.layout_camera)
                    instanceof LinearLayout);
            assertTrue(view.findViewById(R.id.subject_box) instanceof SubjectBox);
            CameraView camera = view.findViewById(com.xlythe.view.camera.R.id.camera);
            CameraView.SubjectTrackingListener listener = subjectTrackingListener(camera);
            assertNotNull("the sample follows a tapped subject", listener);

            listener.onSubjectTracked(new RectF(10, 20, 110, 220));
            listener.onSubjectLost();
        } finally {
            controller.pause().stop().destroy();
        }
    }

    /** The camera screen's layout, inflated as the app's theme inflates it. */
    private static View inflate() {
        Context context = new ContextThemeWrapper(RuntimeEnvironment.getApplication(),
                R.style.AppTheme);
        return LayoutInflater.from(context).inflate(R.layout.fragment_main, null, false);
    }

    private static void assertHasEveryId(View root, String layout) {
        Context context = root.getContext();
        for (int id : SAMPLE_IDS) {
            assertNotNull(layout + " has " + context.getResources().getResourceEntryName(id),
                    root.findViewById(id));
        }
        for (int id : LIBRARY_IDS) {
            assertNotNull(layout + " has " + context.getResources().getResourceEntryName(id),
                    root.findViewById(id));
        }
    }

    /** The MainFragment the navigation host shows first. */
    private static MainFragment mainFragment(MainActivity activity) {
        Fragment host = activity.getSupportFragmentManager()
                .findFragmentById(R.id.nav_host_fragment);
        assertNotNull(host);
        Fragment shown = host.getChildFragmentManager().getPrimaryNavigationFragment();
        assertTrue("the camera screen is shown first", shown instanceof MainFragment);
        return (MainFragment) shown;
    }

    /** The listener the sample gave the camera, which the camera keeps to itself. */
    private static CameraView.SubjectTrackingListener subjectTrackingListener(CameraView camera)
            throws ReflectiveOperationException {
        Field field = CameraView.class.getDeclaredField("mSubjectTrackingListener");
        field.setAccessible(true);
        return (CameraView.SubjectTrackingListener) field.get(camera);
    }
}
