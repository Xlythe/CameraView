package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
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
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCamcorderProfile;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaRecorder;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.List;

/**
 * The preview size a recording starts at on the old camera API. A camera that lists no video
 * sizes records its preview frames, so its preview has to be at the recording's size when the
 * recorder takes the camera, and the size may only change while the preview is stopped. The
 * API 21 and 22 emulators' cameras are such cameras: left at another size, their recordings got
 * no frames or crashed the media server.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 21, shadows = {
        ShadowAvailableTextureView.class,
        ShadowListingCamcorderProfile.class,
        LegacyRecordingPreviewSizeTest.ShadowSizeCheckingCamera.class,
        LegacyRecordingPreviewSizeTest.ShadowCameraReadingMediaRecorder.class})
public class LegacyRecordingPreviewSizeTest {
    /** The camera's id, its sensor a quarter turn from the portrait display. */
    private static final int BACK = 0;

    /** The sizes the camera previews and takes pictures at, as the API 22 emulator's front lens. */
    private static final int[][] SIZES = {{640, 480}, {352, 288}, {320, 240}};

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private TestCameraView cameraView;
    private LegacyCameraModule module;

    /** Supplies the SurfaceTexture a TextureView never produces without a hardware layer. */
    private static class TestCameraView extends CameraView {
        /** What the camera previews into. */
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
     * A camera that counts the times its preview size changed while it previewed, which
     * Camera.Parameters says not to do.
     */
    @Implements(Camera.class)
    public static class ShadowSizeCheckingCamera extends ShadowCamera {
        /** The preview size last set on a camera, as WIDTHxHEIGHT, or null for none yet. */
        @Nullable private static String sSize;

        /** The times a preview size changed while the camera previewed. */
        private static int sChangesWhilePreviewing;

        static void forget() {
            sSize = null;
            sChangesWhilePreviewing = 0;
        }

        @Implementation
        @Override
        protected void setParameters(Camera.Parameters parameters) {
            String size = describe(parameters.getPreviewSize());
            if (isPreviewing() && sSize != null && !sSize.equals(size)) {
                sChangesWhilePreviewing++;
            }
            sSize = size;
            super.setParameters(parameters);
        }
    }

    /** A recorder that notes the camera's preview size as it starts. */
    @Implements(MediaRecorder.class)
    public static class ShadowCameraReadingMediaRecorder extends ShadowMediaRecorder {
        /** The camera being recorded through. */
        @Nullable private static Camera sCamera;

        /** The camera's preview size when the recorder started, or null if it hasn't. */
        @Nullable private static String sPreviewSizeAtStart;

        static void forget() {
            sCamera = null;
            sPreviewSizeAtStart = null;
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
                sPreviewSizeAtStart = describe(sCamera.getParameters().getPreviewSize());
            }
        }
    }

    @Before
    public void setUp() {
        ShadowSizeCheckingCamera.forget();
        ShadowCameraReadingMediaRecorder.forget();
        Context context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        info.orientation = 90;
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(BACK, info);
        // The emulator's only profile size, smaller than the preview the view is given.
        for (int quality : new int[] {CamcorderProfile.QUALITY_LOW,
                CamcorderProfile.QUALITY_HIGH}) {
            ShadowCamcorderProfile.addProfile(BACK, quality,
                    ShadowCamcorderProfile.createProfile(30, quality,
                            MediaRecorder.OutputFormat.MPEG_4,
                            MediaRecorder.VideoEncoder.MPEG_4_SP, 128_000, 15, 320, 240,
                            MediaRecorder.AudioEncoder.AMR_NB, 12_200, 8_000, 1));
        }
        cameraView = new TestCameraView(context);
        cameraView.layout(0, 0, 480, 640);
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
     * A camera with no video sizes of its own previews at the recording's size before the
     * recorder takes it, changed while the preview was stopped.
     */
    @Test
    public void aCameraThatListsNoVideoSizesPreviewsAtTheRecordingsSize() throws Exception {
        listSizes(null);
        module.open();
        assertEquals("the view's preview", "640x480", previewSize());

        module.startRecording(folder.newFile("video.mp4"));

        assertTrue(module.isRecording());
        assertEquals("320x240", ShadowCameraReadingMediaRecorder.sPreviewSizeAtStart);
        assertEquals(0, ShadowSizeCheckingCamera.sChangesWhilePreviewing);
    }

    /** A camera with video sizes of its own records apart from its preview, which stays. */
    @Test
    public void aCameraThatListsVideoSizesKeepsItsPreview() throws Exception {
        listSizes("640x480,352x288,320x240");
        module.open();

        module.startRecording(folder.newFile("video.mp4"));

        assertTrue(module.isRecording());
        assertEquals("640x480", ShadowCameraReadingMediaRecorder.sPreviewSizeAtStart);
    }

    /**
     * Frames read after the recording are read at the size the preview moved to, not the one
     * it opened at.
     */
    @Test
    public void framesReadAfterTheRecordingHaveThePreviewsNewSize() throws Exception {
        listSizes(null);
        module.open();
        List<String> sizes = new ArrayList<>();
        module.setPreviewFrameListener(
                (nv21, width, height, rotation, frontFacing) -> sizes.add(width + "x" + height));
        module.startRecording(folder.newFile("video.mp4"));
        module.stopRecording();
        module.onVideoReported();

        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        Shadows.shadowOf(camera).invokePreviewCallback(new byte[320 * 240 * 3 / 2]);

        assertEquals("[320x240]", sizes.toString());
    }

    /**
     * Lists the camera's preview and picture sizes, and its video sizes, or none for null.
     * Robolectric keeps one set of parameters for each camera id, so the module's camera opens
     * with them.
     */
    private static void listSizes(@Nullable String videoSizes) {
        Camera camera = Camera.open(BACK);
        Camera.Parameters parameters = camera.getParameters();
        ShadowCamera.ShadowParameters shadow = Shadow.extract(parameters);
        shadow.initSupportedPreviewSizes();
        StringBuilder listed = new StringBuilder();
        for (int[] size : SIZES) {
            shadow.addSupportedPreviewSize(size[0], size[1]);
            listed.append(listed.length() == 0 ? "" : ",").append(size[0]).append('x')
                    .append(size[1]);
        }
        parameters.set("picture-size-values", listed.toString());
        if (videoSizes != null) {
            parameters.set("video-size-values", videoSizes);
        }
        camera.setParameters(parameters);
        camera.release();
        ShadowSizeCheckingCamera.forget();
    }

    /** The module's camera's preview size, as WIDTHxHEIGHT. */
    @NonNull
    private String previewSize() {
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        return describe(camera.getParameters().getPreviewSize());
    }

    @NonNull
    private static String describe(@NonNull Camera.Size size) {
        return size.width + "x" + size.height;
    }
}
