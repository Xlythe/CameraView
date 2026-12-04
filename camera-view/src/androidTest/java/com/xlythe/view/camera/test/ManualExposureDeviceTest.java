package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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

import com.xlythe.view.camera.CameraReadings;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The app's ISO and exposure time on the real pipeline: the camera reports exposing as told, the
 * preview brightens with the ISO, and a picture takes the exposure time asked for, as its Exif
 * says. A camera that can't expose as told says so and changes nothing.
 *
 * <p>Pass {@code -e keepScreenshots true} to keep what the view showed at each ISO.</p>
 */
@RunWith(Parameterized.class)
public final class ManualExposureDeviceTest {
    private static final String TAG = "ManualExposureDevice";

    private static final long TIMEOUT_SECONDS = 30;

    /** How long a new exposure is given to reach the frames shown. */
    private static final long SETTLE_MILLIS = 2_000;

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

    public ManualExposureDeviceTest(CameraView.Backend backend) {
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

    /**
     * The camera reports the ISO and exposure time it was given, and the preview is brighter at a
     * high ISO than a low one at the same exposure time.
     */
    @Test
    public void theCameraExposesAsTold() throws Exception {
        AtomicReference<CameraReadings> latest = new AtomicReference<>();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            onMain(() -> camera.setOnCameraReadingsListener(latest::set));
            if (!onMain(camera::isManualExposureSupported)) {
                // The camera says so, and a request does nothing to it.
                onMain(() -> camera.setIso(400));
                Thread.sleep(SETTLE_MILLIS);
                assertEquals(0, (int) onMain(camera::getMaxIso));
                Assume.assumeTrue(backend + " does not expose as told", false);
            }
            int low = Math.max(onMain(camera::getMinIso), 100);
            int high = Math.min(onMain(camera::getMaxIso), low * 8);
            long time = TimeUnit.SECONDS.toNanos(1) / 120;
            onMain(() -> {
                camera.setExposureTime(time, TimeUnit.NANOSECONDS);
                camera.setIso(low);
            });
            Thread.sleep(SETTLE_MILLIS);
            double dim = brightness(camera, "iso" + low);
            CameraReadings atLow = latest.get();

            onMain(() -> camera.setIso(high));
            Thread.sleep(SETTLE_MILLIS);
            double bright = brightness(camera, "iso" + high);
            CameraReadings atHigh = latest.get();

            Log.i(TAG, String.format(Locale.US, "%s: ISO %d -> %.1f (%s); ISO %d -> %.1f (%s)",
                    backend, low, dim, atLow, high, bright, atHigh));
            assertNotNull(backend + " gave no readings", atHigh);
            assertEquals(backend + " did not expose at the ISO asked", high, atHigh.getIso());
            assertEquals(backend + " did not expose for the time asked",
                    time, atHigh.getExposureTime(TimeUnit.NANOSECONDS), time / 20.0);
            assertTrue(String.format(Locale.US, "%s was no brighter at ISO %d (%.1f) than %d"
                    + " (%.1f)", backend, high, bright, low, dim), bright - dim >= 15);

            onMain(() -> {
                camera.setIso(CameraView.ISO_AUTO);
                camera.setExposureTime(CameraView.EXPOSURE_TIME_AUTO, TimeUnit.NANOSECONDS);
            });
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
    }

    /**
     * A picture takes the exposure time asked for, as its Exif says, even one longer than a
     * preview frame where the camera allows it.
     */
    @Test
    public void aPictureTakesTheExposureTimeAsked() throws Exception {
        File file = File.createTempFile("manual", ".jpg",
                ApplicationProvider.getApplicationContext().getCacheDir());
        CountDownLatch captured = new CountDownLatch(1);
        AtomicReference<File> saved = new AtomicReference<>();
        long asked;
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            Assume.assumeTrue(backend + " does not expose as told",
                    onMain(camera::isManualExposureSupported));
            // A fifth of a second, three times a preview frame's longest, where the camera
            // allows it; the longest it allows otherwise.
            long longest = onMain(() -> camera.getMaxExposureTime(TimeUnit.NANOSECONDS));
            Log.i(TAG, backend + ": a picture may take up to " + longest + " ns");
            asked = Math.min(TimeUnit.MILLISECONDS.toNanos(200), longest);
            onMain(() -> {
                camera.setIso(onMain(camera::getMinIso) * 2);
                camera.setExposureTime(asked, TimeUnit.NANOSECONDS);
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
        assertNotNull(backend + " failed the picture", saved.get());
        ExifInterface exif = new ExifInterface(saved.get().getAbsolutePath());
        double seconds = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0);
        Log.i(TAG, String.format(Locale.US, "%s: asked %d ns, Exif says %.6f s", backend, asked,
                seconds));
        assertEquals(backend + "'s picture was not exposed as asked",
                asked / 1e9, seconds, asked / 1e9 / 20);
        assertFalse(file.exists() && !file.delete());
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

    /** The mean brightness, out of 255, of what the view shows, kept under a name if asked. */
    private double brightness(@NonNull CameraView camera, @NonNull String name) {
        Bitmap shown = ShownFrames.onScreen(camera);
        keep(shown, name);
        Bitmap small = Bitmap.createScaledBitmap(shown, shown.getWidth() / 8,
                shown.getHeight() / 8, true);
        double sum = 0;
        for (int y = 0; y < small.getHeight(); y++) {
            for (int x = 0; x < small.getWidth(); x++) {
                int pixel = small.getPixel(x, y);
                sum += 0.299 * Color.red(pixel) + 0.587 * Color.green(pixel)
                        + 0.114 * Color.blue(pixel);
            }
        }
        return sum / (small.getWidth() * small.getHeight());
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
                .getExternalFilesDir(null), "manual");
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
