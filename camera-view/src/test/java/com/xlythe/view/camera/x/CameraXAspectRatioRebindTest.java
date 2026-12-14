package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.widget.FrameLayout;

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
 * A new aspect ratio that comes with a resize of the view binds CameraX once, at the new size
 * (#514).
 *
 * <p>CameraX binds again for a new size once a resize settles, so a ratio bound at once, at the
 * old size, costs a capture session that is torn down about half a second later. The tests count
 * binds through the module's bind generation, which every bind moves on by one.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXAspectRatioRebindTest {
    /** Longer than any wait between a ratio and its bind: the settle and its fallback. */
    private static final Duration SETTLED = Duration.ofSeconds(1);

    /** The host the view is attached to. */
    private FakeCameraXHost host;
    /** The view under test, 1080x1920 as the host lays it out. */
    private CameraView view;
    /** The view's CameraX module, whose bind generation counts binds. */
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
        view.open();
        assertTrue("the camera binds", FakeCameraXHost.awaitBind(module));
        // Lets the first layout settle, so nothing but the test's own change is left to bind.
        ShadowLooper.shadowMainLooper().idleFor(SETTLED);
        assertTrue(FakeCameraXHost.awaitBind(module));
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

    /** An app that picks a ratio and then resizes its viewfinder to it gets one bind. */
    @Test
    public void aRatioFollowedByItsResizeBindsOnce() {
        long before = module.bindGenerationForTesting();

        view.setAspectRatio(CameraView.AspectRatio.RATIO_16_9);
        resizeTo(1080, 1920 * 9 / 16);

        assertEquals("one bind, at the new size", before + 1, bindsOnceSettled());
        assertEquals(1920 * 9 / 16, view.getHeight());
    }

    /** An app that resizes its viewfinder and then picks the ratio gets one bind too. */
    @Test
    public void aResizeFollowedByItsRatioBindsOnce() {
        long before = module.bindGenerationForTesting();

        resizeTo(1080, 1080);
        view.setAspectRatio(CameraView.AspectRatio.RATIO_1_1);

        assertEquals("one bind, at the new size", before + 1, bindsOnceSettled());
        assertEquals(1080, view.getHeight());
    }

    /** A ratio with no resize to wait for binds straight away, and once. */
    @Test
    public void aRatioAloneBindsAtOnce() {
        long before = module.bindGenerationForTesting();

        view.setAspectRatio(CameraView.AspectRatio.RATIO_16_9);
        FakeCameraXHost.idle();

        assertEquals("no wait for a resize that isn't coming",
                before + 1, module.bindGenerationForTesting());
        assertEquals(before + 1, bindsOnceSettled());
    }

    /**
     * A layout pass asked for beside the ratio that leaves the view's bounds as they were brings
     * no settle, and the ratio is bound all the same.
     */
    @Test
    public void aLayoutThatKeepsTheBoundsStillBindsTheRatio() {
        long before = module.bindGenerationForTesting();

        view.requestLayout();
        view.setAspectRatio(CameraView.AspectRatio.RATIO_16_9);

        assertEquals("the ratio is bound", before + 1, bindsOnceSettled());
    }

    /** Gives the view a new size, as an app's layout change does. */
    private void resizeTo(int width, int height) {
        view.setLayoutParams(new FrameLayout.LayoutParams(width, height));
    }

    /** Lets every layout pass, settle and bind run, and returns the bind generation then. */
    private long bindsOnceSettled() {
        ShadowLooper.shadowMainLooper().idleFor(SETTLED);
        assertTrue("the camera is bound", FakeCameraXHost.awaitBind(module));
        ShadowLooper.shadowMainLooper().idleFor(SETTLED);
        assertTrue(FakeCameraXHost.awaitBind(module));
        return module.bindGenerationForTesting();
    }
}
