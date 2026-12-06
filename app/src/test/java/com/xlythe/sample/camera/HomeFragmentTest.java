package com.xlythe.sample.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import androidx.navigation.NavController;
import androidx.navigation.fragment.NavHostFragment;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

/** Home comes first, and each of its rows opens the screen it names. */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 33)
public class HomeFragmentTest {
    @Test
    public void eachRowOpensItsScreen() {
        int[][] rows = {
                {R.id.home_camera, R.id.main_fragment},
                {R.id.home_call, R.id.call_fragment},
                {R.id.home_chat, R.id.chat_fragment},
                {R.id.home_scan, R.id.qr_code_fragment},
                {R.id.home_ar, R.id.ar_fragment},
                {R.id.home_wear, R.id.wear_fragment},
        };
        for (int[] row : rows) {
            ActivityController<MainActivity> controller =
                    Robolectric.buildActivity(MainActivity.class).setup();
            try {
                NavController navController = navController(controller.get());
                assertEquals(R.id.home_fragment, currentDestination(navController));
                controller.get().findViewById(row[0]).performClick();
                ShadowLooper.idleMainLooper();
                assertEquals(controller.get().getResources().getResourceEntryName(row[0]),
                        row[1], currentDestination(navController));
            } finally {
                controller.pause().stop().destroy();
            }
        }
    }

    private static NavController navController(MainActivity activity) {
        NavHostFragment host = (NavHostFragment) activity.getSupportFragmentManager()
                .findFragmentById(R.id.nav_host_fragment);
        assertNotNull(host);
        return host.getNavController();
    }

    private static int currentDestination(NavController navController) {
        assertNotNull(navController.getCurrentDestination());
        return navController.getCurrentDestination().getId();
    }
}
