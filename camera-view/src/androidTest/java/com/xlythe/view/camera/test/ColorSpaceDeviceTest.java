package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorSpace;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;

import org.junit.After;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Wide gamut, on each backend that can record it: the backends agree on whether this camera
 * can, and where it can, the picture each one writes is Display P3.
 *
 * <p>An emulator lists no colour space profiles, so there it shows the two agreeing that it
 * cannot. A phone that lists Display P3 for JPEG takes both pictures.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class ColorSpaceDeviceTest {
    private static final long TIMEOUT_SECONDS = 30;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
    );

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void camera2AndCameraXAgreeAndWriteDisplayP3WhereTheCameraCan() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue(context.getPackageManager().hasSystemFeature(
                PackageManager.FEATURE_CAMERA_ANY));
        boolean camera2 = supportsDisplayP3(CameraView.Backend.CAMERA2);
        boolean cameraX = supportsDisplayP3(CameraView.Backend.CAMERA_X);
        assertEquals("both backends should say the same of the same camera", camera2, cameraX);

        Assume.assumeTrue("this camera lists no Display P3 for JPEG", camera2);
        if (Build.VERSION.SDK_INT < 34) {
            throw new AssertionError("Display P3 is offered only from API 34");
        }
        for (CameraView.Backend backend : new CameraView.Backend[] {
                CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X}) {
            Bitmap picture = pictureInDisplayP3(backend);
            assertEquals(backend + " should write Display P3",
                    ColorSpace.get(ColorSpace.Named.DISPLAY_P3), picture.getColorSpace());
            picture.recycle();
        }
    }

    /** Whether a backend says the back camera records in Display P3, once it is open. */
    private static boolean supportsDisplayP3(@NonNull CameraView.Backend backend)
            throws Exception {
        AtomicBoolean supported = new AtomicBoolean();
        withOpenCamera(backend, camera -> InstrumentationRegistry.getInstrumentation()
                .runOnMainSync(() -> supported.set(
                        camera.isColorSpaceSupported(CameraView.ColorSpace.DISPLAY_P3))));
        return supported.get();
    }

    @NonNull
    private static Bitmap pictureInDisplayP3(@NonNull CameraView.Backend backend)
            throws Exception {
        File file = File.createTempFile("p3-" + backend, ".jpg",
                ApplicationProvider.getApplicationContext().getCacheDir());
        AtomicReference<File> captured = new AtomicReference<>();
        withOpenCamera(backend, camera -> {
            CountDownLatch finished = new CountDownLatch(1);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                camera.setColorSpace(CameraView.ColorSpace.DISPLAY_P3);
                camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File saved) {
                        captured.set(saved);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                });
            });
            // The colour space belongs to the session, which is built again for it.
            Thread.sleep(3_000);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(
                    () -> camera.takePicture(file));
            assertTrue("the capture never reported",
                    finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        });
        assertNotNull(backend + " failed to take the picture", captured.get());
        Bitmap decoded = BitmapFactory.decodeFile(captured.get().getAbsolutePath());
        assertNotNull(decoded);
        return decoded;
    }

    /** Something done with an open camera. */
    private interface CameraAction {
        void run(@NonNull CameraView camera) throws Exception;
    }

    private static void withOpenCamera(@NonNull CameraView.Backend backend,
            @NonNull CameraAction action) throws Exception {
        CameraView.setDefaultBackend(backend);
        CountDownLatch opened = new CountDownLatch(1);
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            AtomicReference<CameraView> camera = new AtomicReference<>();
            scenario.onActivity(activity -> {
                camera.set(activity.getCameraView());
                camera.get().setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override
                            public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override
                            public void onCameraClosed() {}
                        });
                camera.get().open();
            });
            assertTrue(backend + " should open", opened.await(15, TimeUnit.SECONDS));
            // A capability is answered from the camera that was bound, a moment after opening.
            Thread.sleep(1_000);
            action.run(camera.get());
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
    }
}
