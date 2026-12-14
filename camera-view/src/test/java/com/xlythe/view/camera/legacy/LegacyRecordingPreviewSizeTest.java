package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertFalse;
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
 * The preview size around a recording on the old camera API. A camera that lists no video sizes
 * records its preview frames, so its preview has to be at the recording's size when the recorder
 * takes the camera, and the size may only change while the preview is stopped. The API 21 and 22
 * emulators' cameras are such cameras: left at another size, their recordings got no frames or
 * crashed the media server. Once the recording is over, the preview and the picture size go back.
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

    /** The sizes the API 22 emulator's front lens previews and takes pictures at. */
    private static final int[][] EMULATOR_SIZES = {{640, 480}, {352, 288}, {320, 240}};

    /** Preview sizes of two shapes: 4:3 for a landscape view, and 16:9 for a 720p recording. */
    private static final int[][] TWO_SHAPED_PREVIEWS = {{640, 480}, {1280, 720}, {320, 240}};

    /** A picture size in each of those shapes. */
    private static final int[][] TWO_SHAPED_PICTURES = {{1280, 960}, {1280, 720}};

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

    /** A recorder that notes the camera's sizes as it starts, and can refuse to start. */
    @Implements(MediaRecorder.class)
    public static class ShadowCameraReadingMediaRecorder extends ShadowMediaRecorder {
        /** The camera being recorded through. */
        @Nullable private static Camera sCamera;

        /** The camera's preview size when the recorder last started, or null if it hasn't. */
        @Nullable private static String sPreviewSizeAtStart;

        /** The camera's picture size when the recorder last started, or null if it hasn't. */
        @Nullable private static String sPictureSizeAtStart;

        /** Whether start() throws, as it does for a camera the recorder can't use. */
        private static boolean sStartFails;

        static void forget() {
            sCamera = null;
            sPreviewSizeAtStart = null;
            sPictureSizeAtStart = null;
            sStartFails = false;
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
            if (sStartFails) {
                throw new IllegalStateException("start failed");
            }
            super.start();
            if (sCamera != null) {
                Camera.Parameters parameters = sCamera.getParameters();
                sPreviewSizeAtStart = describe(parameters.getPreviewSize());
                sPictureSizeAtStart = describe(parameters.getPictureSize());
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
        addProfiles(320, 240);
        cameraView = new TestCameraView(context);
        cameraView.layout(0, 0, 480, 640);
        module = new LegacyCameraModule(cameraView);
        // The camera's own route, which records below API 21 and wherever GL won't run. Where GL
        // runs, a front camera's frames are drawn through it instead, as the last test shows.
        ReflectionHelpers.setField(module, "mGlUnavailable", true);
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
        listSizes(EMULATOR_SIZES, EMULATOR_SIZES, null);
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
        listSizes(EMULATOR_SIZES, EMULATOR_SIZES, "640x480,352x288,320x240");
        module.open();

        module.startRecording(folder.newFile("video.mp4"));

        assertTrue(module.isRecording());
        assertEquals("640x480", ShadowCameraReadingMediaRecorder.sPreviewSizeAtStart);
    }

    /**
     * Once a recording stops, the preview is back at its own size, and the picture size that
     * followed the recording's shape is back too, recording after recording.
     */
    @Test
    public void thePreviewAndPictureSizesGoBackAfterEachRecording() throws Exception {
        addProfiles(1280, 720);
        listSizes(TWO_SHAPED_PREVIEWS, TWO_SHAPED_PICTURES, null);
        // A landscape view, which 640x480 covers as it stands.
        cameraView.layout(0, 0, 640, 480);
        module.open();
        String preview = previewSize();
        String picture = pictureSize();
        assertEquals("the view's preview", "640x480", preview);
        assertEquals("the preview's shape", "1280x960", picture);

        for (int i = 1; i <= 2; i++) {
            module.startRecording(folder.newFile("video" + i + ".mp4"));
            assertEquals("1280x720", ShadowCameraReadingMediaRecorder.sPreviewSizeAtStart);
            assertEquals("1280x720", ShadowCameraReadingMediaRecorder.sPictureSizeAtStart);
            module.stopRecording();
            module.onVideoReported();

            assertEquals("preview after recording " + i, preview, previewSize());
            assertEquals("picture after recording " + i, picture, pictureSize());
        }
        assertEquals(0, ShadowSizeCheckingCamera.sChangesWhilePreviewing);
    }

    /** A recorder that won't start gives the preview back at its own size at once. */
    @Test
    public void aRecorderThatWontStartGivesThePreviewBack() throws Exception {
        listSizes(EMULATOR_SIZES, EMULATOR_SIZES, null);
        module.open();
        ShadowCameraReadingMediaRecorder.sStartFails = true;

        module.startRecording(folder.newFile("video.mp4"));

        assertFalse(module.isRecording());
        assertEquals("640x480", previewSize());
        assertEquals(0, ShadowSizeCheckingCamera.sChangesWhilePreviewing);
    }

    /**
     * Frames read after the recording are read at the preview's own size again, not the size
     * the recording moved it to.
     */
    @Test
    public void framesReadAfterTheRecordingHaveThePreviewsOwnSize() throws Exception {
        listSizes(EMULATOR_SIZES, EMULATOR_SIZES, null);
        module.open();
        List<String> sizes = new ArrayList<>();
        module.setPreviewFrameListener(
                (nv21, width, height, rotation, frontFacing, release) -> {
                    sizes.add(width + "x" + height);
                    release.run();
                });
        module.startRecording(folder.newFile("video.mp4"));
        module.stopRecording();
        module.onVideoReported();

        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        Shadows.shadowOf(camera).invokePreviewCallback(new byte[640 * 480 * 3 / 2]);

        assertEquals("[640x480]", sizes.toString());
    }

    /**
     * Where GL runs, a front camera's frames are drawn through GL, as the API 22 emulator's front
     * lens records, which lists no video sizes: the recorder never takes the camera, and the
     * preview carries on at its own size.
     */
    @Test
    public void whereGlRunsAFrontCameraWithNoVideoSizesKeepsItsPreview() throws Exception {
        ReflectionHelpers.setField(module, "mGlUnavailable", false);
        Camera.CameraInfo front = new Camera.CameraInfo();
        front.facing = Camera.CameraInfo.CAMERA_FACING_FRONT;
        front.orientation = 270;
        front.canDisableShutterSound = true;
        ShadowCamera.clearCameraInfo();
        ShadowCamera.addCameraInfo(BACK, front);
        listSizes(EMULATOR_SIZES, EMULATOR_SIZES, null);
        module.open();
        ShadowLooper.shadowMainLooper().idle();
        String before = previewSize();

        module.startRecording(folder.newFile("video.mp4"));
        ShadowLooper.shadowMainLooper().idle();

        assertTrue(module.isRecording());
        assertNull("the recorder never took the camera",
                ShadowCameraReadingMediaRecorder.sPreviewSizeAtStart);
        assertEquals(before, previewSize());
        assertEquals(0, ShadowSizeCheckingCamera.sChangesWhilePreviewing);
        module.stopRecording();
        ShadowLooper.shadowMainLooper().idle();
        assertEquals(before, previewSize());
    }

    /** Gives the camera one recording size, at the qualities the module asks for. */
    private static void addProfiles(int width, int height) {
        for (int quality : new int[] {CamcorderProfile.QUALITY_LOW,
                CamcorderProfile.QUALITY_HIGH}) {
            ShadowCamcorderProfile.addProfile(BACK, quality,
                    ShadowCamcorderProfile.createProfile(30, quality,
                            MediaRecorder.OutputFormat.MPEG_4,
                            MediaRecorder.VideoEncoder.MPEG_4_SP, 128_000, 15, width, height,
                            MediaRecorder.AudioEncoder.AMR_NB, 12_200, 8_000, 1));
        }
    }

    /**
     * Lists the camera's preview and picture sizes, and its video sizes, or none for null.
     * Robolectric keeps one set of parameters for each camera id, so the module's camera opens
     * with them.
     */
    private static void listSizes(@NonNull int[][] previews, @NonNull int[][] pictures,
            @Nullable String videoSizes) {
        Camera camera = Camera.open(BACK);
        Camera.Parameters parameters = camera.getParameters();
        ShadowCamera.ShadowParameters shadow = Shadow.extract(parameters);
        shadow.initSupportedPreviewSizes();
        for (int[] size : previews) {
            shadow.addSupportedPreviewSize(size[0], size[1]);
        }
        StringBuilder listed = new StringBuilder();
        for (int[] size : pictures) {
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

    /** The module's camera's picture size, as WIDTHxHEIGHT. */
    @NonNull
    private String pictureSize() {
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        return describe(camera.getParameters().getPictureSize());
    }

    @NonNull
    private static String describe(@NonNull Camera.Size size) {
        return size.width + "x" + size.height;
    }
}
