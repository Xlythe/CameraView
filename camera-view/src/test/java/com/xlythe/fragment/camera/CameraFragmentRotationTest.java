package com.xlythe.fragment.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.view.Display;
import android.view.LayoutInflater;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.FragmentActivity;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.R;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * The device's screen changing under CameraFragment while it shows the camera. CameraView turns
 * its own preview with the screen, so the camera stays open: closing it would blank the preview
 * and end a recording under way. Camera2, against Robolectric's camera service.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w800dp-h360dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class})
public class CameraFragmentRotationTest {
    private static final int WIDTH = 1920;
    private static final int HEIGHT = 1080;

    /** The fragment over a CameraView with a surface to show its preview on. */
    public static class ShownFragment extends CameraFragment {
        /** How many times the camera closed. */
        final AtomicInteger closes = new AtomicInteger();

        @Nullable
        @Override
        public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                @Nullable Bundle savedInstanceState) {
            Context context = inflater.getContext();
            FrameLayout root = new FrameLayout(context);
            root.setId(R.id.layout_camera);

            CameraView camera = new FakeCamera2.TestCameraView(context);
            camera.setId(R.id.camera);
            root.addView(camera, new FrameLayout.LayoutParams(WIDTH, HEIGHT));

            View permissions = new View(context);
            permissions.setId(R.id.layout_permissions);
            root.addView(permissions);

            View request = new View(context);
            request.setId(R.id.request_permissions);
            root.addView(request);

            return root;
        }

        @Override
        public void onCameraClosed() {
            closes.incrementAndGet();
        }
    }

    private FragmentActivity activity;
    private ShownFragment fragment;
    private FakeCamera2.TestCameraView camera;
    private Display device;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        Application application = RuntimeEnvironment.getApplication();
        // androidx.core guards a not-exported receiver with a permission it declares in its own
        // manifest, which a library's unit-test manifest does not merge in.
        Shadows.shadowOf(application).grantPermissions(Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO,
                application.getPackageName() + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION");
        FakeCamera2.addBackAndFrontCameras(application);
        activity = Robolectric.buildActivity(FragmentActivity.class).setup().get();
        device = activity.getSystemService(DisplayManager.class)
                .getDisplay(Display.DEFAULT_DISPLAY);
        Shadows.shadowOf(device).setRotation(Surface.ROTATION_90);

        fragment = new ShownFragment();
        activity.getSupportFragmentManager().beginTransaction()
                .add(android.R.id.content, fragment).commitNow();
        camera = fragment.requireView().findViewById(R.id.camera);
        camera.layout(0, 0, WIDTH, HEIGHT);
        idle();
        assertTrue("the fragment opens the camera", camera.isOpen());
    }

    @After
    public void tearDown() {
        activity.getSupportFragmentManager().beginTransaction().remove(fragment).commitNow();
        idle();
        camera.release();
    }

    /**
     * A half turn, from one landscape to the other, changes neither the view's size nor the
     * activity's configuration, so it reaches no one but the display listeners.
     */
    @Test
    public void aHalfTurnLeavesTheCameraOpen() {
        Shadows.shadowOf(device).setRotation(Surface.ROTATION_270);
        idle();

        assertEquals("never closed", 0, fragment.closes.get());
        assertTrue(camera.isOpen());
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }
}
