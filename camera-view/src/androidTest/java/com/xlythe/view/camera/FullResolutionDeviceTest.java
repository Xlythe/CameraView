package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.test.CameraTestActivity;
import com.xlythe.view.camera.test.DeviceState;
import com.xlythe.view.camera.v2.Camera2Module;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * A MAX picture on each backend and lens, through the device's own camera: where the lens's
 * sensor reads out larger unbinned, the view says so and the picture is that size; elsewhere it
 * says not, and the picture is no larger than the binned sizes.
 */
@RunWith(Parameterized.class)
public final class FullResolutionDeviceTest {
    private static final String TAG = "FullResolutionDevice";

    /** How long to wait for the camera or a picture. */
    private static final long TIMEOUT_MILLIS = 30_000;

    /** How long a lens switch is given to configure its session before a picture. */
    private static final long SETTLE_MILLIS = 3_000;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions =
            GrantPermissionRule.grant(Manifest.permission.CAMERA);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    public FullResolutionDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue("no camera on this device",
                context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY));
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /**
     * On each lens, since the lens that reads out in full may be either: on the API 37 emulator
     * it is the front one.
     */
    @Test
    public void aMaxPictureIsAsLargeAsTheSensorAllows() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setQuality(CameraView.Quality.MAX);
                camera.setFlash(CameraView.Flash.OFF);
                camera.setShutterSoundEnabled(false);
                camera.setImageConfirmationEnabled(false);
                if (!camera.isOpen()) {
                    camera.open();
                }
            });
            assertTrue("the camera did not open on " + backend,
                    waitFor(scenario, activity -> activity.getCameraView().isOpen()));
            for (CameraView.LensFacing facing : new CameraView.LensFacing[] {
                    CameraView.LensFacing.BACK, CameraView.LensFacing.FRONT}) {
                Lens lens = lens(facing);
                if (lens == null) {
                    continue;
                }
                boolean front = facing == CameraView.LensFacing.FRONT;
                scenario.onActivity(activity -> activity.getCameraView().setLensFacing(facing));
                assertTrue("the " + facing + " camera did not open on " + backend,
                        waitFor(scenario, activity -> activity.getCameraView().isOpen()
                                && activity.getCameraView().isUsingFrontFacingCamera() == front));
                // A switch reports the camera open before its new session can take a picture.
                SystemClock.sleep(SETTLE_MILLIS);
                checkMaxPicture(scenario, facing, lens);
            }
        }
    }

    private void checkMaxPicture(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull CameraView.LensFacing facing, @NonNull Lens lens) throws Exception {
        AtomicReference<Boolean> supported = new AtomicReference<>();
        scenario.onActivity(activity ->
                supported.set(activity.getCameraView().isFullResolutionSupported()));
        // Camera2 alone reads a sensor out in full: CameraX and the old API take MAX binned.
        boolean expected = backend == CameraView.Backend.CAMERA2 && lens.full != null;
        assertEquals(backend + " says whether MAX reads the " + facing + " sensor out in full",
                expected, supported.get());

        File file = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getExternalFilesDir(null), String.format(Locale.US, "max-%s-%s.jpg",
                backend.name().toLowerCase(Locale.US), facing.name().toLowerCase(Locale.US)));
        File picture = take(scenario, file);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(picture.getPath(), bounds);
        long area = (long) bounds.outWidth * bounds.outHeight;
        Log.i(TAG, String.format(Locale.US, "%s %s: full resolution %b; picture %dx%d; binned"
                        + " %s, unbinned %s", backend, facing, supported.get(), bounds.outWidth,
                bounds.outHeight, lens.binned, lens.full));
        if (expected) {
            // Its long side, since a backend that matches the preview's shape crops the other.
            assertEquals(backend + "'s " + facing + " MAX picture",
                    Math.max(lens.full.getWidth(), lens.full.getHeight()),
                    Math.max(bounds.outWidth, bounds.outHeight));
        } else if (lens.binned != null) {
            assertTrue(backend + "'s " + facing + " MAX picture is no larger than the binned"
                    + " sizes", area <= area(lens.binned));
        }
    }

    /** A lens's largest JPEG binned, and read out in full where that is larger. */
    private static final class Lens {
        @Nullable Size binned;
        @Nullable Size full;
    }

    /** What the first camera facing a way offers, from its characteristics, or null for none. */
    @Nullable
    private static Lens lens(@NonNull CameraView.LensFacing facing) throws Exception {
        int wanted = facing == CameraView.LensFacing.FRONT
                ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        CameraManager manager = ApplicationProvider.getApplicationContext()
                .getSystemService(CameraManager.class);
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
            Integer lensFacing = characteristics.get(CameraCharacteristics.LENS_FACING);
            if (lensFacing == null || lensFacing != wanted) {
                continue;
            }
            Lens lens = new Lens();
            StreamConfigurationMap map =
                    characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            lens.binned = largest(map == null ? null : map.getOutputSizes(ImageFormat.JPEG));
            if (Build.VERSION.SDK_INT >= 31 && Camera2Module.readsOutLarger(characteristics)) {
                StreamConfigurationMap unbinned = characteristics.get(
                        CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION);
                lens.full = largest(unbinned.getOutputSizes(ImageFormat.JPEG));
            }
            return lens;
        }
        return null;
    }

    @Nullable
    private static Size largest(@Nullable Size[] sizes) {
        Size best = null;
        if (sizes != null) {
            for (Size size : sizes) {
                if (best == null || area(size) > area(best)) {
                    best = size;
                }
            }
        }
        return best;
    }

    private static long area(@NonNull Size size) {
        return (long) size.getWidth() * size.getHeight();
    }

    /** Takes a picture into a file, and returns it once it is written. */
    @NonNull
    private File take(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull File file) throws Exception {
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> saved = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                @Override public void onImageConfirmation() {}

                @Override public void onImageCaptured(File captured) {
                    saved.set(captured);
                    finished.countDown();
                }

                @Override public void onFailure() {
                    finished.countDown();
                }
            });
            camera.takePicture(file);
        });
        assertTrue("the picture never arrived",
                finished.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
        assertNotNull(backend + " failed to take a picture", saved.get());
        return saved.get();
    }

    private static boolean waitFor(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull Predicate<CameraTestActivity> condition) throws InterruptedException {
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS;
        while (SystemClock.uptimeMillis() < deadline) {
            AtomicReference<Boolean> met = new AtomicReference<>(false);
            scenario.onActivity(activity -> met.set(condition.test(activity)));
            if (met.get()) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }
}
