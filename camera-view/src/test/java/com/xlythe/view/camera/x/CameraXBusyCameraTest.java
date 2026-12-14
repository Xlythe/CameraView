package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.hardware.camera2.CameraAccessException;

import androidx.annotation.Nullable;
import androidx.camera.core.CameraState;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;

import com.xlythe.view.camera.BusyCameraRetry;
import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowHeldCameraManager;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;

/**
 * A CameraX camera another client holds is reported busy once it has been held for the busy
 * window, as Camera2 and the old API report it, and one let go within the window opens with
 * nothing reported (#634).
 *
 * <p>The back camera is bound against the shadowed camera service, which refuses every open as a
 * camera in use while it is held. CameraX's own retries run as they do on a device, so the states
 * the module acts on are the ones CameraX reports. The window is counted on the main looper's
 * clock, which only the tests move.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowHeldCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXBusyCameraTest {
    /** The host the view is attached to. */
    private FakeCameraXHost host;
    /** The view under test. */
    private CameraView view;
    /** The view's CameraX module. */
    private CameraXModule module;

    @Before
    public void setUp() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowHeldCameraManager.reset();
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
    }

    @After
    public void tearDown() {
        ShadowHeldCameraManager.reset();
        if (host != null) {
            view.close();
            FakeCameraXHost.idle();
            host.release();
        }
        // So no later test, in this class or another, binds against cameras from this one.
        FakeCameraXHost.shutDownCameraX();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** A camera held for the whole window is reported busy, and let go so CameraX stops. */
    @Test
    public void aCameraHeldThroughoutIsReportedBusy() {
        openHeld();
        assertNull("the window hasn't run out", openError());

        idleFor(BusyCameraRetry.WINDOW_MILLIS);

        CameraError error = openError();
        assertTrue("reported busy, but was " + error, error instanceof CameraError.CameraBusy);
        assertFalse(view.isOpen());
        assertFalse("the camera is let go, so CameraX stops waiting for it",
                module.isCameraBoundForTesting());
    }

    /**
     * A camera let go within the window, as one changing hands is, opens through CameraX's own
     * retries, and the window it started fails nothing.
     */
    @Test
    public void aCameraLetGoWithinTheWindowOpens() throws CameraAccessException {
        openHeld();
        idleFor(BusyCameraRetry.WINDOW_MILLIS / 2);

        ShadowHeldCameraManager.letGo(RuntimeEnvironment.getApplication());
        assertTrue("CameraX opens the camera once it is let go, but it is " + observedState(),
                FakeCameraXHost.await(() -> isOpenAndWell(observedState())));
        idleFor(BusyCameraRetry.WINDOW_MILLIS);

        assertNull(openError());
        assertTrue(view.isOpen());
        assertTrue(module.isCameraBoundForTesting());
    }

    /** A camera reported busy opens again once it is free and the view is opened again. */
    @Test
    public void aCameraReportedBusyOpensAgainOnceFree() throws CameraAccessException {
        openHeld();
        idleFor(BusyCameraRetry.WINDOW_MILLIS);
        assertTrue(openError() instanceof CameraError.CameraBusy);

        ShadowHeldCameraManager.letGo(RuntimeEnvironment.getApplication());
        view.open();

        assertTrue("the camera binds again", FakeCameraXHost.awaitBind(module));
        assertTrue("the camera opens, but is " + observedState(),
                FakeCameraXHost.await(() -> isOpenAndWell(observedState())));
        assertTrue(view.isOpen());
        assertNull("the open starts afresh", openError());
    }

    /** A view closed during the window lets its camera go, and nothing fails afterwards. */
    @Test
    public void closingDuringTheWindowFailsNothing() {
        openHeld();

        view.close();
        FakeCameraXHost.idle();
        idleFor(BusyCameraRetry.WINDOW_MILLIS + 1_000);

        assertNull(openError());
        assertNull("no busy deadline is left posted",
                ReflectionHelpers.getField(module, "mBusyDeadline"));
    }

    /** Too many cameras open is a busy camera too. */
    @Test
    public void tooManyCamerasOpenIsReportedBusy() {
        openWell();

        report(busy(CameraState.ERROR_MAX_CAMERAS_IN_USE));
        idleFor(BusyCameraRetry.WINDOW_MILLIS);

        CameraError error = openError();
        assertTrue("reported busy, but was " + error, error instanceof CameraError.CameraBusy);
    }

    /**
     * A camera that opens ends the window, so being busy again afterwards, as a camera another
     * app takes back is, gets a whole window of its own.
     */
    @Test
    public void aCameraBusyAgainAfterOpeningGetsAWholeWindow() {
        openWell();

        report(busy(CameraState.ERROR_CAMERA_IN_USE));
        idleFor(BusyCameraRetry.WINDOW_MILLIS - 500);
        report(CameraState.create(CameraState.Type.OPEN));
        report(busy(CameraState.ERROR_CAMERA_IN_USE));
        idleFor(BusyCameraRetry.WINDOW_MILLIS - 500);
        assertNull("the second window hasn't run out", openError());

        idleFor(1_000);
        assertTrue(openError() instanceof CameraError.CameraBusy);
    }

    /**
     * Opens the view while another client holds the camera, and waits until CameraX reports it
     * busy, which it does from its second refused open.
     */
    private void openHeld() {
        ShadowHeldCameraManager.hold();
        view.open();
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
        assertTrue("CameraX reports the camera busy, but it is " + observedState(),
                FakeCameraXHost.await(() -> isBusy(observedState())));
        assertTrue("the open was refused", ShadowHeldCameraManager.refusals() > 0);
    }

    /** Opens the view on a camera nobody else holds, and waits for CameraX to open it. */
    private void openWell() {
        view.open();
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
        assertTrue("the shadowed camera opens, but is " + observedState(),
                FakeCameraXHost.await(() -> isOpenAndWell(observedState())));
        assertTrue(view.isOpen());
    }

    /** The bound camera's state, as CameraX last reported it. */
    @Nullable
    private CameraState observedState() {
        LiveData<CameraState> state = ReflectionHelpers.getField(module, "mObservedCameraState");
        return state == null ? null : state.getValue();
    }

    /** Why the view last failed to open, or null if it hasn't since it last began opening. */
    @Nullable
    private CameraError openError() {
        return ReflectionHelpers.getField(view, "mOpenError");
    }

    /**
     * Hands the module's observer a state, as CameraX would on the main thread. The observer is
     * first taken off the shadowed camera's own states, so none of them land in the middle of
     * the ones handed over here.
     */
    private void report(CameraState state) {
        Observer<CameraState> observer = ReflectionHelpers.getField(module, "mCameraStateObserver");
        assertNotNull("the bound camera's state is observed", observer);
        LiveData<CameraState> source = ReflectionHelpers.getField(module, "mObservedCameraState");
        assertNotNull(source);
        source.removeObserver(observer);
        observer.onChanged(state);
        FakeCameraXHost.idle();
    }

    /** A camera CameraX is opening again after a refusal with the given busy error. */
    private static CameraState busy(int code) {
        return CameraState.create(CameraState.Type.OPENING, CameraState.StateError.create(code));
    }

    private static boolean isBusy(@Nullable CameraState state) {
        return state != null && state.getError() != null
                && (state.getError().getCode() == CameraState.ERROR_CAMERA_IN_USE
                || state.getError().getCode() == CameraState.ERROR_MAX_CAMERAS_IN_USE);
    }

    private static boolean isOpenAndWell(@Nullable CameraState state) {
        return state != null && state.getType() == CameraState.Type.OPEN
                && state.getError() == null;
    }

    /** Runs the main looper's clock forward, which is where the window is counted. */
    private static void idleFor(long millis) {
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(millis));
    }
}
