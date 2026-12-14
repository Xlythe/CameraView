package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.Point;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;
import android.os.Build;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowGeotaggingMediaRecorder;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;

import java.util.ArrayList;
import java.util.List;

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
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCamcorderProfile;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaRecorder;
import org.robolectric.util.ReflectionHelpers;

/**
 * The shape of a recording on the old camera API when it matches the view's, as it does unless
 * told otherwise. Where the camera feeds the recorder itself, below API 21 or wherever GL won't
 * run, nothing can cut the frames to the view as the other backends cut theirs: the camera has to
 * write the view's shape, at a size it lists for recording. A tall phone's camera lists sizes in its full-screen shape, 2336x1080 for a
 * 1080x2340 view on one, and recording at the profile's 16:9 instead gave a file of another
 * shape than the preview showed and than the other backends recorded.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 21, shadows = {
        ShadowAvailableTextureView.class,
        ShadowGeotaggingMediaRecorder.class,
        ShadowListingCamcorderProfile.class})
public class LegacyViewShapedRecordingTest {
    /** The back camera's id, its sensor a quarter turn from the portrait display. */
    private static final int BACK = 0;

    /** The front camera's id, its sensor three quarters of a turn from the display. */
    private static final int FRONT = 1;

    /** A 20:9 view, the shape a full-screen view takes on a tall phone, held upright. */
    private static final int TALL_WIDTH = 1080;

    /** The same view's height. */
    private static final int TALL_HEIGHT = 2400;

    /**
     * Sizes a tall phone's camera lists for recording: its 20:9 size, at 1080 lines, and 4K, 1080p
     * and 720p at 16:9.
     */
    private static final String TALL_PHONE_VIDEO_SIZES = "3840x2160,2400x1080,1920x1080,1280x720";

    /** The Build.HARDWARE the test started with, put back afterwards. */
    private String mHardware;

    /** Where the recordings are written. */
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The view the module shows its camera in, laid out at the size each test gives it. */
    private TestCameraView cameraView;

    /** The backend under test. */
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

    @Before
    public void setUp() {
        mHardware = Build.HARDWARE;
        ShadowGeotaggingMediaRecorder.forgetEverything();
        Context context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        addCamera(BACK, Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        addCamera(FRONT, Camera.CameraInfo.CAMERA_FACING_FRONT, 270);
        addProfiles(BACK);
        addProfiles(FRONT);
        cameraView = new TestCameraView(context);
        cameraView.layout(0, 0, TALL_WIDTH, TALL_HEIGHT);
        module = new LegacyCameraModule(cameraView);
        // The camera's own route, which records below API 21 and wherever GL won't run. Where GL
        // runs, a recording the camera would make in another shape is drawn through it and cut
        // to the view instead, as the last tests here show.
        ReflectionHelpers.setField(module, "mGlUnavailable", true);
    }

    @After
    public void tearDown() {
        module.close();
        ShadowLooper.shadowMainLooper().idle();
        cameraView.release();
        ShadowCamera.clearCameraInfo();
        ReflectionHelpers.setStaticField(Build.class, "HARDWARE", mHardware);
    }

    /** The size the module says the quality records at is the size of the view's shape. */
    @Test
    public void theSizeSaidIsTheSizeRecorded() throws Exception {
        listVideoSizes(BACK, TALL_PHONE_VIDEO_SIZES);

        String recorded = record();

        assertEquals("2400x1080", recorded);
        assertEquals(recorded, said());
    }

    /**
     * Where GL cuts a recording to the view, the size said is the camera's, before the cut, as
     * every backend says it: the cut follows the view, and the size names the quality.
     */
    @Test
    public void whereGlCutsARecordingTheSizeSaidIsTheCamerasBeforeTheCut() throws Exception {
        ReflectionHelpers.setField(module, "mGlUnavailable", false);
        listVideoSizes(BACK, null);
        listPreviewSizes(BACK, 1920, 1080, 2400, 1080, 1280, 720);

        String recorded = record();

        assertEquals("1920x864", recorded);
        assertEquals("1920x1080", said());
    }

    /** A recording through a tall view, held upright, is the view's shape on the back camera. */
    @Test
    public void aRecordingThroughATallViewIsTheViewsShape() throws Exception {
        listVideoSizes(BACK, TALL_PHONE_VIDEO_SIZES);

        assertEquals("2400x1080", record());
    }

    /** And on the front camera, which the display turns the other way. */
    @Test
    public void aFrontRecordingIsTheViewsShapeToo() throws Exception {
        listVideoSizes(FRONT, TALL_PHONE_VIDEO_SIZES);
        module.setLensFacing(CameraView.LensFacing.FRONT);

        assertEquals("2400x1080", record());
    }

    /**
     * The view's shape is the one the camera sees it in: a wide view on an upright phone stands
     * on its side to the camera, a shape no camera lists, so the recording keeps the profile's.
     * Compared by its longer side over its shorter, it would have taken the 20:9 size, which is
     * the view's shape turned the wrong way.
     */
    @Test
    public void theViewIsShapedAsTheCameraSeesIt() throws Exception {
        listVideoSizes(BACK, TALL_PHONE_VIDEO_SIZES);
        cameraView.layout(0, 0, TALL_HEIGHT, TALL_WIDTH);

        assertEquals("1920x1080", record());
    }

    /**
     * A size of the view's shape with more lines than the quality's is left: 1080 lines is not a
     * 720p recording.
     */
    @Test
    public void aSizeWithMoreLinesThanTheQualityIsLeft() throws Exception {
        listVideoSizes(BACK, TALL_PHONE_VIDEO_SIZES);
        module.setQuality(CameraView.Quality.MEDIUM);

        assertEquals("1280x720", record());
    }

    /**
     * A size of the view's shape longer than the camera's largest profile is left, since the
     * encoder may not take it; the largest at the quality's resolution that fits is recorded.
     */
    @Test
    public void aSizePastTheLargestProfileIsLeft() throws Exception {
        listVideoSizes(BACK, "4800x2160,3840x2160,3840x1728,2400x1080,1920x1080");
        module.setQuality(CameraView.Quality.MAX);

        assertEquals("3840x1728", record());
    }

    /**
     * A size of the view's shape at a lower quality's resolution is left: a 4K recording stays
     * 4K rather than dropping to 1080 lines for its shape.
     */
    @Test
    public void aSizeAtALowerQualitysResolutionIsLeft() throws Exception {
        listVideoSizes(BACK, TALL_PHONE_VIDEO_SIZES);
        module.setQuality(CameraView.Quality.MAX);

        assertEquals("3840x2160", record());
    }

    /**
     * The quality's resolution goes by the standard heights, not by which profiles a camera has:
     * a 720p recording on a camera with no 480p profile, as the emulator's, doesn't drop to 480
     * lines for a 4:3 view.
     */
    @Test
    public void aSizeAtTheStandardHeightBelowIsLeft() throws Exception {
        ShadowCamcorderProfile.reset();
        for (int[] profile : new int[][] {{CamcorderProfile.QUALITY_HIGH, 1280, 720},
                {CamcorderProfile.QUALITY_720P, 1280, 720},
                {CamcorderProfile.QUALITY_LOW, 176, 144}}) {
            addProfile(BACK, profile[0], profile[1], profile[2]);
        }
        listVideoSizes(BACK, "1024x768,1280x720,640x480,320x240");
        cameraView.layout(0, 0, 1080, 1440);

        assertEquals("1280x720", record());
    }

    /**
     * A camera that lists no sizes of its own for recording records at its preview's: its frames
     * are what the recorder gets, so it keeps the profile's size rather than having the recorder
     * move its preview to another.
     */
    @Test
    public void aCameraListingNoVideoSizesKeepsTheProfiles() throws Exception {
        listVideoSizes(BACK, null);
        listPreviewSizes(BACK, 1920, 1080, 2400, 1080, 1280, 720);

        assertEquals("1920x1080", record());
    }

    /** A ratio asked for wins over the view's shape, as it does on every backend. */
    @Test
    public void aRatioAskedForWins() throws Exception {
        listVideoSizes(BACK, TALL_PHONE_VIDEO_SIZES);
        module.setAspectRatio(CameraView.AspectRatio.RATIO_16_9);

        assertEquals("1920x1080", record());
    }

    /** Without matching the preview's shape, the profile's size stands. */
    @Test
    public void unmatchedTheProfilesSizeStands() throws Exception {
        listVideoSizes(BACK, TALL_PHONE_VIDEO_SIZES);
        module.setMatchPreviewAspectRatio(false);

        assertEquals("1920x1080", record());
    }

    /**
     * On the emulator, whose back camera crops each size differently, the preview is put at the
     * size the recording of the view's shape is made at, so it shows the part of the scene the
     * recording holds.
     */
    @Test
    public void onTheEmulatorThePreviewIsAtTheRecordingsSize() throws Exception {
        ReflectionHelpers.setStaticField(Build.class, "HARDWARE", "ranchu");
        listVideoSizes(BACK, TALL_PHONE_VIDEO_SIZES);
        // With a 4:3 sensor, whose shape the view's preview would otherwise take.
        listPreviewSizes(BACK, 1280, 960, 1920, 1080, 2400, 1080, 1280, 720);

        String recorded = record();

        Camera open = ReflectionHelpers.getField(module, "mCamera");
        Camera.Size preview = open.getParameters().getPreviewSize();
        assertEquals("2400x1080", recorded);
        assertEquals(recorded, preview.width + "x" + preview.height);
    }

    /**
     * Where GL runs, a lone camera that lists a size of the view's shape still writes the
     * recording itself, at that size: there is nothing to cut. Another camera to switch to would
     * draw it through GL, to carry it on to that camera.
     */
    @Test
    public void whereGlRunsACameraListingTheShapeStillWritesIt() throws Exception {
        ShadowCamera.clearCameraInfo();
        addCamera(BACK, Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        ReflectionHelpers.setField(module, "mGlUnavailable", false);
        listVideoSizes(BACK, TALL_PHONE_VIDEO_SIZES);

        assertEquals("2400x1080", record());
        assertEquals(MediaRecorder.VideoSource.DEFAULT, Shadows.shadowOf(
                ShadowGeotaggingMediaRecorder.getLastRecorder()).getVideoSource());
    }

    /**
     * Where GL runs, a camera that lists no size of the view's shape has its profile's frames
     * drawn through GL and cut to the view, rather than writing a recording of another shape.
     */
    @Test
    public void whereGlRunsAProfileOfAnotherShapeIsCutToTheView() throws Exception {
        ReflectionHelpers.setField(module, "mGlUnavailable", false);
        listVideoSizes(BACK, null);
        listPreviewSizes(BACK, 1920, 1080, 2400, 1080, 1280, 720);

        assertEquals("1920x864", record());
        assertEquals(MediaRecorder.VideoSource.SURFACE, Shadows.shadowOf(
                ShadowGeotaggingMediaRecorder.getLastRecorder()).getVideoSource());
    }

    /**
     * Drawn through GL, a recording is cut from the preview's frames, so the preview is made large
     * enough to hold it rather than have it scaled up: here the recording's own size, whose frames
     * show the same field of view as the middle of the 4:3 size chosen for the view.
     */
    @Test
    public void drawnThroughGlThePreviewHoldsTheRecording() throws Exception {
        listVideoSizes(BACK, TALL_PHONE_VIDEO_SIZES);
        listPreviewSizes(BACK, 1920, 1440, 2400, 1080, 1920, 1080, 1280, 720);
        ReflectionHelpers.setField(module, "mGlUnavailable", false);
        module.setFrameRenderer(frame -> false);

        assertEquals("2400x1080", record());
        assertEquals("2400x1080", previewSize());
    }

    /**
     * With nothing drawn, a lone camera's preview keeps the size chosen for the view. Another
     * camera to switch to would draw the recording through GL, to carry it on to that camera.
     */
    @Test
    public void withNothingDrawnThePreviewKeepsItsSize() throws Exception {
        ShadowCamera.clearCameraInfo();
        addCamera(BACK, Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        listVideoSizes(BACK, TALL_PHONE_VIDEO_SIZES);
        listPreviewSizes(BACK, 1920, 1440, 2400, 1080, 1920, 1080, 1280, 720);

        assertEquals("2400x1080", record());
        assertEquals("1920x1440", previewSize());
    }

    /**
     * The preview a recording drawn through GL is cut from: the size chosen where its middle
     * holds the recording, else the smallest of its shape or the recording's that does, else the
     * one whose middle is largest.
     */
    @Test
    public void thePreviewForADrawnRecordingIsTheSmallestThatHoldsIt() {
        List<Point> phone = sizes("2560x1440,2400x1080,2336x1080,1920x1440,1920x1080,1440x1080,"
                + "1280x720,960x720,640x480");
        assertEquals("a 16:9 recording is held by a 4:3 preview's middle", new Point(1920, 1440),
                LegacyCameraModule.previewForRecording(phone, new Point(1920, 1440),
                        new Point(1920, 1080)));
        assertEquals("a tall phone's is not, but by its own size", new Point(2336, 1080),
                LegacyCameraModule.previewForRecording(phone, new Point(1920, 1440),
                        new Point(2336, 1080)));
        assertEquals("no size holds 4K, so the largest middle", new Point(2560, 1440),
                LegacyCameraModule.previewForRecording(phone, new Point(1920, 1440),
                        new Point(3840, 2160)));
        assertEquals("a size of neither shape is left", new Point(1920, 1440),
                LegacyCameraModule.previewForRecording(sizes("1920x1440,2400x1080"),
                        new Point(1920, 1440), new Point(2336, 1080)));
    }

    /** Opens the camera, starts a recording, and returns the size the recorder was set to. */
    @NonNull
    private String record() throws Exception {
        module.open();
        ShadowLooper.shadowMainLooper().idle();
        module.startRecording(folder.newFile("video.mp4"));
        ShadowLooper.shadowMainLooper().idle();
        assertTrue("the recording started", module.isRecording());
        ShadowMediaRecorder recorder =
                Shadows.shadowOf(ShadowGeotaggingMediaRecorder.getLastRecorder());
        String size = recorder.getVideoWidth() + "x" + recorder.getVideoHeight();
        module.stopRecording();
        ShadowLooper.shadowMainLooper().idle();
        return size;
    }

    /** What the open module says its quality records at. */
    @NonNull
    private String said() {
        Size size = module.getVideoSize(module.getQuality());
        return size.getWidth() + "x" + size.getHeight();
    }

    private static void addCamera(int id, int facing, int orientation) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = orientation;
        // As every camera reports outside the countries that require the sound.
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(id, info);
    }

    /** A tall phone's recording profiles: 4K at its best, then 1080p, 720p, 480p and QCIF. */
    private static void addProfiles(int camera) {
        int[][] profiles = {
                {CamcorderProfile.QUALITY_HIGH, 3840, 2160},
                {CamcorderProfile.QUALITY_1080P, 1920, 1080},
                {CamcorderProfile.QUALITY_720P, 1280, 720},
                {CamcorderProfile.QUALITY_480P, 720, 480},
                {CamcorderProfile.QUALITY_LOW, 176, 144},
        };
        for (int[] profile : profiles) {
            addProfile(camera, profile[0], profile[1], profile[2]);
        }
    }

    /** Gives a camera a recording profile at a quality, of a size. */
    private static void addProfile(int camera, int quality, int width, int height) {
        ShadowCamcorderProfile.addProfile(camera, quality,
                ShadowCamcorderProfile.createProfile(30, quality,
                        MediaRecorder.OutputFormat.MPEG_4, MediaRecorder.VideoEncoder.H264,
                        8_000_000, 30, width, height,
                        MediaRecorder.AudioEncoder.AAC, 96_000, 44_100, 1));
    }

    /**
     * Lists a camera's preview sizes, as width and height pairs, with pictures of a 4:3 sensor.
     * Robolectric keeps one set of parameters for each camera id, so the module's camera opens
     * with them.
     */
    private static void listPreviewSizes(int id, int... sizes) {
        Camera camera = Camera.open(id);
        Camera.Parameters parameters = camera.getParameters();
        ShadowCamera.ShadowParameters shadow = Shadow.extract(parameters);
        shadow.initSupportedPreviewSizes();
        for (int i = 0; i + 1 < sizes.length; i += 2) {
            shadow.addSupportedPreviewSize(sizes[i], sizes[i + 1]);
        }
        parameters.set("picture-size-values", "2560x1920,1280x960");
        camera.setParameters(parameters);
        camera.release();
    }

    /** The size the open camera streams its preview at. */
    @NonNull
    private String previewSize() {
        Camera open = ReflectionHelpers.getField(module, "mCamera");
        Camera.Size preview = open.getParameters().getPreviewSize();
        return preview.width + "x" + preview.height;
    }

    /** Sizes written as a camera lists them. */
    @NonNull
    private static List<Point> sizes(@NonNull String sizes) {
        List<Point> points = new ArrayList<>();
        for (String size : sizes.split(",")) {
            String[] sides = size.split("x");
            points.add(new Point(Integer.parseInt(sides[0]), Integer.parseInt(sides[1])));
        }
        return points;
    }

    /**
     * Lists a camera's sizes for recording, or none for null. Robolectric keeps one set of
     * parameters for each camera id, so the module's camera opens with them.
     */
    private static void listVideoSizes(int id, @Nullable String sizes) {
        Camera camera = Camera.open(id);
        Camera.Parameters parameters = camera.getParameters();
        if (sizes != null) {
            parameters.set("video-size-values", sizes);
        }
        camera.setParameters(parameters);
        camera.release();
    }
}
