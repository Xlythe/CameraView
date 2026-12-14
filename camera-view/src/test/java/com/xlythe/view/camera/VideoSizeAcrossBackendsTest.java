package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.hardware.Camera;
import android.util.Size;

import androidx.annotation.Nullable;
import androidx.camera.core.CameraState;
import androidx.lifecycle.LiveData;

import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.v2.FakeCamera2;
import com.xlythe.view.camera.x.CameraXModule;
import com.xlythe.view.camera.x.FakeCameraXHost;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.ParameterizedRobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * What each backend says a quality records at, for the same camera in the same view.
 *
 * <p>The camera is the fake back camera, with profiles for 480p, 720p and 1080p and no 4K, which
 * the old API reads too, in a 9:16 view held upright. 480p is 4:3, so a recording at LOW that
 * takes the view's shape is cut to it. Every backend gives the camera's size, before that cut,
 * as {@link CameraView#getVideoSize} says, so a settings sheet names each quality the same
 * whichever backend runs it.</p>
 */
@RunWith(ParameterizedRobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class VideoSizeAcrossBackendsTest {
    /** The view's width, held upright. */
    private static final int WIDTH = 1080;

    /** The view's height, held upright. */
    private static final int HEIGHT = 1920;

    /** Each quality's size on this camera, the same on every backend. */
    private static final Map<CameraView.Quality, Size> SIZES =
            new EnumMap<>(CameraView.Quality.class);

    static {
        SIZES.put(CameraView.Quality.MAX, new Size(1920, 1080));
        SIZES.put(CameraView.Quality.HIGH, new Size(1920, 1080));
        SIZES.put(CameraView.Quality.MEDIUM, new Size(1280, 720));
        SIZES.put(CameraView.Quality.LOW, new Size(640, 480));
    }

    /** The backend under test. */
    private final CameraView.Backend mBackend;

    /** The host CameraX's view is attached to, on CameraX; null on the other backends. */
    @Nullable
    private FakeCameraXHost mHost;

    /** The view under test, on {@link #mBackend}. */
    private CameraView mView;

    @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
    public static List<Object[]> backends() {
        return Arrays.asList(new Object[][] {
                {CameraView.Backend.CAMERA2},
                {CameraView.Backend.CAMERA_X},
                {CameraView.Backend.LEGACY}});
    }

    public VideoSizeAcrossBackendsTest(CameraView.Backend backend) {
        mBackend = backend;
    }

    @Before
    public void setUp() {
        Application context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        CameraView.setDefaultBackend(mBackend);
        switch (mBackend) {
            case CAMERA_X:
                // A provider left by an earlier test class describes that test's cameras.
                FakeCameraXHost.shutDownCameraX();
                mHost = new FakeCameraXHost();
                mView = mHost.getCameraView();
                break;
            case LEGACY:
                // The same camera, profiles and all, listed for the old API as well.
                FakeCamera2.addBackAndFrontCameras(context);
                addOldApiCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK, 90);
                addOldApiCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT, 270);
                mView = new CameraView(context);
                mView.layout(0, 0, WIDTH, HEIGHT);
                break;
            default:
                FakeCamera2.addBackAndFrontCameras(context);
                mView = FakeCamera2.laidOutCameraView(context, WIDTH, HEIGHT);
                break;
        }
        assertEquals(mBackend, mView.getBackend());
    }

    @After
    public void tearDown() {
        mView.close();
        switch (mBackend) {
            case CAMERA_X:
                FakeCameraXHost.idle();
                mHost.release();
                // So no later test binds against cameras from this one.
                FakeCameraXHost.shutDownCameraX();
                break;
            case LEGACY:
                ShadowLooper.shadowMainLooper().idle();
                ShadowCamera.clearCameraInfo();
                break;
            default:
                FakeCamera2.idleMainLooper();
                ((FakeCamera2.TestCameraView) mView).release();
                break;
        }
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /**
     * Each quality gives the camera's size for it, the same on every backend: LOW is the
     * camera's 640x480, not the 640x360 its recording is cut to in this view.
     */
    @Test
    public void eachQualityIsTheCamerasSizeBeforeTheCutToTheView() {
        open();

        for (CameraView.Quality quality : CameraView.Quality.values()) {
            assertEquals(quality + " on " + mBackend, SIZES.get(quality),
                    mView.getVideoSize(quality));
        }
    }

    /** Opens the view and waits for its camera to be open. */
    private void open() {
        mView.open();
        switch (mBackend) {
            case CAMERA_X:
                CameraXModule module = ReflectionHelpers.getField(mView, "mCameraModule");
                assertTrue("CameraX should bind against the shadowed camera service",
                        FakeCameraXHost.awaitBind(module));
                assertTrue("the shadowed camera opens", FakeCameraXHost.await(() -> {
                    LiveData<CameraState> state =
                            ReflectionHelpers.getField(module, "mObservedCameraState");
                    return state != null && state.getValue() != null
                            && state.getValue().getType() == CameraState.Type.OPEN;
                }));
                break;
            case LEGACY:
                ShadowLooper.shadowMainLooper().idle();
                break;
            default:
                FakeCamera2.idleMainLooper();
                break;
        }
        assertTrue(mView.isOpen());
    }

    private static void addOldApiCamera(int id, int facing, int orientation) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = orientation;
        // As every camera reports outside the countries that require the sound.
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(id, info);
    }
}
