package com.xlythe.sample.camera;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertNotNull;

@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 33)
public class MainActivityTest {

    @Test
    public void testActivityCreation() {
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).create().get();
        assertNotNull(activity);
    }

    /** The toolbar is the action bar, so the viewer's Edit and the editor's actions show in it. */
    @Test
    public void screensCanAddActionsToTheToolbar() {
        MainActivity activity = Robolectric.buildActivity(MainActivity.class).create().get();
        assertNotNull(activity.getSupportActionBar());
    }
}
