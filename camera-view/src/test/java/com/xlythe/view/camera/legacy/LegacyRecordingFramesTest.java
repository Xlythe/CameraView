package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;

import androidx.annotation.Nullable;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowCamcorderProfile;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaRecorder;
import org.robolectric.util.ReflectionHelpers;

/**
 * Preview frames after a recording on the old camera API. A recording turns the camera's preview
 * callback off, and the camera restarts its preview as the recorder stops; a callback turned back
 * on after that makes the camera build its streams again, which held the main thread, and the
 * recording's hand-over behind it, for 380 ms on a Pixel 6 Pro.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowListingCamcorderProfile.class,
        LegacyRecordingFramesTest.ShadowStopWatchingMediaRecorder.class})
public class LegacyRecordingFramesTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private TestCameraView cameraView;
    private LegacyCameraModule module;

    /** Supplies the SurfaceTexture a TextureView never produces without a hardware layer. */
    private static class TestCameraView extends CameraView {
        private final SurfaceTexture mSurfaceTexture = new SurfaceTexture(0);

        TestCameraView(Context context) {
            super(context);
        }

        @Override
        public SurfaceTexture getSurfaceTexture() {
            return mSurfaceTexture;
        }

        void release() {
            mSurfaceTexture.release();
        }
    }

    /**
     * A recorder that turns the camera's preview callback off as it starts, as the platform's
     * does, and notes whether it was on again as it was told to stop.
     */
    @Implements(MediaRecorder.class)
    public static class ShadowStopWatchingMediaRecorder extends ShadowMediaRecorder {
        /** The camera being recorded through. */
        @Nullable private static Camera sCamera;

        /** Whether the camera had a preview callback as the recorder was told to stop. */
        @Nullable private static Boolean sCallbackAtStop;

        static void forget() {
            sCamera = null;
            sCallbackAtStop = null;
        }

        @Implementation
        @Override
        protected void setCamera(Camera camera) {
            sCamera = camera;
            super.setCamera(camera);
        }

        @Implementation
        @Override
        protected void start() {
            super.start();
            if (sCamera != null) {
                ReflectionHelpers.setField(Shadows.shadowOf(sCamera), "previewCallback", null);
            }
        }

        @Implementation
        @Override
        protected void stop() {
            sCallbackAtStop = sCamera != null && ReflectionHelpers.getField(
                    Shadows.shadowOf(sCamera), "previewCallback") != null;
            super.stop();
        }
    }

    @Before
    public void setUp() {
        ShadowStopWatchingMediaRecorder.forget();
        Context context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        info.orientation = 90;
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(0, info);
        for (int quality : new int[] {
                CamcorderProfile.QUALITY_LOW,
                CamcorderProfile.QUALITY_HIGH,
                CamcorderProfile.QUALITY_480P,
                CamcorderProfile.QUALITY_720P,
                CamcorderProfile.QUALITY_1080P,
        }) {
            ShadowCamcorderProfile.addProfile(0, quality,
                    ShadowCamcorderProfile.createProfile(30, quality,
                            MediaRecorder.OutputFormat.MPEG_4, MediaRecorder.VideoEncoder.H264,
                            8_000_000, 30, 1280, 720, MediaRecorder.AudioEncoder.AAC, 96_000,
                            44_100, 1));
        }
        cameraView = new TestCameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        module = new LegacyCameraModule(cameraView);
    }

    @After
    public void tearDown() {
        module.close();
        ShadowLooper.shadowMainLooper().idle();
        cameraView.release();
        ShadowCamera.clearCameraInfo();
    }

    /**
     * Something reading preview frames, as detections do, has the callback on again before the
     * recorder stops, so the camera's restart of its preview includes it, and still after.
     */
    @Test
    public void thePreviewCallbackIsBackOnBeforeTheRecorderStops() throws Exception {
        module.open();
        module.setPreviewFrameListener((nv21, width, height, rotation, frontFacing) -> {});
        module.startRecording(folder.newFile("frames.mp4"));
        assertTrue(module.isRecording());

        module.stopRecording();

        assertNotNull("the recorder was told to stop",
                ShadowStopWatchingMediaRecorder.sCallbackAtStop);
        assertTrue("the callback was on as the recorder stopped",
                ShadowStopWatchingMediaRecorder.sCallbackAtStop);
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        assertNotNull("and is on after", ReflectionHelpers.getField(Shadows.shadowOf(camera),
                "previewCallback"));
    }
}
