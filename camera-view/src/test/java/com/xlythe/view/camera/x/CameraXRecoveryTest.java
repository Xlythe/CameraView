package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;

import androidx.camera.core.CameraState;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;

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
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.time.Duration;

/**
 * A bound CameraX camera that reports a fatal error and opens again isn't failed (#540).
 *
 * <p>CameraX reports a camera that took too long to open as {@code ERROR_CAMERA_FATAL_ERROR},
 * which it documents as an error it doesn't recover from, and then opens the camera again for the
 * same use cases. Failing on the error fails a camera that opens a moment later. Each test binds
 * the back camera against the shadowed camera service, waits for it to open, then hands the
 * module's own observer the states that an API 37 emulator reported with its camera HALs
 * stopped.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXRecoveryTest {
    /** The fatal error an open that times out is reported as, while CameraX closes the camera. */
    private static final CameraState FATAL_WHILE_CLOSING = CameraState.create(
            CameraState.Type.CLOSING,
            CameraState.StateError.create(CameraState.ERROR_CAMERA_FATAL_ERROR));

    /** The same error, as CameraX waits 700 ms to open the camera again. */
    private static final CameraState FATAL_WHILE_PENDING = CameraState.create(
            CameraState.Type.PENDING_OPEN,
            CameraState.StateError.create(CameraState.ERROR_CAMERA_FATAL_ERROR));

    /** The camera opening again. */
    private static final CameraState OPENING = CameraState.create(CameraState.Type.OPENING);

    /** The camera open again. */
    private static final CameraState OPEN = CameraState.create(CameraState.Type.OPEN);

    private FakeCameraXHost host;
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
        CameraView view = host.getCameraView();
        assertEquals(CameraView.Backend.CAMERA_X, view.getBackend());
        view.open();
        module = ReflectionHelpers.getField(view, "mCameraModule");
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
        boolean opened = FakeCameraXHost.await(
                () -> observedState() != null && observedState().getType() == CameraState.Type.OPEN);
        assertTrue("the shadowed camera opens, but is " + observedState(), opened);
        assertFalse(hasFailed());
    }

    /** The bound camera's state, as CameraX last reported it. */
    private CameraState observedState() {
        LiveData<CameraState> state = ReflectionHelpers.getField(module, "mObservedCameraState");
        return state == null ? null : state.getValue();
    }

    @After
    public void tearDown() {
        if (host != null) {
            host.getCameraView().close();
            FakeCameraXHost.idle();
            host.release();
        }
        // So no later test, in this class or another, binds against cameras from this one.
        FakeCameraXHost.shutDownCameraX();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** The camera opening again ends the recovery: nothing is reported, then or later. */
    @Test
    public void aCameraThatOpensAgainHasNotFailed() {
        report(FATAL_WHILE_CLOSING);
        report(FATAL_WHILE_PENDING);
        assertFalse("CameraX is opening the camera again", hasFailed());
        report(OPENING);
        report(OPEN);
        idleFor(CameraRecovery.DEADLINE_MILLIS + 1_000);

        assertFalse(hasFailed());
        assertTrue("the camera is still the view's", host.getCameraView().isOpen());
    }

    /**
     * Another open that fails during the recovery is part of it; the camera opening after both
     * ends it.
     */
    @Test
    public void aCameraThatOpensOnTheSecondTryHasNotFailed() {
        report(FATAL_WHILE_CLOSING);
        report(FATAL_WHILE_PENDING);
        report(OPENING);
        idleFor(5_700);
        report(FATAL_WHILE_CLOSING);
        report(FATAL_WHILE_PENDING);
        report(OPENING);
        report(OPEN);
        idleFor(CameraRecovery.DEADLINE_MILLIS + 1_000);

        assertFalse(hasFailed());
    }

    /** A camera that doesn't open again fails at the deadline, counted from the first error. */
    @Test
    public void aCameraThatDoesNotOpenAgainFailsAtTheDeadline() {
        report(FATAL_WHILE_CLOSING);
        report(FATAL_WHILE_PENDING);
        report(OPENING);
        idleFor(CameraRecovery.DEADLINE_MILLIS - 5_000);
        report(FATAL_WHILE_CLOSING);
        report(FATAL_WHILE_PENDING);
        idleFor(4_000);
        assertFalse("the deadline hasn't passed", hasFailed());

        idleFor(2_000);
        assertTrue(hasFailed());
    }

    /** A camera that closes during the recovery has been given up on, and fails at once. */
    @Test
    public void aCameraThatClosesDuringTheRecoveryFailsAtOnce() {
        report(FATAL_WHILE_CLOSING);
        report(FATAL_WHILE_PENDING);
        report(CameraState.create(CameraState.Type.CLOSED));

        assertTrue(hasFailed());
    }

    /** Errors that CameraX doesn't recover from fail at once, as before. */
    @Test
    public void aStreamConfigurationErrorFailsAtOnce() {
        report(CameraState.create(CameraState.Type.CLOSING,
                CameraState.StateError.create(CameraState.ERROR_STREAM_CONFIG)));

        assertTrue(hasFailed());
    }

    /** A recovery the app closes the camera during fails nothing once the camera is closed. */
    @Test
    public void closingDuringTheRecoveryFailsNothing() {
        report(FATAL_WHILE_CLOSING);
        host.getCameraView().close();
        FakeCameraXHost.idle();
        idleFor(CameraRecovery.DEADLINE_MILLIS + 1_000);

        assertFalse(hasFailed());
        assertNull("no recovery deadline is left posted",
                ReflectionHelpers.getField(module, "mRecoveryDeadline"));
    }

    /**
     * Opening again during a recovery binds afresh, and the earlier recovery's deadline fails
     * nothing.
     */
    @Test
    public void closingAndOpeningDuringTheRecoveryFailsNothing() {
        report(FATAL_WHILE_CLOSING);
        CameraView view = host.getCameraView();
        view.close();
        FakeCameraXHost.idle();
        view.open();
        assertTrue("the camera binds again", FakeCameraXHost.awaitBind(module));
        idleFor(CameraRecovery.DEADLINE_MILLIS + 1_000);

        assertFalse(hasFailed());
    }

    /** A fatal error after a recovery starts another, rather than failing or being ignored. */
    @Test
    public void aFatalErrorAfterARecoveryStartsAnother() {
        report(FATAL_WHILE_CLOSING);
        report(OPENING);
        report(OPEN);
        report(FATAL_WHILE_CLOSING);
        assertFalse("CameraX is opening the camera again", hasFailed());

        idleFor(CameraRecovery.DEADLINE_MILLIS + 1_000);
        assertTrue("the second recovery has its own deadline", hasFailed());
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

    /** Runs the main looper's clock forward, which is where the deadline is posted. */
    private static void idleFor(long millis) {
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(millis));
    }

    /** Whether the module failed its camera and told the view. */
    private boolean hasFailed() {
        boolean moduleFailed = ReflectionHelpers.getField(module, "mCriticalCameraFailure");
        Object viewError = ReflectionHelpers.getField(host.getCameraView(), "mOpenError");
        assertEquals("the module and the view agree", moduleFailed, viewError != null);
        return moduleFailed;
    }
}
