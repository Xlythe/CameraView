package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.graphics.Rect;
import android.hardware.camera2.CameraCaptureSession;
import android.os.SystemClock;
import android.view.MotionEvent;

import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;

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

/**
 * A tap, or a question about focus, that reaches the module while the Preview it holds isn't
 * bound to CameraX does nothing rather than throw. CameraX's metering point factory reads the
 * Preview's bound stream size and throws {@link IllegalStateException} without one, and a tap
 * reaches it from {@link CameraView#onTouchEvent}, where a throw crashes the app.
 *
 * <p>Each test binds the back camera, then unbinds the Preview through the provider behind the
 * module's back, which is the state CameraX left a tap in on CI.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXUnboundPreviewTest {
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
        view.open();
        module = ReflectionHelpers.getField(view, "mCameraModule");
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
        assertTrue("the preview's surface request sizes its buffers", FakeCameraXHost.await(
                () -> ShadowFrameSurfaceTexture.bufferSizeOf(view.getSurfaceTexture()) != null));
        assertTrue("a bound preview can be focused", view.isFocusSupported());

        Preview preview = ReflectionHelpers.getField(module, "mPreview");
        assertNotNull(preview);
        ProcessCameraProvider provider = ReflectionHelpers.getField(module, "mCameraProvider");
        provider.unbind(preview);
        assertNull("CameraX let the preview go", preview.getResolutionInfo());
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

    @Test
    public void aTapDoesNotThrow() {
        tap(view.getWidth() / 3f, view.getHeight() / 3f);

        assertTrue("the camera stays open", view.isOpen());
    }

    @Test
    public void focusIsNotOffered() {
        assertFalse(view.isFocusSupported());
        assertFalse(module.isSubjectTrackingSupported());
    }

    @Test
    public void aSubjectAreaDoesNotThrow() {
        module.setSubjectArea(new Rect(-100, -100, 100, 100));
        FakeCameraXHost.idle();

        assertTrue("the camera stays open", view.isOpen());
    }

    @Test
    public void aStandingFocusDoesNotThrow() {
        view.setFocusLocked(true);
        view.setMetering(CameraView.Metering.CENTER_WEIGHTED);
        FakeCameraXHost.idle();

        assertTrue("the camera stays open", view.isOpen());
    }

    /**
     * Unbinding the Preview has CameraX replace the camera's session, and it aborts what the old
     * one has in flight. The shadowed session takes that as a camera's does. Robolectric's own
     * throws a NullPointerException there, which CameraX reports as a stream configuration error
     * that fails the camera.
     */
    @Test
    public void aSessionCameraXStopsCanBeAborted() throws Exception {
        assertTrue("CameraX streams through a session", FakeCameraXHost.await(
                () -> ShadowCallbackCameraCaptureSession.getLastSession() != null));
        CameraCaptureSession session = ShadowCallbackCameraCaptureSession.getLastSession();

        session.abortCaptures();
    }

    /** Taps the view as a finger does: down, then up 50 ms later at the same place. */
    private void tap(float x, float y) {
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        view.onTouchEvent(down);
        down.recycle();
        MotionEvent up = MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, x, y, 0);
        view.onTouchEvent(up);
        up.recycle();
        FakeCameraXHost.idle();
    }
}
