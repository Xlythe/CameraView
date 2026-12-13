package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraAccessException;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowLooper;

import java.util.List;

/**
 * A session that replaces another is asked for off the main thread (#568).
 *
 * <p>createCaptureSession first waits for the HAL to drain the session before, which a stalled
 * HAL made 5 s on the main thread. The shadow device holds a session asked for off the main
 * thread until the test releases it, as such a HAL would.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = ShadowConfigurableCameraDevice.class)
public class ReplacementSessionThreadTest {
    /** What the module logs when a session can't be built. */
    private static final String FAILED = "Failed to create capture session";

    /** How long the test waits for the configuring thread to reach the held device. */
    private static final long HOLD_WAIT_MILLIS = 5_000;

    /** The application the fake cameras are registered with. */
    private final Context context = RuntimeEnvironment.getApplication();
    /** The view the module draws into. */
    private FakeCamera2.TestCameraView cameraView;
    /** The module under test. */
    private Camera2Module module;

    @Before
    public void setUp() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowConfigurableCameraDevice.reset();
        ShadowLog.clear();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
    }

    @After
    public void tearDown() {
        ShadowConfigurableCameraDevice.releaseSessions();
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        ShadowConfigurableCameraDevice.reset();
    }

    /**
     * While the device holds the replacement, the main thread is free, and the session is built
     * once the device lets it go.
     */
    @Test
    public void aReplacementIsAskedForOffTheMainThread() {
        open();
        int sessions = ShadowConfigurableCameraDevice.getSessions().size();
        assertTrue("the first session of a device is asked for on the main thread",
                lastSession().askedOnMainThread);
        ShadowConfigurableCameraDevice.holdSessionsOffMainThread();

        module.setQuality(CameraView.Quality.MEDIUM);

        // The main looper has run between every look, so it wasn't held.
        assertTrue("the replacement waits on the device off the main thread", swapUntilHeld());
        ShadowConfigurableCameraDevice.releaseSessions();
        FakeCamera2.idleMainLooper();
        assertEquals("the replacement was built", sessions + 1,
                ShadowConfigurableCameraDevice.getSessions().size());
        assertFalse(lastSession().askedOnMainThread);
    }

    /** A replacement the device refuses is dealt with on the main thread, as one it always was. */
    @Test
    public void aRefusedReplacementIsReportedOnTheMainThread() {
        open();
        ShadowConfigurableCameraDevice.failNextSession(
                new CameraAccessException(CameraAccessException.CAMERA_ERROR));

        module.setQuality(CameraView.Quality.MEDIUM);
        FakeCamera2.idleMainLooper();

        assertTrue("the refusal is reported", logged(FAILED));
    }

    /** A refusal that comes back after the camera has closed is for a camera no one uses. */
    @Test
    public void aRefusalAfterACloseIsIgnored() {
        open();
        ShadowConfigurableCameraDevice.holdSessionsOffMainThread();
        ShadowConfigurableCameraDevice.failNextSession(
                new CameraAccessException(CameraAccessException.CAMERA_ERROR));
        module.setQuality(CameraView.Quality.MEDIUM);
        assertTrue("the replacement waits on the device", swapUntilHeld());

        module.close();
        ShadowLooper.idleMainLooper();
        ShadowConfigurableCameraDevice.releaseSessions();
        FakeCamera2.idleMainLooper();

        assertFalse("the late refusal took nothing down", logged(FAILED));
    }

    /** Opens the camera and waits for its first session. */
    private void open() {
        module.open();
        FakeCamera2.idleMainLooper();
        assertFalse("a session was built", ShadowConfigurableCameraDevice.getSessions().isEmpty());
    }

    /**
     * Runs the main and closing threads until the replacement waits on the held device.
     *
     * @return whether it did in time
     */
    private static boolean swapUntilHeld() {
        long deadline = System.currentTimeMillis() + HOLD_WAIT_MILLIS;
        while (ShadowConfigurableCameraDevice.getHeldSessions() == 0) {
            if (System.currentTimeMillis() >= deadline) {
                return false;
            }
            ShadowLooper.idleMainLooper();
            DeviceCloser.awaitIdleForTesting();
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    /** The last session the device built. */
    private static ShadowConfigurableCameraDevice.Session lastSession() {
        List<ShadowConfigurableCameraDevice.Session> sessions =
                ShadowConfigurableCameraDevice.getSessions();
        return sessions.get(sessions.size() - 1);
    }

    /** Whether the module logged a message containing the text. */
    private static boolean logged(String text) {
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if (item.msg != null && item.msg.contains(text)) {
                return true;
            }
        }
        return false;
    }
}
