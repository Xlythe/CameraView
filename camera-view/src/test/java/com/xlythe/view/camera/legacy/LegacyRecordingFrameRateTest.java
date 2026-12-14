package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;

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

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The frame rate an old camera API recording runs at. Left to MediaRecorder, the camera records
 * at the listed range with the lowest floor that reaches the recording's frame rate, which let a
 * dim scene halve a Galaxy S25 Ultra's recordings to 15 fps, so a recording holds a fixed rate
 * as Camera2's record template does, and the preview gets its own range back after.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 29, shadows = {
        ShadowAvailableTextureView.class,
        ShadowListingCamcorderProfile.class,
        LegacyRecordingFrameRateTest.ShadowFrameRateSettingMediaRecorder.class})
public class LegacyRecordingFrameRateTest {
    /** The ranges a Galaxy S25 Ultra's back camera lists to the old API. */
    private static final String S25_RANGES =
            "(15000,15000),(24000,24000),(15000,30000),(30000,30000)";

    /** The ranges the API 37 emulator's back camera lists to the old API. */
    private static final String EMULATOR_RANGES =
            "(15000,15000),(5000,30000),(15000,30000),(30000,30000)";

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
     * A recorder that sets its camera's range from the recording's frame rate as it starts, as
     * the camera service does with the frame rate MediaRecorder hands it: to the listed range
     * with the lowest floor that reaches it. It can refuse to start, as one whose encoder will
     * not start does.
     */
    @Implements(MediaRecorder.class)
    public static class ShadowFrameRateSettingMediaRecorder extends ShadowMediaRecorder {
        /** Whether start() throws. */
        private static boolean sStartFails;

        static void forget() {
            sStartFails = false;
        }

        @Implementation
        @Override
        protected void start() {
            Camera camera = getCamera();
            if (camera != null) {
                Camera.Parameters parameters = camera.getParameters();
                int rate = getVideoFrameRate() * 1000;
                int[] picked = null;
                for (int[] range : parameters.getSupportedPreviewFpsRange()) {
                    if (range[0] <= rate && rate <= range[1]
                            && (picked == null || range[0] < picked[0])) {
                        picked = range;
                    }
                }
                if (picked != null) {
                    parameters.setPreviewFpsRange(picked[0], picked[1]);
                    camera.setParameters(parameters);
                }
            }
            if (sStartFails) {
                // The message the platform's native code throws with.
                throw new RuntimeException("start failed.");
            }
            super.start();
        }
    }

    @Before
    public void setUp() {
        ShadowFrameRateSettingMediaRecorder.forget();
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
        idle();
        cameraView.release();
        ShadowCamera.clearCameraInfo();
    }

    /** Where the camera lists a fixed 30 fps range, a recording runs at it. */
    @Test
    public void aRecordingHoldsThirtyFramesASecond() throws Exception {
        Camera camera = openWithFrameRates(S25_RANGES);
        assertArrayEquals("the preview's own range", new int[] {15000, 30000},
                previewFpsRange(camera));

        module.startRecording(folder.newFile("held.mp4"));
        idle();

        assertArrayEquals(new int[] {30000, 30000}, previewFpsRange(camera));
        module.stopRecording();
        idle();
    }

    /** Without a fixed 30 fps range, a recording runs at the fastest fixed range below it. */
    @Test
    public void aRecordingHoldsTheFastestFixedRangeBelowThirty() throws Exception {
        Camera camera =
                openWithFrameRates("(15000,15000),(24000,24000),(15000,30000),(60000,60000)");

        module.startRecording(folder.newFile("held.mp4"));
        idle();

        assertArrayEquals(new int[] {24000, 24000}, previewFpsRange(camera));
        module.stopRecording();
        idle();
    }

    /**
     * A camera that lists no fixed range up to 30 fps records at the range the recorder gives
     * it, and the preview gets its own back after.
     */
    @Test
    public void aCameraWithNoFixedRangeRecordsAtTheRecordersRange() throws Exception {
        Camera camera = openWithFrameRates("(15000,30000),(7500,30000),(60000,60000)");

        module.startRecording(folder.newFile("unheld.mp4"));
        idle();

        assertArrayEquals(new int[] {7500, 30000}, previewFpsRange(camera));
        module.stopRecording();
        idle();
        assertArrayEquals(new int[] {15000, 30000}, previewFpsRange(camera));
    }

