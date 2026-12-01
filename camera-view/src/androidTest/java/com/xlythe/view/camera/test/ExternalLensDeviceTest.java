package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The external lens against the real camera service, on a device with no camera plugged in: it
 * is not offered, asking for it leaves the open camera alone, and the camera service's busy and
 * free callbacks, as cameras open, switch and close, are never taken for a camera plugged in or
 * out.
 */
@RunWith(Parameterized.class)
public final class ExternalLensDeviceTest {
    private static final String TAG = "ExternalLensDevice";

    /** How long a camera is given to open. */
    private static final long OPEN_SECONDS = 30;

    /** How long a request is given to act before nothing is taken to have happened. */
    private static final long SETTLE_MILLIS = 3_000;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend mBackend;

    public ExternalLensDeviceTest(@NonNull CameraView.Backend backend) {
        mBackend = backend;
    }

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(mBackend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** Waits for the open camera to face another way than it did. */
    private static boolean awaitLens(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull CameraView.LensFacing from) {
        long deadline = SystemClock.elapsedRealtime() + OPEN_SECONDS * 1000;
        while (SystemClock.elapsedRealtime() < deadline) {
            AtomicBoolean moved = new AtomicBoolean();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                moved.set(camera.isOpen() && camera.getLensFacing() != from);
            });
            if (moved.get()) {
                return true;
            }
            SystemClock.sleep(100);
        }
        return false;
    }

    @Test
    public void noExternalCameraIsOfferedAndCameraTrafficIsNotAPlug() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            AtomicInteger opens = new AtomicInteger();
            AtomicInteger closes = new AtomicInteger();
            AtomicInteger changes = new AtomicInteger();
            AtomicReference<CountDownLatch> opened = new AtomicReference<>(new CountDownLatch(1));
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override public void onCameraOpened() {
                                opens.incrementAndGet();
                                opened.get().countDown();
                            }

                            @Override public void onCameraClosed() {
                                closes.incrementAndGet();
                            }

                            @Override public void onCamerasChanged() {
                                changes.incrementAndGet();
                            }
                        });
                if (camera.isOpen()) {
                    opens.incrementAndGet();
                    opened.get().countDown();
                } else {
                    camera.open();
                }
            });
            assertTrue("the camera opened",
                    opened.get().await(OPEN_SECONDS, TimeUnit.SECONDS));
            SystemClock.sleep(SETTLE_MILLIS);

            AtomicReference<CameraView.Backend> backend = new AtomicReference<>();
            AtomicBoolean external = new AtomicBoolean(true);
            AtomicBoolean back = new AtomicBoolean();
            AtomicBoolean front = new AtomicBoolean();
            AtomicReference<CameraView.LensFacing> lens = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                backend.set(camera.getBackend());
                external.set(camera.hasCamera(CameraView.LensFacing.EXTERNAL));
                back.set(camera.hasCamera(CameraView.LensFacing.BACK));
                front.set(camera.hasCamera(CameraView.LensFacing.FRONT));
                lens.set(camera.getLensFacing());
            });
            assertEquals(mBackend, backend.get());
            assertFalse("no camera is plugged in", external.get());
            assertTrue(back.get() || front.get());

            // Asking for a lens that isn't there leaves the open camera as it is.
            int opensBefore = opens.get();
            int closesBefore = closes.get();
            scenario.onActivity(activity -> activity.getCameraView()
                    .setLensFacing(CameraView.LensFacing.EXTERNAL));
            SystemClock.sleep(SETTLE_MILLIS);
            AtomicBoolean open = new AtomicBoolean();
            AtomicReference<CameraView.LensFacing> after = new AtomicReference<>();
            scenario.onActivity(activity -> {
                open.set(activity.getCameraView().isOpen());
                after.set(activity.getCameraView().getLensFacing());
            });
            assertTrue("still open", open.get());
            assertEquals("still on its lens", lens.get(), after.get());
            assertEquals("not closed", closesBefore, closes.get());
            assertEquals("not reopened", opensBefore, opens.get());

            // A switch to the other lens and back, then a close and an open: the camera service
            // reports each camera busy and free, none of which is a camera plugged in or out.
            if (back.get() && front.get()) {
                for (int i = 0; i < 2; i++) {
                    AtomicReference<CameraView.LensFacing> from = new AtomicReference<>();
                    scenario.onActivity(activity -> {
                        from.set(activity.getCameraView().getLensFacing());
                        activity.getCameraView().toggleCamera();
                    });
                    assertTrue("the other lens opened", awaitLens(scenario, from.get()));
                    SystemClock.sleep(SETTLE_MILLIS);
                }
            }
            opened.set(new CountDownLatch(1));
            scenario.onActivity(activity -> {
                activity.getCameraView().close();
                activity.getCameraView().open();
            });
            assertTrue("reopened", opened.get().await(OPEN_SECONDS, TimeUnit.SECONDS));
            SystemClock.sleep(SETTLE_MILLIS);

            Log.i(TAG, mBackend + ": opens " + opens.get() + ", closes " + closes.get()
                    + ", cameras changed " + changes.get() + ", lens " + after.get()
                    + ", has back " + back.get() + ", front " + front.get());
            assertEquals("no camera was plugged in or out", 0, changes.get());
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
    }
}
