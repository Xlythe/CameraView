package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;
import android.util.Size;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowBuild;
import org.robolectric.shadows.ShadowCamcorderProfile;
import org.robolectric.shadows.ShadowCamera;

/**
 * The preview size the old camera API opens at, for a view and the sizes a camera lists in its
 * sensor's orientation.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class LegacyPreviewSizeTest {
    /** The back camera's id, its sensor a quarter turn from the portrait display. */
    private static final int BACK = 0;
    /** The front camera's id, its sensor three quarter turns from the portrait display. */
    private static final int FRONT = 1;

    /** The preview sizes a Pixel 6 Pro lists for both lenses through the old API, in order. */
    private static final int[][] PIXEL_6_PRO_PREVIEWS = {
            {1920, 1920}, {2560, 1280}, {2048, 1536}, {1920, 1440}, {1920, 1080}, {1600, 1200},
            {1920, 960}, {1792, 1008}, {1440, 1080}, {1344, 1008}, {1280, 960}, {1080, 1080},
            {1280, 720}, {1024, 768}, {1024, 576}, {800, 600}, {720, 480}, {640, 480},
            {640, 360}, {352, 288}, {320, 240}, {176, 144}};

    /** The picture sizes a Pixel 6 Pro's front lens lists through the old API, in order. */
    private static final int[][] PIXEL_6_PRO_FRONT_PICTURES = {
            {3264, 2448}, {3264, 1836}, {2560, 1920}, {2688, 1512}, {1920, 1920}, {2560, 1280},
            {2048, 1536}, {1920, 1440}, {1920, 1080}};

    /**
     * The picture sizes a Pixel 6 Pro's back lens lists through the old API, in order. The
     * largest, 4080x3072, is a few pixels off 4:3.
     */
    private static final int[][] PIXEL_6_PRO_BACK_PICTURES = {
            {4032, 3024}, {4000, 3000}, {4032, 2268}, {3840, 2160}, {4000, 2000}, {3264, 2448},
            {3264, 1836}, {2560, 1920}, {2688, 1512}, {1920, 1920}, {2560, 1280}, {2048, 1536},
            {1920, 1440}, {1920, 1080}, {4080, 3072}};

    /** Picture sizes from a 4:3 sensor. */
    private static final int[][] FOUR_BY_THREE_PICTURES = {{4000, 3000}, {3840, 2160}};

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

    @Before
    public void setUp() {
        addCamera(BACK, Camera.CameraInfo.CAMERA_FACING_BACK, 90);
        addCamera(FRONT, Camera.CameraInfo.CAMERA_FACING_FRONT, 270);
        cameraView = new TestCameraView(RuntimeEnvironment.getApplication());
        module = new LegacyCameraModule(cameraView);
    }

    @After
    public void tearDown() {
        module.close();
        cameraView.release();
        ShadowCamera.clearCameraInfo();
    }

    private static void addCamera(int id, int facing, int orientation) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = orientation;
        ShadowCamera.addCameraInfo(id, info);
    }

    /**
     * Lists the preview and picture sizes a camera offers. Robolectric keeps one set of
     * parameters for each camera id, so the module's camera opens with them.
     */
    private static Camera.Parameters listSizes(int cameraId, int[][] previews, int[][] pictures) {
        Camera camera = Camera.open(cameraId);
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
        camera.setParameters(parameters);
        camera.release();
        return parameters;
    }

    /** Opens the module on a view of the given size and returns the preview size it set. */
    private Size openOn(int width, int height, Camera.Parameters parameters) {
        cameraView.layout(0, 0, width, height);
        module.open();
        ShadowCamera.ShadowParameters shadow = Shadow.extract(parameters);
        return new Size(shadow.getPreviewWidth(), shadow.getPreviewHeight());
    }

    /**
     * The emulator's back camera crops each size differently, so where a recording takes the
     * view's shape, its preview is the recording's own size, here the 720p profile's.
     */
    @Test
    @Config(shadows = ShadowListingCamcorderProfile.class)
    public void theEmulatorsBackCameraPreviewsAtTheRecordingsSize() {
        ShadowBuild.setHardware("ranchu");
        addProfiles(BACK);
        Camera.Parameters parameters = listSizes(BACK, new int[][] {
                {1280, 720}, {1440, 1080}, {1920, 1080}, {1920, 1440}, {4032, 3024}},
                FOUR_BY_THREE_PICTURES);
        module.setAspectRatio(CameraView.AspectRatio.VIEW);

        assertEquals(new Size(1280, 720), openOn(720, 1280, parameters));
    }

    /** A phone's back camera previews at the size that covers the view, as before. */
    @Test
    @Config(shadows = ShadowListingCamcorderProfile.class)
    public void aPhonesBackCameraPreviewsForTheViewWhateverItRecords() {
        ShadowBuild.setHardware("qcom");
        addProfiles(BACK);
        Camera.Parameters parameters = listSizes(BACK, new int[][] {
                {1280, 720}, {1440, 1080}, {1920, 1080}, {1920, 1440}, {4032, 3024}},
                FOUR_BY_THREE_PICTURES);
        module.setAspectRatio(CameraView.AspectRatio.VIEW);

        assertEquals(new Size(1920, 1440), openOn(720, 1280, parameters));
    }

    /** Gives the camera a 720p recording profile and a low one, and none larger. */
    private static void addProfiles(int cameraId) {
        for (int quality : new int[] {CamcorderProfile.QUALITY_LOW,
                CamcorderProfile.QUALITY_720P}) {
            ShadowCamcorderProfile.addProfile(cameraId, quality,
                    ShadowCamcorderProfile.createProfile(30, quality,
                            MediaRecorder.OutputFormat.MPEG_4, MediaRecorder.VideoEncoder.H264,
                            8_000_000, 30, 1280, 720, MediaRecorder.AudioEncoder.AAC, 96_000,
                            44_100, 1));
        }
    }

    /**
     * A size that covers the view as it stands is chosen as before, though a smaller one in the
     * sensor's shape would cover it in the sensor's orientation.
     */
    @Test
    public void aSizeThatCoversTheViewAsItStandsIsKept() {
        Camera.Parameters parameters = listSizes(BACK, new int[][] {
                {1280, 720}, {1440, 1080}, {1920, 1080}, {1920, 1440}, {4032, 3024}},
                FOUR_BY_THREE_PICTURES);

        assertEquals(new Size(1920, 1440), openOn(720, 1280, parameters));
    }

    /**
     * A portrait view that no size covers as it stands takes the smallest in the sensor's shape
     * that covers it turned, not the smaller 16:9 one that would.
     */
    @Test
    public void aPortraitViewTakesTheSmallestSensorShapedSizeThatCoversItTurned() {
        Camera.Parameters parameters = listSizes(BACK, new int[][] {
                {640, 480}, {1280, 720}, {1920, 1080}, {2048, 1536}, {2560, 1440}},
                FOUR_BY_THREE_PICTURES);

        assertEquals(new Size(2048, 1536), openOn(1080, 1920, parameters));
    }

    /**
     * Where no size covers the Pixel 6 Pro's portrait screen, its front lens takes the largest
     * 4:3 size, and not the square listed first.
     */
    @Test
    public void thePixel6ProsFrontLensTakesItsLargestSensorShapedSize() {
        Camera.Parameters parameters =
                listSizes(FRONT, PIXEL_6_PRO_PREVIEWS, PIXEL_6_PRO_FRONT_PICTURES);
        module.setLensFacing(CameraView.LensFacing.FRONT);

        assertEquals(new Size(2048, 1536), openOn(1440, 3120, parameters));
    }

    /** The back lens's largest picture is a few pixels off 4:3, and still has the 4:3 shape. */
    @Test
    public void thePixel6ProsBackLensTakesItsLargestSensorShapedSize() {
        Camera.Parameters parameters =
                listSizes(BACK, PIXEL_6_PRO_PREVIEWS, PIXEL_6_PRO_BACK_PICTURES);

        assertEquals(new Size(2048, 1536), openOn(1440, 3120, parameters));
    }

    /**
     * A camera with no size in the sensor's shape takes the one closest to the view's shape, the
     * larger of the two at 2:1.
     */
    @Test
    public void withNoSensorShapedSizeTheClosestToTheViewsShapeIsTaken() {
        Camera.Parameters parameters = listSizes(BACK, new int[][] {
                {1280, 720}, {1920, 1080}, {1280, 640}, {1920, 960}, {1080, 1080}},
                FOUR_BY_THREE_PICTURES);

        assertEquals(new Size(1920, 960), openOn(1440, 3120, parameters));
    }

    /** A square listed first, though the largest size, is never taken over a 4:3 one. */
    @Test
    public void aSquareListedFirstIsNotTakenOverASensorShapedSize() {
        Camera.Parameters parameters = listSizes(BACK, new int[][] {
                {1440, 1440}, {960, 720}, {1280, 960}, {1280, 720}},
                FOUR_BY_THREE_PICTURES);

        assertEquals(new Size(1280, 960), openOn(1080, 1920, parameters));
    }
}
