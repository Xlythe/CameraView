package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Each lens of a camera with several, on each backend, through the device's own camera: the camera
 * service's streams are read back for the lens they come from ({@code dumpsys media.camera}), and
 * a picture is taken from each lens.
 */
@RunWith(Parameterized.class)
public final class LensDeviceTest {
    private static final String TAG = "LensDevice";

    /** How long to wait for the camera or a picture. */
    private static final long TIMEOUT_MILLIS = 30_000;

    /** How long a change is given to rebuild the camera's session. */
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

    public LensDeviceTest(CameraView.Backend backend) {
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

    @Test
    public void everyStreamComesFromTheLensPicked() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setFlash(CameraView.Flash.OFF);
                camera.setShutterSoundEnabled(false);
                camera.setImageConfirmationEnabled(false);
                if (!camera.isOpen()) {
                    camera.open();
                }
            });
            settle(scenario);
            // Whichever lens facing has several lenses: the emulator's is its front camera.
            List<CameraLens> lenses = read(scenario, CameraView::getLenses);
            if (lenses.isEmpty()) {
                scenario.onActivity(activity -> activity.getCameraView().toggleCamera());
                settle(scenario);
                lenses = read(scenario, CameraView::getLenses);
            }
            Log.i(TAG, backend + ": lenses " + lenses);
            if (backend == CameraView.Backend.LEGACY) {
                assertTrue("the old API offers no lens", lenses.isEmpty());
                return;
            }
            Assume.assumeFalse("no camera here has several lenses", lenses.isEmpty());
            for (int i = 1; i < lenses.size(); i++) {
                assertTrue("widest first", lenses.get(i - 1).getZoomRatio()
                        <= lenses.get(i).getZoomRatio());
            }

            for (CameraLens lens : lenses) {
                scenario.onActivity(activity -> activity.getCameraView().setLens(lens));
                settle(scenario);
                assertEquals(lens, read(scenario, CameraView::getLens));
                assertFalse("the zoom is held at the lens",
                        read(scenario, CameraView::isZoomSupported));
                List<String> streams = streamLenses();
                Log.i(TAG, String.format(Locale.US, "%s %s: streams from %s",
                        backend, lens.getPhysicalCameraId(), streams));
                assertFalse("no stream was listed", streams.isEmpty());
                for (String stream : streams) {
                    assertEquals(backend + "'s stream lens", lens.getPhysicalCameraId(), stream);
                }
                File picture = take(scenario, lens);
                ExifInterface exif = new ExifInterface(picture.getPath());
                double focalLength = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0);
                Log.i(TAG, String.format(Locale.US, "%s %s: a picture, focal length %.2f mm",
                        backend, lens.getPhysicalCameraId(), focalLength));
                assertTrue(picture.length() > 0);
            }

            scenario.onActivity(activity -> activity.getCameraView().setLens(null));
            settle(scenario);
            List<String> streams = streamLenses();
            Log.i(TAG, backend + " auto: streams from " + streams);
            for (String stream : streams) {
                assertEquals("no lens of its own once null", "", stream);
            }
        }
    }

    private void settle(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        SystemClock.sleep(SETTLE_MILLIS);
        assertTrue("the camera did not come back on " + backend,
                waitFor(scenario, activity -> activity.getCameraView().isOpen()));
    }

    /**
     * The physical camera each configured output stream of the open camera comes from, empty for
     * one from the camera as a whole, as the camera service prints them.
     */
    @NonNull
    private static List<String> streamLenses() throws Exception {
        String dump = HdrDeviceEvidence.shell("dumpsys media.camera");
        List<String> lenses = new ArrayList<>();
        boolean output = false;
        for (String line : dump.split("\n")) {
            String trimmed = line.trim();
            // Each stream's header names its direction; its other lines start the same way.
            if (trimmed.matches("Stream\\[\\d+\\]: (Output|Input)")) {
                output = trimmed.endsWith("Output");
            } else if (output && trimmed.startsWith("Physical camera id:")) {
                lenses.add(trimmed.substring("Physical camera id:".length()).trim());
                output = false;
            }
        }
        return lenses;
    }

    /** Reads something off the view on the main thread. */
    private static <T> T read(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull Function<CameraView, T> reader) {
        AtomicReference<T> value = new AtomicReference<>();
        scenario.onActivity(activity -> value.set(reader.apply(activity.getCameraView())));
        return value.get();
    }

    @NonNull
    private File take(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull CameraLens lens) throws Exception {
        File file = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getExternalFilesDir(null), String.format(Locale.US, "lens-%s-%s.jpg",
                backend.name().toLowerCase(Locale.US), lens.getPhysicalCameraId()));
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
