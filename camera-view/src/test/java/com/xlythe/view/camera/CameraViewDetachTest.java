package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.view.TextureView;

import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * A CameraView still open when its window goes. Its preview's TextureView says its surface is
 * going, the view closes the camera, and closing used to swap that TextureView for a new one from
 * inside its own detach, which crashed the app releasing a surface already let go of.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class CameraViewDetachTest {
    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(context);
    }

    @Test
    public void aCameraStillOpenWhenItsWindowGoesClosesWithoutCrashing() {
        ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup();
        Activity activity = controller.get();
        CameraView camera = new CameraView(activity);
        activity.setContentView(camera);
        AtomicInteger closes = new AtomicInteger();
        camera.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
            @Override public void onCameraOpened() {}

            @Override public void onCameraClosed() {
                closes.incrementAndGet();
            }
        });
        camera.open();
        ShadowLooper.idleMainLooper();
        // A device gives the preview its surface once it draws, which Robolectric never does.
        TextureView preview = camera.asTextureView();
        preview.setSurfaceTexture(new SurfaceTexture(0));

        // What ActivityThread does as an activity is destroyed: its window goes, and every view
        // in it is detached.
        activity.getWindowManager().removeViewImmediate(activity.getWindow().getDecorView());
        ShadowLooper.idleMainLooper();

        assertEquals("the camera was not closed as its surface went", 1, closes.get());
        assertFalse(camera.isOpen());
        assertNull("the preview kept a surface it was told had gone",
                preview.getSurfaceTexture());
    }
}
