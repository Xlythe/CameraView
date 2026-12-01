package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;

import android.app.Activity;
import android.app.Presentation;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.view.Surface;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowDisplayManager;
import org.robolectric.shadows.ShadowLooper;

/**
 * A CameraView on a second display, a TV a {@link Presentation} shows the preview on, turns the
 * camera's frames by how the device is held, not by the TV's rotation.
 *
 * <p>The camera is in the device. Held sideways, the device turns its frames a quarter, and a
 * TV, which never turns, has to show them turned the same way or the scene is on its side.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@LooperMode(LooperMode.Mode.PAUSED)
public class CameraViewPresentationTest {
    private Activity activity;
    /** The second display, a 1080p TV. */
    private Display tv;

    @Before
    public void setUp() {
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        int id = ShadowDisplayManager.addDisplay("w1920dp-h1080dp");
        tv = ((DisplayManager) activity.getSystemService(Context.DISPLAY_SERVICE)).getDisplay(id);
        assertNotNull(tv);
        assertNotEquals(Display.DEFAULT_DISPLAY, tv.getDisplayId());
    }

    @Test
    public void onTheDevicesOwnScreenItIsThatScreensRotation() {
        holdDevice(Surface.ROTATION_90);
        CameraView cameraView = new CameraView(activity);
        activity.setContentView(cameraView);
        idle();

        assertEquals(90, cameraView.getDisplayRotation());
    }

    @Test
    public void onATvItIsStillTheDevicesRotation() {
        holdDevice(Surface.ROTATION_90);
        CameraView cameraView = showOnTv();

        assertEquals("the view is on the TV", tv.getDisplayId(),
                cameraView.getDisplay().getDisplayId());
        assertEquals("but the camera is in the device, held sideways",
                90, cameraView.getDisplayRotation());
    }

    @Test
    public void theTvsOwnRotationChangesNothing() {
        holdDevice(Surface.ROTATION_0);
        Shadows.shadowOf(tv).setRotation(Surface.ROTATION_270);
        CameraView cameraView = showOnTv();

        assertEquals(0, cameraView.getDisplayRotation());

        holdDevice(Surface.ROTATION_180);
        assertEquals("it follows the device as it turns", 180, cameraView.getDisplayRotation());
    }

    @Test
    public void detachedItIsUpright() {
        CameraView cameraView = new CameraView(activity);

        assertEquals(0, cameraView.getDisplayRotation());
    }

    /** Shows a CameraView on the TV, as an app showing its preview there does. */
    private CameraView showOnTv() {
        Presentation presentation = new Presentation(activity, tv);
        CameraView cameraView = new CameraView(presentation.getContext());
        presentation.setContentView(cameraView);
        presentation.show();
        idle();
        assertNotNull("the presentation's window is attached", cameraView.getDisplay());
        return cameraView;
    }

    /** Turns the device's own screen, as holding the device another way does. */
    private void holdDevice(int rotation) {
        Display device = ((DisplayManager) activity.getSystemService(Context.DISPLAY_SERVICE))
                .getDisplay(Display.DEFAULT_DISPLAY);
        Shadows.shadowOf(device).setRotation(rotation);
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }
}