    /**
     * The preview gets its own range back once the recording stops. These are the API 37
     * emulator's ranges, where the recorder alone would leave the camera at 5 to 30 fps.
     */
    @Test
    public void thePreviewGetsItsRangeBackAfterTheRecording() throws Exception {
        Camera camera = openWithFrameRates(EMULATOR_RANGES);
        module.startRecording(folder.newFile("held.mp4"));
        idle();
        assertArrayEquals(new int[] {30000, 30000}, previewFpsRange(camera));

        module.stopRecording();
        idle();

        assertArrayEquals(new int[] {15000, 30000}, previewFpsRange(camera));
    }

    /** A recorder that fails to start gives the preview its own range back. */
    @Test
    public void aRecorderThatFailsToStartGivesTheRangeBack() throws Exception {
        Camera camera = openWithFrameRates(EMULATOR_RANGES);
        ShadowFrameRateSettingMediaRecorder.sStartFails = true;

        module.startRecording(folder.newFile("failed.mp4"));
        idle();

        assertFalse(module.isRecording());
        assertArrayEquals(new int[] {15000, 30000}, previewFpsRange(camera));
    }

    /** A steady rate asked for still wins over 30 fps, and lets go after the recording. */
    @Test
    public void aSteadyRateAskedForWins() throws Exception {
        Camera camera = openWithFrameRates(S25_RANGES);
        module.setVideoFrameRate(24);

        module.startRecording(folder.newFile("asked.mp4"));
        idle();

        assertArrayEquals(new int[] {24000, 24000}, previewFpsRange(camera));
        module.stopRecording();
        idle();
        assertArrayEquals(new int[] {15000, 30000}, previewFpsRange(camera));
    }

    /** The range picked from a camera's list: 30 fps, else the fastest fixed range below it. */
    @Test
    public void theRecordingRangeComesFromTheList() {
        assertArrayEquals(new int[] {30000, 30000}, LegacyCameraModule.recordingFpsRange(
                ranges(15000, 15000, 24000, 24000, 15000, 30000, 30000, 30000)));
        assertArrayEquals(new int[] {24000, 24000}, LegacyCameraModule.recordingFpsRange(
                ranges(15000, 15000, 24000, 24000, 15000, 30000, 60000, 60000)));
        assertArrayEquals("thousandths count", new int[] {29970, 29970},
                LegacyCameraModule.recordingFpsRange(
                        ranges(15000, 15000, 29970, 29970, 7500, 30000)));
        assertNull("no fixed range", LegacyCameraModule.recordingFpsRange(
                ranges(15000, 30000, 7500, 30000)));
        assertNull("only faster", LegacyCameraModule.recordingFpsRange(
                ranges(60000, 60000, 15000, 30000)));
        assertNull(LegacyCameraModule.recordingFpsRange(Collections.emptyList()));
        assertNull(LegacyCameraModule.recordingFpsRange(null));
    }

    /** Opens the back camera listing these ranges, and returns it. */
    private Camera openWithFrameRates(String ranges) {
        Camera listing = Camera.open(0);
        try {
            Camera.Parameters parameters = listing.getParameters();
            parameters.set("preview-fps-range-values", ranges);
            parameters.set("preview-fps-range", "15000,30000");
            listing.setParameters(parameters);
        } finally {
            listing.release();
        }
        module.open();
        idle();
        assertTrue(module.isCameraReady());
        return ReflectionHelpers.getField(module, "mCamera");
    }

    /** Ranges from pairs of minimum and maximum. */
    private static List<int[]> ranges(int... bounds) {
        int[][] ranges = new int[bounds.length / 2][];
        for (int i = 0; i < ranges.length; i++) {
            ranges[i] = new int[] {bounds[2 * i], bounds[2 * i + 1]};
        }
        return Arrays.asList(ranges);
    }

    private static int[] previewFpsRange(Camera camera) {
        int[] range = new int[2];
        camera.getParameters().getPreviewFpsRange(range);
        return range;
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }
}
