package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.Barcode;
import com.xlythe.view.camera.CameraView;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.Arrays;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The barcode scanner on the real pipeline, on each backend: it scans the camera's frames without
 * taking the process down, carries on across a lens switch, and reads a code in front of the
 * camera.
 *
 * <p>The old camera API used to hand ML Kit a surface it had painted its frames onto, and ML
 * Kit's read of that surface's planes aborted the process on the first frame. A scanner that
 * survives here, and hears frames, is the fix holding.</p>
 *
 * <p>Reading a code needs one in front of the camera, so that test runs only when told what it
 * says, with {@code -e barcodeValue <what it says>}: on an emulator whose virtual scene has the
 * code as its wall poster, with the scene's camera pointed at it. Without that it is skipped,
 * saying so.</p>
 */
@RunWith(Parameterized.class)
public final class BarcodeScannerDeviceTest {
    private static final String TAG = "BarcodeScannerDevice";

    /** The instrumentation argument naming what the code in front of the camera says. */
    private static final String VALUE_ARGUMENT = "barcodeValue";

    private static final long TIMEOUT_SECONDS = 30;

    /** How long the scanner runs on each lens. An emulator's ML Kit answers about once a second. */
    private static final long SCAN_MILLIS = 8_000;

    /** How long a code may take to be read. */
    private static final long FIND_SECONDS = 90;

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

    public BarcodeScannerDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        // Every backend reads YUV frames to scan, which an emulator before API 29 cannot fill.
        DeviceState.assumeYuvBuffersWork();
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /**
     * The scanner hears frame after frame, on the lens it started on and on the other lens after a
     * switch, and stops when asked. The process still standing at the end is the point.
     */
    @Test
    public void theScannerScansAcrossALensSwitch() throws Exception {
        AtomicInteger batches = new AtomicInteger();
        try (ActivityScenario<CameraTestActivity> scenario = open()) {
            CameraView camera = cameraOf(scenario);
            boolean started = onMain(() -> camera.enterBarcodeScanner(
                    barcodes -> batches.incrementAndGet(), Barcode.Format.QR_CODE));
            Assume.assumeTrue("ML Kit cannot scan on this device", started);

            Thread.sleep(SCAN_MILLIS);
            int first = batches.get();
            Log.i(TAG, backend + " heard " + first + " scans on the first lens");
            assertTrue(backend + " scanned no frames", first > 0);

            boolean hasOther = onMain(camera::hasFrontFacingCamera);
            if (hasOther) {
                switchLens(camera);
                Thread.sleep(SCAN_MILLIS);
                int second = batches.get() - first;
                Log.i(TAG, backend + " heard " + second + " scans after the lens switch");
                assertTrue(backend + " stopped scanning at the lens switch", second > 0);
            }

            onMain(camera::exitBarcodeScanner);
            Thread.sleep(1_000);
            int stopped = batches.get();
            Thread.sleep(2_000);
            assertTrue(backend + " kept scanning after it was stopped",
                    batches.get() - stopped <= 1);
            assertTrue("the camera stays open", onMain(camera::isOpen));
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
    }

    /** Closing the camera while it scans stops the scanner, and a new one scans once reopened. */
    @Test
    public void closingWhileScanningStopsTheScanner() throws Exception {
        AtomicInteger batches = new AtomicInteger();
        try (ActivityScenario<CameraTestActivity> scenario = open()) {
            CameraView camera = cameraOf(scenario);
            Assume.assumeTrue("ML Kit cannot scan on this device", onMain(() ->
                    camera.enterBarcodeScanner(barcodes -> batches.incrementAndGet(),
                            Barcode.Format.QR_CODE)));
            Thread.sleep(SCAN_MILLIS / 2);

            onMain(camera::close);
            Thread.sleep(1_000);
            int closed = batches.get();
            Thread.sleep(2_000);
            assertTrue(backend + " scanned with the camera closed", batches.get() - closed <= 1);

            awaitOpen(camera);
            AtomicInteger again = new AtomicInteger();
            assertTrue(backend + " would not scan again after reopening", onMain(() ->
                    camera.enterBarcodeScanner(barcodes -> again.incrementAndGet(),
                            Barcode.Format.QR_CODE)));
            Thread.sleep(SCAN_MILLIS);
            assertTrue(backend + " scanned nothing after reopening", again.get() > 0);
            onMain(camera::exitBarcodeScanner);
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
    }

    /** The code in front of the camera is read, with what it says. */
    @Test
    public void theCodeInFrontOfTheCameraIsRead() throws Exception {
        Bundle arguments = InstrumentationRegistry.getArguments();
        String expected = arguments.getString(VALUE_ARGUMENT);
        Assume.assumeTrue("needs a code in front of the camera: run with -e " + VALUE_ARGUMENT
                + " and what it says", expected != null && !expected.isEmpty());
        Set<String> seen = ConcurrentHashMap.newKeySet();
        CountDownLatch found = new CountDownLatch(1);
        try (ActivityScenario<CameraTestActivity> scenario = open()) {
            CameraView camera = cameraOf(scenario);
            Assume.assumeTrue("ML Kit cannot scan on this device", onMain(() ->
                    camera.enterBarcodeScanner(barcodes -> {
                        for (Barcode barcode : barcodes) {
                            seen.add(String.valueOf(barcode.getRawValue()));
                            if (expected.equals(barcode.getRawValue())) {
                                found.countDown();
                            }
                        }
                    }, Barcode.Format.QR_CODE)));
            long started = SystemClock.uptimeMillis();
            boolean read = found.await(FIND_SECONDS, TimeUnit.SECONDS);
            Log.i(TAG, backend + (read ? " read the code after "
                    + (SystemClock.uptimeMillis() - started) + " ms" : " never read the code")
                    + "; saw " + seen);
            onMain(camera::exitBarcodeScanner);
            scenario.onActivity(activity -> activity.getCameraView().close());
            assertTrue(backend + " never read " + expected + "; saw " + seen, read);
        }
    }

    /** Launches the camera and waits for it to open. */
    @NonNull
    private ActivityScenario<CameraTestActivity> open() throws InterruptedException {
        ActivityScenario<CameraTestActivity> scenario =
                ActivityScenario.launch(CameraTestActivity.class);
        awaitOpen(cameraOf(scenario));
        return scenario;
    }

    @NonNull
    private static CameraView cameraOf(@NonNull ActivityScenario<CameraTestActivity> scenario) {
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> held.set(activity.getCameraView()));
        assertNotNull(held.get());
        return held.get();
    }

    /** Opens the camera, unless it is open, and waits for it to say it has. */
    private void awaitOpen(@NonNull CameraView camera) throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        onMain(() -> {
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
    }

    /** Switches lens, and waits for the other lens to be the open one. */
    private void switchLens(@NonNull CameraView camera) throws InterruptedException {
        boolean front = onMain(camera::isUsingFrontFacingCamera);
        onMain(camera::toggleCamera);
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (SystemClock.uptimeMillis() < deadline) {
            if (onMain(camera::isOpen) && onMain(camera::isUsingFrontFacingCamera) != front) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("the lens never switched on " + backend);
    }
}
