package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.view.ViewGroup;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;

/**
 * A display surface that reaches CameraX too late is asked for again by binding again (#540).
 *
 * <p>CameraX sets a camera's surfaces up once, and gives up on one it hasn't been handed 5 s
 * after it asked, without an error: the camera stays bound with nothing on screen. The surface is
 * handed over on the main thread, so a main thread held up for longer, by the app or by a binder
 * call to a stalled camera service, leaves the preview black for good.</p>
 *
 * <p>Each test holds the main thread up as a device would: it runs the main looper one task at a
 * time until the module has bound, which leaves CameraX's request for the surface queued behind
 * the bind, then moves the clock on before letting the queue run.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXLateSurfaceTest {
    /** What the module logs as it binds again for a late surface. */
    private static final String REBINDS = "too late for it, so the camera binds again";

    /** How long the main thread is held up for a surface that is too late. */
    private static final long TOO_LATE_MILLIS = CameraXModule.LATE_DISPLAY_SURFACE_MILLIS + 2_000;

    private FakeCameraXHost host;
    private CameraView view;
    private CameraXModule module;

    @Before
    public void setUp() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        // A provider left by an earlier test class describes that test's cameras and display.
        FakeCameraXHost.shutDownCameraX();
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
        host = new FakeCameraXHost();
        view = host.getCameraView();
        assertEquals(CameraView.Backend.CAMERA_X, view.getBackend());
        module = ReflectionHelpers.getField(view, "mCameraModule");
        ShadowLog.clear();
    }

    @After
    public void tearDown() {
        if (host != null) {
            view.close();
            FakeCameraXHost.idle();
            host.release();
        }
        // So no later test, in this class or another, binds against cameras from this one.
        FakeCameraXHost.shutDownCameraX();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** A surface handed over too late is turned down, and the camera binds again for one. */
    @Test
    public void aSurfaceTooLateBindsAgain() {
        openWithTheMainThreadHeldUp(TOO_LATE_MILLIS);
        long lateBind = module.bindGenerationForTesting();
        FakeCameraXHost.idle();

        assertEquals(1, rebinds());
        assertTrue("the camera binds again", FakeCameraXHost.await(
                () -> module.bindGenerationForTesting() > lateBind
                        && module.isCameraBoundForTesting()));
        assertTrue("the new bind's surface is handed over", FakeCameraXHost.await(
                () -> ShadowFrameSurfaceTexture.bufferSizeOf(view.getSurfaceTexture()) != null));
        assertEquals("one bind for the late surface, and no more",
                lateBind + 1, module.bindGenerationForTesting());
    }

    /**
     * A bind that comes between the late surface and the bind it asks for, here a switch of lens,
     * is the only bind: the camera isn't bound twice.
     */
    @Test
    public void aBindBeforeTheRebindIsTheOnlyOne() {
        openWithTheMainThreadHeldUp(TOO_LATE_MILLIS);
        long lateBind = module.bindGenerationForTesting();
        ShadowLooper looper = ShadowLooper.shadowMainLooper();
        while (rebinds() == 0) {
            assertFalse("the late surface is answered", looper.isIdle());
            looper.runOneTask();
        }
        // Binds there and then, ahead of the bind the late surface posted.
        view.setLensFacing(CameraView.LensFacing.FRONT);
        long lensBind = module.bindGenerationForTesting();
        assertTrue("the lens switch binds", lensBind > lateBind);
        FakeCameraXHost.idle();

        assertTrue("the front camera is bound", FakeCameraXHost.await(
                () -> module.isCameraBoundForTesting() && view.isUsingFrontFacingCamera()));
        FakeCameraXHost.idle();
        assertEquals("the lens switch's bind, and no other",
                lensBind, module.bindGenerationForTesting());
    }

    /** A surface handed over in time is simply handed over. */
    @Test
    public void aSurfaceInTimeDoesNotBindAgain() {
        openWithTheMainThreadHeldUp(1_000);
        long bind = module.bindGenerationForTesting();
        FakeCameraXHost.idle();

        assertTrue("the surface is handed over", FakeCameraXHost.await(
                () -> ShadowFrameSurfaceTexture.bufferSizeOf(view.getSurfaceTexture()) != null));
        assertEquals(0, rebinds());
        assertEquals(bind, module.bindGenerationForTesting());
    }

    /** An open binds again for a late surface once, however often the main thread is held up. */
    @Test
    public void anOpenBindsAgainOnlyOnce() {
        openWithTheMainThreadHeldUp(TOO_LATE_MILLIS);
        long lateBind = module.bindGenerationForTesting();
        holdUpTheMainThreadUntilBound(lateBind, TOO_LATE_MILLIS);
        FakeCameraXHost.idle();

        assertEquals(1, rebinds());
        assertEquals(lateBind + 1, module.bindGenerationForTesting());

        // Opening again is a fresh start, which may bind again once more.
        view.close();
        FakeCameraXHost.idle();
        openWithTheMainThreadHeldUp(TOO_LATE_MILLIS);
        FakeCameraXHost.idle();
        assertEquals(2, rebinds());
    }

    /** A camera closed while its surface waits doesn't bind again. */
    @Test
    public void closingWhileTheSurfaceWaitsBindsNothing() {
        openWithTheMainThreadHeldUp(0);
        view.close();
        ShadowSystemClock.advanceBy(Duration.ofMillis(TOO_LATE_MILLIS));
        FakeCameraXHost.idle();

        assertEquals(0, rebinds());
        assertFalse(module.isCameraBoundForTesting());
    }

    /** Nor does one closed, opened and closed again while the first bind's surface waits. */
    @Test
    public void closingOpeningAndClosingWhileTheSurfaceWaitsBindsNothing() {
        openWithTheMainThreadHeldUp(0);
        view.close();
        view.open();
        view.close();
        ShadowSystemClock.advanceBy(Duration.ofMillis(TOO_LATE_MILLIS));
        FakeCameraXHost.idle();

        assertEquals(0, rebinds());
        assertFalse(module.isCameraBoundForTesting());
    }

    /**
     * One closed and opened again after the first bind's surface is already too late binds once,
     * for the open, and that bind's surface is handed over.
     */
    @Test
    public void reopeningWhileTheSurfaceWaitsBindsOnce() {
        openWithTheMainThreadHeldUp(TOO_LATE_MILLIS);
        long firstBind = module.bindGenerationForTesting();
        view.close();
        view.open();
        FakeCameraXHost.idle();

        assertTrue("the open binds", FakeCameraXHost.await(
                () -> module.bindGenerationForTesting() > firstBind
                        && module.isCameraBoundForTesting()));
        assertTrue("its surface is handed over", FakeCameraXHost.await(
                () -> ShadowFrameSurfaceTexture.bufferSizeOf(view.getSurfaceTexture()) != null));
        assertEquals("the first bind's late surface binds nothing more", 0, rebinds());
    }

    /**
     * A host that goes while the surface waits, as an activity stopping or a fragment's view
     * going does, binds nothing until it is back, and binds then.
     */
    @Test
    public void leavingWhileTheSurfaceWaitsBindsNothingUntilBack() {
        openWithTheMainThreadHeldUp(0);
        host.leave();
        ShadowSystemClock.advanceBy(Duration.ofMillis(TOO_LATE_MILLIS));
        FakeCameraXHost.idle();
        assertFalse("nothing binds while the host is gone", module.isCameraBoundForTesting());

        host.comeBack();
        assertTrue("the camera binds as the host comes back", FakeCameraXHost.awaitBind(module));
        assertTrue("its surface is handed over", FakeCameraXHost.await(
                () -> ShadowFrameSurfaceTexture.bufferSizeOf(view.getSurfaceTexture()) != null));
    }

    /** A view taken off the screen while its surface waits binds nothing. */
    @Test
    public void detachingWhileTheSurfaceWaitsBindsNothing() {
        openWithTheMainThreadHeldUp(0);
        ViewGroup parent = (ViewGroup) view.getParent();
        assertNotNull(parent);
        parent.removeView(view);
        ShadowSystemClock.advanceBy(Duration.ofMillis(TOO_LATE_MILLIS));
        FakeCameraXHost.idle();

        assertEquals(0, rebinds());
        assertFalse(module.isCameraBoundForTesting());
    }

    /**
     * Opens the camera and runs the main looper one task at a time until it has bound, then
     * moves the clock on by {@code heldUpMillis} without running what the bind left queued, which
     * includes CameraX's request for the display surface.
     */
    private void openWithTheMainThreadHeldUp(long heldUpMillis) {
        long bind = module.bindGenerationForTesting();
        view.open();
        holdUpTheMainThreadUntilBound(bind, heldUpMillis);
    }

    /**
     * Runs the main looper one task at a time until a bind after {@code bind} is in place, then
     * moves the clock on by {@code heldUpMillis}.
     */
    private void holdUpTheMainThreadUntilBound(long bind, long heldUpMillis) {
        // The wall clock, because Robolectric's SystemClock stands still while the looper waits.
        long deadline = System.currentTimeMillis() + 10_000;
        ShadowLooper looper = ShadowLooper.shadowMainLooper();
        while (!(module.bindGenerationForTesting() > bind && module.isCameraBoundForTesting())) {
            assertTrue("CameraX should bind against the shadowed camera service",
                    System.currentTimeMillis() < deadline);
            if (looper.isIdle()) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(error);
                }
            } else {
                looper.runOneTask();
            }
        }
        ShadowSystemClock.advanceBy(Duration.ofMillis(heldUpMillis));
    }

    /** How many times the module has bound again for a late surface. */
    private static int rebinds() {
        int count = 0;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if (item.msg != null && item.msg.contains(REBINDS)) count++;
        }
        return count;
    }
}
