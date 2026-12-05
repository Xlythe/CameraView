package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.test.CameraTestActivity;
import com.xlythe.view.camera.test.DeviceState;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Brackets on each backend, through the device's own camera: an exposure bracket's pictures read
 * back for their brightness and Exif exposure, and a focus bracket's for their focus distance.
 */
@RunWith(Parameterized.class)
public final class BracketDeviceTest {
    private static final String TAG = "BracketDevice";

    /** How long to wait for the camera, or for a whole bracket. */
    private static final long TIMEOUT_MILLIS = 60_000;

    /** How long the camera is given to settle once open. */
    private static final long SETTLE_MILLIS = 3_000;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    public BracketDeviceTest(CameraView.Backend backend) {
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

    /** Darker, metered and brighter pictures, in that order, and the exposure put back after. */
    @Test
    public void anExposureBracketStepsTheExposure() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario = open()) {
            boolean manual = read(scenario, CameraView::isManualExposureSupported);
            boolean compensates = read(scenario, CameraView::isExposureCompensationSupported);
            List<Shot> shots = bracket(scenario, Bracket.exposure(-2, 0, 2), "exposure");
            if (!manual && !compensates) {
                Log.i(TAG, backend + ": no manual exposure and no compensation, so no bracket");
                assertEquals("a camera with no exposure to step takes none", 0, shots.size());
                return;
            }

            assertEquals(backend + " took every step", 3, shots.size());
            double[] brightness = new double[3];
            double[] times = new double[3];
            for (int i = 0; i < 3; i++) {
                Shot shot = shots.get(i);
                brightness[i] = meanLuma(shot.file);
                ExifInterface exif = new ExifInterface(shot.file.getPath());
                times[i] = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0);
                Log.i(TAG, String.format(Locale.US,
                        "%s exposure %.2f EV (%s): brightness %.1f, Exif %.5f s, ISO %s",
                        backend, shot.step, manual ? "manual" : "compensation", brightness[i],
                        times[i], exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)));
            }
            if (manual && times[0] > 0 && times[2] > 0) {
                assertTrue("the exposure time grows", times[0] < times[1] && times[1] < times[2]);
            }
            if (manual && DeviceState.isEmulator() && Build.VERSION.SDK_INT < 30) {
                // This emulator's camera writes the exposure time it was asked for into Exif, as
                // checked above, but draws every exposure time alike.
                Log.i(TAG, backend + ": brightness not compared on this emulator");
            } else {
                assertTrue(backend + " is brighter at 0 EV than at -2: "
                        + Arrays.toString(brightness), brightness[1] > brightness[0]);
                assertTrue(backend + " is brighter at +2 EV than at 0: "
                        + Arrays.toString(brightness), brightness[2] > brightness[1]);
            }
            assertEquals("the ISO goes back to auto", CameraView.ISO_AUTO,
                    (int) read(scenario, CameraView::getIso));
            assertEquals("and the compensation to the app's", 0,
                    (int) read(scenario, CameraView::getExposureCompensation));
        }
    }

    /** A focus bracket where the camera focuses by hand, and none on a camera that can't. */
    @Test
    public void aFocusBracketStepsTheFocus() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario = open()) {
            boolean manual = read(scenario, CameraView::isManualFocusSupported);
            float closest = read(scenario, CameraView::getMinimumFocusDistance);
            Log.i(TAG, backend + ": manual focus " + manual + ", closest " + closest + " D");
            List<Shot> shots = bracket(scenario, Bracket.focus(0, closest / 2, closest), "focus");
            if (!manual) {
                assertEquals("a camera that can't focus by hand takes none", 0, shots.size());
                return;
            }
            assertEquals(3, shots.size());
            for (Shot shot : shots) {
                ExifInterface exif = new ExifInterface(shot.file.getPath());
                Log.i(TAG, String.format(Locale.US, "%s focus %.2f D: Exif subject distance %s",
                        backend, shot.step, exif.getAttribute(ExifInterface.TAG_SUBJECT_DISTANCE)));
            }
            assertEquals(0f, shots.get(0).step, 0f);
            assertEquals(closest, shots.get(2).step, 0.001f);
            assertEquals("autofocus is back", CameraView.FOCUS_DISTANCE_AUTO,
                    read(scenario, CameraView::getFocusDistance), 0f);
        }
    }

    /** One picture of a bracket and what it was taken at. */
    private static final class Shot {
        final File file;
        final float step;

        Shot(File file, float step) {
            this.file = file;
            this.step = step;
        }
    }

    @NonNull
    private List<Shot> bracket(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull Bracket bracket, @NonNull String name) throws InterruptedException {
        File directory = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getExternalFilesDir(null), "bracket-" + name + "-"
                + backend.name().toLowerCase(Locale.US));
        List<Shot> shots = new ArrayList<>();
        AtomicInteger finished = new AtomicInteger(-1);
        CountDownLatch done = new CountDownLatch(1);
        scenario.onActivity(activity -> activity.getCameraView().takeBracket(directory, bracket,
                new Bracket.Callback() {
                    @Override
                    public void onBracketImageCaptured(@NonNull File file, float step) {
                        shots.add(new Shot(file, step));
                    }

                    @Override
                    public void onBracketFinished(int count) {
                        finished.set(count);
                        done.countDown();
                    }
                }));
        assertTrue("the bracket never finished", done.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
        assertEquals(shots.size(), finished.get());
        return shots;
    }

    /** The mean luma of a picture, decoded small. */
    private static double meanLuma(@NonNull File file) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 8;
        Bitmap bitmap = BitmapFactory.decodeFile(file.getPath(), options);
        assertTrue("the picture did not decode", bitmap != null);
        long sum = 0;
        int[] pixels = new int[bitmap.getWidth() * bitmap.getHeight()];
        bitmap.getPixels(pixels, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());
        for (int pixel : pixels) {
            sum += (299 * Color.red(pixel) + 587 * Color.green(pixel) + 114 * Color.blue(pixel));
        }
        bitmap.recycle();
        return sum / 1000.0 / pixels.length;
    }

    @NonNull
    private ActivityScenario<CameraTestActivity> open() throws InterruptedException {
        ActivityScenario<CameraTestActivity> scenario =
                ActivityScenario.launch(CameraTestActivity.class);
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            camera.setFlash(CameraView.Flash.OFF);
            camera.setShutterSoundEnabled(false);
            camera.setImageConfirmationEnabled(false);
            if (!camera.isOpen()) {
                camera.open();
            }
        });
        assertTrue("the camera did not open on " + backend,
                waitFor(scenario, activity -> activity.getCameraView().isOpen()));
        // The camera's metering settles on the scene before the bracket steps from it.
        SystemClock.sleep(SETTLE_MILLIS);
        return scenario;
    }

    /** Reads something off the view on the main thread. */
    private static <T> T read(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull Function<CameraView, T> reader) {
        AtomicReference<T> value = new AtomicReference<>();
        scenario.onActivity(activity -> value.set(reader.apply(activity.getCameraView())));
        return value.get();
    }

    private static boolean waitFor(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull Predicate<CameraTestActivity> condition) throws InterruptedException {
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS;
        while (SystemClock.uptimeMillis() < deadline) {
            AtomicBoolean met = new AtomicBoolean(false);
            scenario.onActivity(activity -> met.set(condition.test(activity)));
            if (met.get()) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }
}
