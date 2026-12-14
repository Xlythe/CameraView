package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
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

import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A toggle goes to the other side every time, on each backend: back to front and front to back,
 * three rounds over. A phone can list a second front camera to the old camera API, as a Galaxy
 * S25 Ultra does (back, front, front), and a toggle that stepped through the list went from the
 * front camera to the other front one.
 */
@RunWith(Parameterized.class)
public final class ToggleCameraDeviceTest {
    private static final String TAG = "ToggleCamera";

    /** How long the camera is given to open on the side toggled to. */
    private static final long TIMEOUT_SECONDS = 30;

    /** How long each camera streams before the next toggle, so each one really opens. */
    private static final long STREAM_MILLIS = 1_000;

    /** How many times the camera goes from the back to the front and back again. */
    private static final int ROUNDS = 3;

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

    /** The backend under test. */
    private final CameraView.Backend mBackend;

    public ToggleCameraDeviceTest(@NonNull CameraView.Backend backend) {
        mBackend = backend;
    }

    @Before
    public void chooseTheBackend() {
        CameraView.setDefaultBackend(mBackend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void aToggleGoesToTheOtherSideEveryTime() {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            AtomicReference<CameraView> held = new AtomicReference<>();
            scenario.onActivity(activity -> held.set(activity.getCameraView()));
            CameraView camera = held.get();
            onMain(() -> {
                DeviceState.turnTheFlashOff(camera);
                camera.setShutterSoundEnabled(false);
                if (!camera.isOpen()) {
                    camera.open();
                }
            });
            Assume.assumeTrue("this device has no front camera",
                    onMain(() -> camera.hasCamera(CameraView.LensFacing.FRONT)));
            onMain(() -> camera.setLensFacing(CameraView.LensFacing.BACK));
            awaitLens(camera, CameraView.LensFacing.BACK, "at the start");

            for (int round = 1; round <= ROUNDS; round++) {
                for (CameraView.LensFacing side : new CameraView.LensFacing[] {
                        CameraView.LensFacing.FRONT, CameraView.LensFacing.BACK}) {
                    onMain(camera::toggleCamera);
                    awaitLens(camera, side, "in round " + round);
                    assertEquals(mBackend + " said the wrong side in round " + round,
                            side == CameraView.LensFacing.FRONT,
                            onMain(camera::isUsingFrontFacingCamera));
                    Log.i(TAG, mBackend + " round " + round + ": on the " + side + " camera");
                }
            }
            onMain(camera::close);
        }
    }

    /** Waits for the camera to be open on a side, and then to stream for a moment there. */
    private void awaitLens(@NonNull CameraView camera, @NonNull CameraView.LensFacing side,
            @NonNull String when) {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        boolean there = false;
        while (!there && SystemClock.uptimeMillis() < deadline) {
            there = onMain(() -> camera.isOpen() && camera.getLensFacing() == side);
            if (!there) {
                SystemClock.sleep(50);
            }
        }
        assertTrue(mBackend + " never went to the " + side + " camera " + when + ", but to the "
                + onMain(camera::getLensFacing), there);
        SystemClock.sleep(STREAM_MILLIS);
        assertEquals(mBackend + " left the " + side + " camera " + when, side,
                onMain(camera::getLensFacing));
    }
}
