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
 * The chat's and its camera's layouts hold every view their fragments find, in portrait and in
 * landscape.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 33)
public class ChatLayoutTest {
    /** Every id ChatFragment finds a view by. */
    private static final int[] CHAT_IDS = {
            R.id.messages, R.id.chat_scroll, R.id.message, R.id.send_message, R.id.open_camera,
            R.id.panel,
    };

    /** Every id CameraFragment finds a view by, which ChatCameraFragment's layout gives it. */
    private static final int[] CAMERA_IDS = {
            com.xlythe.view.camera.R.id.layout_camera,
            com.xlythe.view.camera.R.id.layout_permissions,
            com.xlythe.view.camera.R.id.request_permissions,
            com.xlythe.view.camera.R.id.camera,
            com.xlythe.view.camera.R.id.capture,
            com.xlythe.view.camera.R.id.confirm,
            com.xlythe.view.camera.R.id.cancel,
            com.xlythe.view.camera.R.id.toggle,
            com.xlythe.view.camera.R.id.progress,
            com.xlythe.view.camera.R.id.duration,
    };

    @Test
    @Config(qualifiers = "en-port")
    public void thePortraitLayoutsHaveEveryViewTheirFragmentsFind() {
        assertHasEveryId(R.layout.fragment_chat, CHAT_IDS, "portrait");
        assertHasEveryId(R.layout.fragment_chat_camera, CAMERA_IDS, "portrait");
    }

    @Test
    @Config(qualifiers = "en-land")
    public void theLandscapeLayoutsHaveEveryViewTheirFragmentsFind() {
        assertHasEveryId(R.layout.fragment_chat, CHAT_IDS, "landscape");
        assertHasEveryId(R.layout.fragment_chat_camera, CAMERA_IDS, "landscape");
    }

    private static void assertHasEveryId(int layout, int[] ids, String orientation) {
        Context context = new ContextThemeWrapper(RuntimeEnvironment.getApplication(),
                R.style.AppTheme);
        View root = LayoutInflater.from(context).inflate(layout, null, false);
        for (int id : ids) {
            assertNotNull(context.getResources().getResourceEntryName(layout) + " in "
                    + orientation + " has " + context.getResources().getResourceEntryName(id),
                    root.findViewById(id));
        }
    }
}
