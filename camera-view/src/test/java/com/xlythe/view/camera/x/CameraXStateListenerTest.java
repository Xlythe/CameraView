package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.hardware.camera2.CameraCaptureSession;

import androidx.camera.core.CameraState;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;

import com.xlythe.view.camera.CameraStateRecorder;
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
import org.robolectric.util.ReflectionHelpers;

import java.util.Arrays;

/**
 * When a CameraX view tells its listener that the preview started, and that the camera failed.
 *
 * <p>The back camera is bound against the shadowed camera service, whose session reports each
 * capture. Frames are handed to the view's TextureView, and camera states to the module's own
 * observer, as CameraX hands them.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXStateListenerTest {
    /** The host the view is attached to. */
    private FakeCameraXHost host;
    /** The view under test. */
    private CameraView view;
    /** The view's CameraX module. */
    private CameraXModule module;
    /** What the view tells its listener. */
    private final CameraStateRecorder states = new CameraStateRecorder();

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
        view.setOnCameraStateChangedListener(states);
        module = ReflectionHelpers.getField(view, "mCameraModule");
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

    /** The first frame after the camera binds is told once, after the open. */
    @Test
    public void theFirstFrameIsToldOnce() {
        open();
        assertEquals("no frame has reached the view", 0, states.previewStarts());

        CameraStateRecorder.showFrame(view);
        CameraStateRecorder.showFrame(view);

        assertEquals(Arrays.asList("opened", "preview"), states.events());
    }

    /** A frame from the other lens, after a switch, is told again. */
    @Test
    public void aLensSwitchIsToldAgain() {
        open();
        CameraStateRecorder.showFrame(view);
        long before = module.bindGenerationForTesting();

        view.toggleCamera();
        assertTrue("the front camera binds", FakeCameraXHost.await(() ->
                module.bindGenerationForTesting() > before && module.isCameraBoundForTesting()));
        assertEquals(CameraView.LensFacing.FRONT, view.getLensFacing());
        assertEquals("the front lens has shown nothing yet", 1, states.previewStarts());
        awaitStreaming();
        CameraStateRecorder.showFrame(view);
        CameraStateRecorder.showFrame(view);

        assertEquals(2, states.previewStarts());
    }

    /**
     * CameraX binds the other camera while the last one streams on into the view until it closes.
     * Those frames are not the new lens's, so the switch is told with the first frame shown once
     * the new camera captures.
     */
    @Test
    public void theLastLensFramesAfterASwitchAreNotTold() {
        open();
        CameraStateRecorder.showFrame(view);
        long before = module.bindGenerationForTesting();
        CameraCaptureSession backSession = ShadowCallbackCameraCaptureSession.getLastSession();
        // The front camera reports no capture until the test lets it, as one still opening does.
        ShadowCallbackCameraCaptureSession.setDeliverCallbacks(false);

        view.toggleCamera();
        assertTrue("the front camera binds", FakeCameraXHost.await(() ->
                module.bindGenerationForTesting() > before && module.isCameraBoundForTesting()));
        assertTrue("the front camera's session starts", FakeCameraXHost.await(() ->
                ShadowCallbackCameraCaptureSession.getLastSession() != backSession));
        // The back camera's last frames, still reaching the view.
        CameraStateRecorder.showFrame(view);
        CameraStateRecorder.showFrame(view);
        assertEquals("the back camera's frames are not the front's", 1, states.previewStarts());

        ShadowCallbackCameraCaptureSession.setDeliverCallbacks(true);
        ShadowCallbackCameraCaptureSession.deliverRepeatingFrame();
        assertTrue("the front camera's frames are told", FakeCameraXHost.await(() -> {
            CameraStateRecorder.showFrame(view);
            return states.previewStarts() == 2;
        }));
        CameraStateRecorder.showFrame(view);

        assertEquals(2, states.previewStarts());
    }

    /**
     * A rebind on the same lens, here for a new aspect ratio, keeps the preview it had, so it is
     * not told again.
     */
    @Test
    public void aRebindOnTheSameLensIsNotToldAgain() {
        open();
        CameraStateRecorder.showFrame(view);
        long before = module.bindGenerationForTesting();

        view.setAspectRatio(CameraView.AspectRatio.RATIO_16_9);
        assertTrue("the camera binds again", FakeCameraXHost.await(() ->
                module.bindGenerationForTesting() > before && module.isCameraBoundForTesting()));
        CameraStateRecorder.showFrame(view);

        assertEquals(1, states.previewStarts());
    }

    /** A camera closed and opened again is told again, once it shows a frame. */
    @Test
    public void reopeningIsToldAgain() {
        open();
        CameraStateRecorder.showFrame(view);
        view.close();
        FakeCameraXHost.idle();
        CameraStateRecorder.showFrame(view);

        open();
        CameraStateRecorder.showFrame(view);

        assertEquals(Arrays.asList("opened", "preview", "closed", "opened", "preview"),
                states.events());
    }

    /**
     * A critical error is told once, and a second one before the camera is opened again is not
     * told: the camera has already failed.
     */
    @Test
    public void aCriticalErrorIsToldOnce() {
        open();
        CameraStateRecorder.showFrame(view);

        report(CameraState.create(CameraState.Type.CLOSING,
                CameraState.StateError.create(CameraState.ERROR_STREAM_CONFIG)),
                CameraState.create(CameraState.Type.CLOSED,
                CameraState.StateError.create(CameraState.ERROR_CAMERA_DISABLED)));
        CameraStateRecorder.showFrame(view);

        assertFalse(view.isOpen());
        assertEquals(Arrays.asList("opened", "preview", "error"), states.events());
    }

    /** Opens the view and waits for CameraX to bind and open the camera. */
    private void open() {
        view.open();
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
        assertTrue("the shadowed camera opens", FakeCameraXHost.await(() -> {
            CameraState state = observedState();
            return state != null && state.getType() == CameraState.Type.OPEN;
        }));
        assertTrue(view.isOpen());
        awaitStreaming();
    }

    /**
     * Waits for the bound camera's first capture to reach the module, from which on the frames
     * shown are that camera's.
     */
    private void awaitStreaming() {
        assertTrue("the camera captures for the preview",
                FakeCameraXHost.await(module::isPreviewStreaming));
    }

    /** The bound camera's state, as CameraX last reported it. */
    private CameraState observedState() {
        LiveData<CameraState> state = ReflectionHelpers.getField(module, "mObservedCameraState");
        return state == null ? null : state.getValue();
    }

    /**
     * Hands the module's observer states, as CameraX would on the main thread. The observer is
     * first taken off the shadowed camera's own states, so none of them land in the middle.
     */
    private void report(CameraState... states) {
        Observer<CameraState> observer = ReflectionHelpers.getField(module, "mCameraStateObserver");
        assertNotNull("the bound camera's state is observed", observer);
        LiveData<CameraState> source = ReflectionHelpers.getField(module, "mObservedCameraState");
        assertNotNull(source);
        source.removeObserver(observer);
        for (CameraState state : states) {
            observer.onChanged(state);
            FakeCameraXHost.idle();
        }
    }
}
