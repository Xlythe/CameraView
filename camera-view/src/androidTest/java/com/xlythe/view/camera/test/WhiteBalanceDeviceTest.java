package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * White balance on the real pipeline: balancing for warm light makes the preview bluer than
 * balancing for daylight, by preset and by colour temperature, and a picture taken under a preset
 * says in its Exif that its white balance was set by hand. A camera that offers neither says so.
 *
 * <p>Pass {@code -e keepScreenshots true} to keep what the view showed under each. The back
 * camera is used unless {@code -e wb_lens front} asks for the front one, for a device whose back
 * camera faces a table.</p>
 */
@RunWith(Parameterized.class)
public final class WhiteBalanceDeviceTest {
    private static final String TAG = "WhiteBalanceDevice";

    private static final long TIMEOUT_SECONDS = 30;

    /** How long a new white balance is given to reach the frames shown. */
    private static final long SETTLE_MILLIS = 2_000;

    /** How much bluer, as a ratio of blue to red, warm light's balance has to show. */
    private static final double BLUER = 1.1;

    /** The dimmest mean brightness, out of 255, whose colour means anything. */
    private static final double BRIGHT_ENOUGH = 25;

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

    public WhiteBalanceDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** Balancing for tungsten light shows a bluer preview than balancing for daylight. */
    @Test
    public void aPresetChangesTheColour() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            Set<CameraView.WhiteBalance> presets = onMain(camera::getSupportedWhiteBalances);
            Log.i(TAG, backend + " offers " + presets + "; colour temperatures "
                    + onMain(camera::getMinColorTemperature) + " to "
                    + onMain(camera::getMaxColorTemperature) + " K");
            Assume.assumeTrue(backend + " offers " + presets,
                    presets.contains(CameraView.WhiteBalance.TUNGSTEN)
                            && presets.contains(CameraView.WhiteBalance.DAYLIGHT));
            onMain(() -> camera.setWhiteBalance(CameraView.WhiteBalance.DAYLIGHT));
            double daylight = blueToRed(camera, "daylight");
            onMain(() -> camera.setWhiteBalance(CameraView.WhiteBalance.TUNGSTEN));
            double tungsten = blueToRed(camera, "tungsten");
            onMain(() -> camera.setWhiteBalance(CameraView.WhiteBalance.AUTO));
            Log.i(TAG, String.format(Locale.US, "%s: blue to red %.3f for daylight, %.3f for"
                    + " tungsten", backend, daylight, tungsten));
            scenario.onActivity(activity -> activity.getCameraView().close());
            assumeTheCameraRendersWhiteBalance(tungsten / daylight);
            assertTrue(String.format(Locale.US, "%s was no bluer for tungsten (%.3f) than"
                    + " daylight (%.3f)", backend, tungsten, daylight),
                    tungsten >= daylight * BLUER);
        }
    }

    /** Balancing for 3000 K shows a bluer preview than balancing for 7000 K. */
    @Test
    public void aColorTemperatureChangesTheColour() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            if (!onMain(camera::isColorTemperatureSupported)) {
                assertEquals(0, (int) onMain(camera::getMaxColorTemperature));
                Assume.assumeTrue(backend + " balances for no colour temperature", false);
            }
            onMain(() -> camera.setColorTemperature(7000));
            double cool = blueToRed(camera, "7000k");
            onMain(() -> camera.setColorTemperature(3000));
            double warm = blueToRed(camera, "3000k");
            onMain(() -> camera.setColorTint(50));
            double magenta = greenToMagenta(camera, "3000k-tint50");
            onMain(() -> camera.setColorTint(-50));
            double green = greenToMagenta(camera, "3000k-tint-50");
            onMain(() -> {
                camera.setColorTint(0);
                camera.setColorTemperature(CameraView.COLOR_TEMPERATURE_AUTO);
            });
            Log.i(TAG, String.format(Locale.US, "%s: blue to red %.3f at 7000 K, %.3f at 3000 K;"
                    + " green to magenta %.3f at tint 50, %.3f at -50", backend, cool, warm,
                    magenta, green));
            scenario.onActivity(activity -> activity.getCameraView().close());
            assumeTheCameraRendersWhiteBalance(warm / cool);
            assertTrue(String.format(Locale.US, "%s was no bluer at 3000 K (%.3f) than 7000 K"
                    + " (%.3f)", backend, warm, cool), warm >= cool * BLUER);
            assertTrue(String.format(Locale.US, "%s was no greener at tint -50 (%.3f) than 50"
                    + " (%.3f)", backend, green, magenta), green > magenta);
        }
    }

    /** A picture taken under a preset says its white balance was set by hand. */
    @Test
    public void aPictureSaysItsWhiteBalanceWasSet() throws Exception {
        File file = File.createTempFile("white-balance", ".jpg",
                ApplicationProvider.getApplicationContext().getCacheDir());
        CountDownLatch captured = new CountDownLatch(1);
        AtomicReference<File> saved = new AtomicReference<>();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            Assume.assumeTrue(backend + " offers no daylight preset",
                    onMain(camera::getSupportedWhiteBalances)
                            .contains(CameraView.WhiteBalance.DAYLIGHT));
            onMain(() -> {
                camera.setWhiteBalance(CameraView.WhiteBalance.DAYLIGHT);
                camera.setShutterSoundEnabled(false);
                camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File picture) {
                        saved.set(picture);
                        captured.countDown();
                    }

                    @Override public void onFailure() {
                        captured.countDown();
                    }
                });
            });
            Thread.sleep(SETTLE_MILLIS);
            onMain(() -> camera.takePicture(file));
            assertTrue(backend + " never reported the picture",
                    captured.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
        String whiteBalance;
        try {
            assertNotNull(backend + " failed the picture", saved.get());
            whiteBalance = new ExifInterface(saved.get().getAbsolutePath())
                    .getAttribute(ExifInterface.TAG_WHITE_BALANCE);
        } finally {
            // The picture is only read here, never kept.
            if (saved.get() != null && saved.get().exists() && !saved.get().delete()) {
                Log.w(TAG, "Unable to delete " + saved.get());
            }
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Unable to delete " + file);
            }
        }
        Log.i(TAG, backend + ": the picture's Exif white balance is " + whiteBalance);
        assertEquals(backend + "'s picture did not say its white balance was set", "1",
                whiteBalance);
    }

    /**
     * Skips on an emulator, once the colours are logged: its camera reports the white balance it
     * was asked for but draws its scene the same whatever it is, and the scene's own colour
     * drifts by more than the test could tell apart.
     */
    private void assumeTheCameraRendersWhiteBalance(double change) {
        Assume.assumeFalse(String.format(Locale.US, "the emulator's camera draws no white"
                + " balance (%.3f)", change), DeviceState.isEmulator());
    }

    /** Opens the camera, and waits for it to say it has. */
    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        AtomicReference<CameraView> held = new AtomicReference<>();
        CountDownLatch opened = new CountDownLatch(1);
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
            if ("front".equals(InstrumentationRegistry.getArguments().getString("wb_lens"))) {
                camera.setLensFacing(CameraView.LensFacing.FRONT);
            }
            DeviceState.turnTheFlashOff(camera);
            camera.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
                @Override public void onCameraOpened() {
                    opened.countDown();
                }

                @Override public void onCameraClosed() {}
            });
            if (camera.isOpen()) {
                opened.countDown();
            } else {
                camera.open();
            }
        });
        assertTrue("the camera never opened on " + backend + " "
                        + DeviceState.whyTheCameraMightNotOpen(),
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertNotNull(held.get());
        Thread.sleep(SETTLE_MILLIS);
        return held.get();
    }

    /** The view's mean blue over its mean red, once a change has settled. */
    private double blueToRed(@NonNull CameraView camera, @NonNull String name)
            throws InterruptedException {
        double[] rgb = meanColour(camera, name);
        return rgb[2] / Math.max(1, rgb[0]);
    }

    /** The view's mean green over its mean red and blue, once a change has settled. */
    private double greenToMagenta(@NonNull CameraView camera, @NonNull String name)
            throws InterruptedException {
        double[] rgb = meanColour(camera, name);
        return 2 * rgb[1] / Math.max(1, rgb[0] + rgb[2]);
    }

    /** The mean red, green and blue of what the view shows, kept under a name if asked. */
    @NonNull
    private double[] meanColour(@NonNull CameraView camera, @NonNull String name)
            throws InterruptedException {
        Thread.sleep(SETTLE_MILLIS);
        Bitmap shown = ShownFrames.onScreen(camera);
        keep(shown, name);
        Bitmap small = Bitmap.createScaledBitmap(shown, shown.getWidth() / 8,
                shown.getHeight() / 8, true);
        double[] sum = new double[3];
        for (int y = 0; y < small.getHeight(); y++) {
            for (int x = 0; x < small.getWidth(); x++) {
                int pixel = small.getPixel(x, y);
                sum[0] += Color.red(pixel);
                sum[1] += Color.green(pixel);
                sum[2] += Color.blue(pixel);
            }
        }
        int count = small.getWidth() * small.getHeight();
        double[] mean = {sum[0] / count, sum[1] / count, sum[2] / count};
        double brightness = 0.299 * mean[0] + 0.587 * mean[1] + 0.114 * mean[2];
        Log.i(TAG, String.format(Locale.US, "%s %s: mean red %.1f, green %.1f, blue %.1f",
                backend, name, mean[0], mean[1], mean[2]));
        Assume.assumeTrue(String.format(Locale.US, "the scene is too dark to show colour"
                + " (%.1f)", brightness), brightness >= BRIGHT_ENOUGH);
        return mean;
    }

    /**
     * Keeps a screenshot where adb can pull it, for the record, when {@code -e keepScreenshots
     * true} asks. Not keeping it fails nothing.
     */
    private void keep(@NonNull Bitmap frame, @NonNull String name) {
        if (!"true".equals(InstrumentationRegistry.getArguments().getString("keepScreenshots"))) {
            return;
        }
        File directory = new File(ApplicationProvider.getApplicationContext()
                .getExternalFilesDir(null), "white-balance");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            return;
        }
        try (FileOutputStream out = new FileOutputStream(
                new File(directory, backend + "_" + name + ".png"))) {
            frame.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (IOException error) {
            Log.w(TAG, "Unable to keep " + name, error);
        }
    }
}
