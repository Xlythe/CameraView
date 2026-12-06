package com.xlythe.sample.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.RectF;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;

import androidx.appcompat.view.ContextThemeWrapper;
import androidx.fragment.app.Fragment;
import androidx.navigation.fragment.NavHostFragment;

import com.xlythe.view.camera.CameraView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.lang.reflect.Field;

/**
 * The camera screen's portrait and landscape layouts each hold every view MainFragment, its pro
 * panel and the library's CameraFragment look up, so that turning the phone never leaves one of
 * them null.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 33)
public class MainFragmentLayoutTest {
    /** Every id MainFragment and ProControls find a view by, each used without a null check. */
    private static final int[] SAMPLE_IDS = {
            R.id.subject_box,
            R.id.top_bar,
            R.id.settings,
            R.id.flash,
            R.id.timer,
            R.id.pro,
            R.id.recording_bar,
            R.id.recording_time,
            R.id.bottom_controls,
            R.id.pro_controls,
            R.id.pro_ev,
            R.id.pro_iso,
            R.id.pro_shutter,
            R.id.pro_wb,
            R.id.pro_focus,
            R.id.pro_auto,
            R.id.pro_slider,
            R.id.zoom_presets,
            R.id.modes,
            R.id.record,
            R.id.busy,
            R.id.last_capture,
            R.id.pause,
    };

    /** Every id the library's CameraFragment finds a view by that the camera screen has. */
    private static final int[] LIBRARY_IDS = {
            com.xlythe.view.camera.R.id.layout_camera,
            com.xlythe.view.camera.R.id.layout_permissions,
            com.xlythe.view.camera.R.id.request_permissions,
            com.xlythe.view.camera.R.id.camera,
            com.xlythe.view.camera.R.id.toggle,
            com.xlythe.view.camera.R.id.capture,
    };

    @Test
    @Config(qualifiers = "en-port")
    public void thePortraitLayoutHasEveryViewTheFragmentFinds() {
        View root = inflate();
        // The top bar runs across the top in portrait, and down the side in landscape, which
        // says which of the two layouts was inflated.
        assertEquals(LinearLayout.HORIZONTAL,
                ((LinearLayout) root.findViewById(R.id.top_bar)).getOrientation());
        assertHasEveryId(root, "portrait");
    }

    @Test
    @Config(qualifiers = "en-land")
    public void theLandscapeLayoutHasEveryViewTheFragmentFinds() {
        View root = inflate();
        assertEquals(LinearLayout.VERTICAL,
                ((LinearLayout) root.findViewById(R.id.top_bar)).getOrientation());
        assertHasEveryId(root, "landscape");
    }

    /** In landscape, the camera opens from home, and a subject it follows gets its box. */
    @Test
    @Config(qualifiers = "en-land")
    public void aFollowedSubjectIsBoxedInLandscape() throws Exception {
        ActivityController<MainActivity> controller =
                Robolectric.buildActivity(MainActivity.class).setup();
        try {
            View view = openCamera(controller.get()).requireView();
            assertEquals(LinearLayout.VERTICAL,
                    ((LinearLayout) view.findViewById(R.id.top_bar)).getOrientation());
            assertTrue(view.findViewById(R.id.subject_box) instanceof SubjectBox);
            CameraView camera = view.findViewById(com.xlythe.view.camera.R.id.camera);
            CameraView.SubjectTrackingListener listener = subjectTrackingListener(camera);
            assertNotNull("the camera follows a tapped subject", listener);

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

    /** Opens the camera from home, as its row does, and returns it. */
    private static MainFragment openCamera(MainActivity activity) {
        NavHostFragment host = (NavHostFragment) activity.getSupportFragmentManager()
                .findFragmentById(R.id.nav_host_fragment);
        assertNotNull(host);
        host.getNavController().navigate(R.id.main_fragment);
        ShadowLooper.idleMainLooper();
        Fragment shown = host.getChildFragmentManager().getPrimaryNavigationFragment();
        assertTrue("the camera is shown", shown instanceof MainFragment);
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
