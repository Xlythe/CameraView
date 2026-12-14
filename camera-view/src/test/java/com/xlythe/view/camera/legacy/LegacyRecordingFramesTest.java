package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResultRecorder;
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Preview frames after a recording on the old camera API. A recording turns the camera's preview
 * callback off and leaves it off; turning it back on makes the camera build its streams again,
 * which held the main thread for 390 ms on a Pixel 6 Pro, and the recording's file behind it, so
 * it waits until the recording is reported.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowListingCamcorderProfile.class,
        LegacyRecordingFramesTest.ShadowCallbackClearingMediaRecorder.class})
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
     * does, and can refuse to stop, as a recording stopped too soon does.
     */
    @Implements(MediaRecorder.class)
    public static class ShadowCallbackClearingMediaRecorder extends ShadowMediaRecorder {
        /** The camera being recorded through. */
        @Nullable private static Camera sCamera;

        /** Whether stop() throws. */
        private static boolean sStopFails;

        static void forget() {
            sCamera = null;
            sStopFails = false;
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
            if (sStopFails) {
                throw new RuntimeException("stop failed");
            }
            super.stop();
        }
    }

    @Before
    public void setUp() {
        ShadowCallbackClearingMediaRecorder.forget();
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
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
    }

    /** Something reading preview frames gets them back once the recording is reported. */
    @Test
    public void thePreviewCallbackWaitsForTheRecordingToBeReported() throws Exception {
        recordWhileReadingFrames();

        module.stopRecording();
        assertNull("not while the recording is handed over", previewCallback(module));

        module.onVideoReported();
        assertNotNull("back once it is reported", previewCallback(module));
    }

    /** A recording never reported holds the frames back no longer than a file takes. */
    @Test
    public void aRecordingNeverReportedHoldsTheFramesBackOnlySoLong() throws Exception {
        recordWhileReadingFrames();

        module.stopRecording();
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS);

        assertNotNull(previewCallback(module));
    }

    /** A recording that couldn't be finished has nothing to report, and the frames come back. */
    @Test
    public void aRecordingThatCannotStopGivesTheFramesBackAtOnce() throws Exception {
        recordWhileReadingFrames();
        ShadowCallbackClearingMediaRecorder.sStopFails = true;

        module.stopRecording();

        assertNotNull(previewCallback(module));
    }

    /**
     * Through the view, the file reaches its listener before the frames come back, and they
     * come back after.
     */
    @Test
    public void theFileReachesItsListenerBeforeTheFramesComeBack() throws Exception {
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        CameraView view = new CameraView(RuntimeEnvironment.getApplication());
        view.layout(0, 0, 1080, 1920);
        try {
            view.open();
            ShadowLooper.shadowMainLooper().idle();
            assertTrue(view.isOpen());
            LegacyCameraModule viewModule = ReflectionHelpers.getField(view, "mCameraModule");
            viewModule.setPreviewFrameListener(
                    (nv21, width, height, rotation, front, release) -> release.run());
            List<Boolean> framesAtResult = new ArrayList<>();
            CaptureResultRecorder recorder = new CaptureResultRecorder();
            CameraView.OnCaptureResultListener listener = result -> {
                framesAtResult.add(previewCallback(viewModule) != null);
                recorder.onCaptureResult(result);
            };
            view.startRecording(folder.newFile("view.mp4"), listener);
            ShadowLooper.shadowMainLooper().idle();

            view.stopRecording();
            recorder.awaitSuccess();

            assertEquals("the file came first", Collections.singletonList(false), framesAtResult);
            // The frames come back on a post queued behind the result from the thread the result
            // is read on, so they can arrive a moment after it.
            assertTrue("then the frames", awaitFrames(viewModule));
        } finally {
            view.close();
            ShadowLooper.shadowMainLooper().idle();
        }
    }

    /** Opens the camera, reads its preview frames, and starts recording. */
    private void recordWhileReadingFrames() throws Exception {
        module.open();
        module.setPreviewFrameListener(
                (nv21, width, height, rotation, frontFacing, release) -> release.run());
        assertNotNull(previewCallback(module));
        module.startRecording(folder.newFile("frames.mp4"));
        assertTrue(module.isRecording());
        assertNull("the recording turned the callback off", previewCallback(module));
    }

    /** Idles the main looper until the frames are back, for up to five seconds. */
    private static boolean awaitFrames(@NonNull LegacyCameraModule module)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        ShadowLooper.shadowMainLooper().idle();
        while (previewCallback(module) == null) {
            if (System.currentTimeMillis() >= deadline) {
                return false;
            }
            Thread.sleep(10);
            ShadowLooper.shadowMainLooper().idle();
        }
        return true;
    }

    /** The preview callback on a module's camera, or null for none. */
    @Nullable
    private static Camera.PreviewCallback previewCallback(@NonNull LegacyCameraModule module) {
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        return camera == null ? null
                : ReflectionHelpers.getField(Shadows.shadowOf(camera), "previewCallback");
    }
}
