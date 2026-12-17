package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.hardware.camera2.CameraAccessException;

import androidx.annotation.Nullable;
import androidx.camera.core.CameraState;
import androidx.lifecycle.LiveData;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowHeldCameraManager;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;
import com.xlythe.view.camera.v2.FakeArTracker;
import com.xlythe.view.camera.x.CameraXModule;
import com.xlythe.view.camera.x.FakeCameraXHost;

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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * AR takes the camera from CameraX only once CameraX's own open of it has come through. CameraX
 * opens cameras on a queue of its own, and an open still queued there when its use cases are
 * unbound goes ahead anyway, taking the camera back from AR: on a Galaxy S25 Ultra, AR entered
 * straight after a switch from the front lens to the back ended within 0.5 s, before its first
 * frame, as CameraX's queued open of the back lens came through behind the front lens's close.
 *
 * <p>Here the camera service refuses every open while another client holds the camera, so
 * CameraX's open stays on its way, retried, until the test lets the camera go.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowHeldCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class, ShadowRecordingGles20.class})
public class CameraXArHandoverTest {
    /** How long CameraX's open is waited for before AR takes the camera anyway. */
    private static final long SETTLE_DEADLINE_MILLIS = 3_000;

    /** The host the view is attached to. */
    private FakeCameraXHost host;
    /** The view under test. */
    private CameraView view;
    /** The view's CameraX module. */
    private CameraXModule module;
    /** ARCore, as AR's module sees it. */
    private FakeArTracker tracker;
    /** The factory AR's module came from before the test. */
    private CameraView.ArModuleFactory original;
    /** Whether the view was handing the camera between modules at each close it reported. */
    private final List<Boolean> closesWhileSwitching = new ArrayList<>();

    @Before
    public void setUp() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowHeldCameraManager.reset();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
        // A provider left by an earlier test class describes that test's cameras and display.
        FakeCameraXHost.shutDownCameraX();
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
        host = new FakeCameraXHost();
        view = host.getCameraView();
        assertEquals(CameraView.Backend.CAMERA_X, view.getBackend());
        module = ReflectionHelpers.getField(view, "mCameraModule");
        view.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
            @Override
            public void onCameraOpened() {}

            @Override
            public void onCameraClosed() {
                closesWhileSwitching.add(view.isSwitchingCameraModules());
            }
        });
        original = CameraView.sArModuleFactory;
        tracker = new FakeArTracker();
        CameraView.sArModuleFactory = arView -> FakeArTracker.module(arView, tracker);
    }

    @After
    public void tearDown() {
        CameraView.sArModuleFactory = original;
        ShadowHeldCameraManager.reset();
        if (host != null) {
            view.exitAr();
            view.close();
            FakeCameraXHost.idle();
            host.release();
        }
        // So no later test, in this class or another, binds against cameras from this one.
        FakeCameraXHost.shutDownCameraX();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /**
     * AR entered while CameraX is still opening the camera waits for that open, and takes the
     * camera over once it has come through, as one change of hands.
     */
    @Test
    public void arWaitsForCameraXsOpenBeforeTakingTheCamera() throws CameraAccessException {
        openHeld();

        assertTrue(view.enterAr(tracking -> {}));
        FakeCameraXHost.idle();

        assertTrue(view.isInAr());
        assertFalse("AR doesn't open the camera while CameraX's open is on its way",
                tracker.deviceWrapped);
        assertSame("CameraX keeps the camera meanwhile", module, currentModule());
        assertTrue("AR's depth is known before it takes over", view.isArDepthSupported());

        ShadowHeldCameraManager.letGo(RuntimeEnvironment.getApplication());
        assertTrue("CameraX opens the camera once it is let go, but it is " + observedState(),
                FakeCameraXHost.await(() -> isOpen(observedState()) || tracker.deviceWrapped));
        assertTrue("AR takes the camera over once CameraX's open is through",
                FakeCameraXHost.await(() -> tracker.deviceWrapped));
        assertFalse("CameraX has let the camera go", module == currentModule());
        assertEquals("the close was part of the change of hands", Collections.singletonList(true),
                closesWhileSwitching);
    }

    /** AR left before it took the camera over leaves the camera with CameraX. */
    @Test
    public void arLeftBeforeItTakesOverLeavesCameraXTheCamera() throws CameraAccessException {
        openHeld();
        assertTrue(view.enterAr(tracking -> {}));
        FakeCameraXHost.idle();

        view.exitAr();
        assertFalse(view.isInAr());
        assertEquals("AR's session is closed", 1, tracker.closeCount());

        ShadowHeldCameraManager.letGo(RuntimeEnvironment.getApplication());
        assertTrue("CameraX opens the camera, but it is " + observedState(),
                FakeCameraXHost.await(() -> isOpen(observedState())));
        idleFor(SETTLE_DEADLINE_MILLIS);
        assertFalse("AR never opens the camera", tracker.deviceWrapped);
        assertSame(module, currentModule());
        assertTrue(closesWhileSwitching.isEmpty());
    }

    /**
     * A camera CameraX never manages to open, given up on as busy, ends the wait, so AR's module
     * takes the camera's place rather than waiting on it for good.
     */
    @Test
    public void aCameraCameraXGivesUpOnEndsTheWait() {
        openHeld();
        assertTrue(view.enterAr(tracking -> {}));
        FakeCameraXHost.idle();
        assertSame(module, currentModule());

        idleFor(SETTLE_DEADLINE_MILLIS);

        assertTrue(view.isInAr());
        assertFalse("AR's module has the camera's place", module == currentModule());
    }

    /** With CameraX's camera already open, AR takes it over at once, as before. */
    @Test
    public void arTakesAnOpenCameraAtOnce() {
        view.open();
        assertTrue(FakeCameraXHost.awaitBind(module));
        assertTrue("the camera opens, but is " + observedState(),
                FakeCameraXHost.await(() -> isOpen(observedState())));

        assertTrue(view.enterAr(tracking -> {}));

        assertFalse("AR has the camera", module == currentModule());
        assertTrue(FakeCameraXHost.await(() -> tracker.deviceWrapped));
    }

    /**
     * Opens the view while another client holds the camera, and waits until CameraX is retrying
     * its open, as it does from its first refusal.
     */
    private void openHeld() {
        ShadowHeldCameraManager.hold();
        view.open();
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
        assertTrue("the open was refused",
                FakeCameraXHost.await(() -> ShadowHeldCameraManager.refusals() > 0));
        assertFalse(isOpen(observedState()));
    }

    /** The module running the camera now. */
    private ICameraModule currentModule() {
        return ReflectionHelpers.getField(view, "mCameraModule");
    }

    /** The bound camera's state, as CameraX last reported it. */
    @Nullable
    private CameraState observedState() {
        LiveData<CameraState> state = ReflectionHelpers.getField(module, "mObservedCameraState");
        return state == null ? null : state.getValue();
    }

    private static boolean isOpen(@Nullable CameraState state) {
        return state != null && state.getType() == CameraState.Type.OPEN;
    }

    /** Runs the main looper's clock forward, which is where the wait is counted. */
    private static void idleFor(long millis) {
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(millis));
        FakeCameraXHost.idle();
    }
}
