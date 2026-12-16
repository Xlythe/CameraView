package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.util.Size;

import androidx.camera.core.CameraState;
import androidx.camera.core.ResolutionInfo;
import androidx.camera.video.Quality;
import androidx.camera.video.Recorder;
import androidx.camera.video.VideoCapture;
import androidx.lifecycle.LiveData;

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
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.util.Arrays;

/**
 * What a CameraX view says each quality records at, against the resolution CameraX then binds
 * the recording at.
 *
 * <p>The fake cameras have profiles for 480p, 720p and 1080p and no 4K, so MAX and HIGH come to
 * the same size. A time-lapse records, since it needs no microphone.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXVideoSizeTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The host the view is attached to. */
    private FakeCameraXHost host;
    /** The view under test. */
    private CameraView view;
    /** The view's CameraX module. */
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

    /** A camera that is not open has no size to give. */
    @Test
    public void aClosedCameraHasNoSize() {
        assertNull(view.getVideoSize(CameraView.Quality.HIGH));
    }

    /** Each quality's size is the resolution CameraX then binds the recording at. */
    @Test
    public void eachQualityIsTheSizeItRecordsAt() throws Exception {
        open();

        assertEquals(new Size(1920, 1080), recordedAt(CameraView.Quality.MAX));
        assertEquals(new Size(1920, 1080), recordedAt(CameraView.Quality.HIGH));
        assertEquals(new Size(1280, 720), recordedAt(CameraView.Quality.MEDIUM));
        assertEquals(new Size(640, 480), recordedAt(CameraView.Quality.LOW));
    }

    /** Qualities that give the same size here say so, so a picker shows one of them. */
    @Test
    public void qualitiesThatRecordAlikeHaveEqualSizes() {
        open();

        assertNotNull(view.getVideoSize(CameraView.Quality.HIGH));
        assertEquals(view.getVideoSize(CameraView.Quality.HIGH),
                view.getVideoSize(CameraView.Quality.MAX));
        assertNotEquals(view.getVideoSize(CameraView.Quality.HIGH),
                view.getVideoSize(CameraView.Quality.MEDIUM));
    }

    /**
     * A 4:3 shape takes the camera's own 4:3 size in the quality's span, stepping down where it
     * has none, as CameraX binds it: this camera's only 4:3 size is 640x480.
     */
    @Test
    public void aShapeAskedForNarrowsTheSize() throws Exception {
        view.setAspectRatio(CameraView.AspectRatio.RATIO_4_3);
        open();

        assertEquals(new Size(640, 480), recordedAt(CameraView.Quality.HIGH));
        assertEquals(new Size(640, 480), recordedAt(CameraView.Quality.LOW));
    }

    /** A selector tries its own qualities, then each lower one, then each higher one. */
    @Test
    public void theSelectorFallsBackDownThenUp() {
        assertEquals(Arrays.asList(Quality.HD, Quality.SD, Quality.FHD, Quality.QHD,
                Quality.UHD), CameraXModule.selectorOrder(
                        CameraXModule.videoQualityPriority(CameraView.Quality.MEDIUM)));
    }

    /** Opens the view and waits for CameraX to bind and open the camera. */
    private void open() {
        view.open();
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
        assertTrue("the shadowed camera opens", FakeCameraXHost.await(() -> {
            LiveData<CameraState> state =
                    ReflectionHelpers.getField(module, "mObservedCameraState");
            return state != null && state.getValue() != null
                    && state.getValue().getType() == CameraState.Type.OPEN;
        }));
        assertTrue(view.isOpen());
    }

    /**
     * Asks the view for a quality's size, then records at that quality and checks that CameraX
     * binds the recording at the same resolution.
     *
     * @return the size the view gave
     */
    private Size recordedAt(CameraView.Quality quality) throws Exception {
        Size said = view.getVideoSize(quality);
        view.setQuality(quality);
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
                Manifest.permission.RECORD_AUDIO);
        FakeCameraXHost.idle();
        view.startRecording(folder.newFile(quality + ".mp4"));
        assertTrue("the recording binds", FakeCameraXHost.await(() -> {
            VideoCapture<Recorder> capture = ReflectionHelpers.getField(module, "mVideoCapture");
            return capture != null && capture.getResolutionInfo() != null;
        }));
        VideoCapture<Recorder> capture = ReflectionHelpers.getField(module, "mVideoCapture");
        ResolutionInfo info = capture.getResolutionInfo();
        assertNotNull(info);
        Size bound = info.getResolution();
        view.stopRecording();
        FakeCameraXHost.await(() -> !view.isRecording());
        FakeCameraXHost.idle();
        assertEquals("what " + quality + " was said to record at", bound, said);
        return said;
    }
}
