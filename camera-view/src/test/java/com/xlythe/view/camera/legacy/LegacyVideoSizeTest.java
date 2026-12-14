package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.hardware.Camera;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;
import android.util.Size;

import androidx.annotation.Nullable;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.ICameraModule;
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
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamcorderProfile;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaRecorder;
import org.robolectric.util.ReflectionHelpers;

/**
 * What a view on the old camera API says each quality records at, against the size its recorder
 * is then set to.
 *
 * <p>Each camera has a profile for 480p, 720p and 1080p, and QUALITY_HIGH is its 1080p, so MAX
 * and HIGH come to the same size.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowListingCamcorderProfile.class})
public class LegacyVideoSizeTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The view under test, on the old camera API. */
    private CameraView cameraView;

    @Before
    public void setUp() {
        Application context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
        addCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT);
        for (int cameraId : new int[] {0, 1}) {
            addProfile(cameraId, CamcorderProfile.QUALITY_LOW, 320, 240);
            addProfile(cameraId, CamcorderProfile.QUALITY_480P, 640, 480);
            addProfile(cameraId, CamcorderProfile.QUALITY_720P, 1280, 720);
            addProfile(cameraId, CamcorderProfile.QUALITY_1080P, 1920, 1080);
            addProfile(cameraId, CamcorderProfile.QUALITY_HIGH, 1920, 1080);
        }

        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        cameraView = new CameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        assertEquals(CameraView.Backend.LEGACY, cameraView.getBackend());
    }

    @After
    public void tearDown() {
        cameraView.close();
        idle();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
    }

    /** A camera that is not open has no size to give. */
    @Test
    public void aClosedCameraHasNoSize() {
        assertNull(cameraView.getVideoSize(CameraView.Quality.HIGH));
    }

    /**
     * Each quality's size is the camera's size the recorder is then set to. The 4:3 480p profile
     * hasn't the 9:16 view's shape, so its recording is drawn through GL and cut to the view,
     * which the size leaves out, as the other backends leave theirs out.
     */
    @Test
    public void eachQualityIsTheSizeItRecordsAt() throws Exception {
        open();

        assertEquals(new Size(1920, 1080), recordedAt(CameraView.Quality.MAX, null));
        assertEquals(new Size(1920, 1080), recordedAt(CameraView.Quality.HIGH, null));
        assertEquals(new Size(1280, 720), recordedAt(CameraView.Quality.MEDIUM, null));
        assertEquals(new Size(640, 480),
                recordedAt(CameraView.Quality.LOW, new Size(640, 360)));
    }

    /** Qualities that give the same size here say so, so a picker shows one of them. */
    @Test
    public void qualitiesThatRecordAlikeHaveEqualSizes() {
        open();

        assertNotNull(cameraView.getVideoSize(CameraView.Quality.HIGH));
        assertEquals(cameraView.getVideoSize(CameraView.Quality.HIGH),
                cameraView.getVideoSize(CameraView.Quality.MAX));
        assertNotEquals(cameraView.getVideoSize(CameraView.Quality.HIGH),
                cameraView.getVideoSize(CameraView.Quality.MEDIUM));
    }

    private void open() {
        cameraView.open();
        idle();
        assertTrue(cameraView.isOpen());
    }

    /**
     * Asks the view for a quality's size, then records at that quality and checks that the
     * recorder is set to the same size, or to its cut where the recording is cut to the view.
     *
     * @param cut the size a recording cut to the view is set to, or null where it isn't cut
     * @return the size the view gave
     */
    private Size recordedAt(CameraView.Quality quality, @Nullable Size cut) throws Exception {
        Size said = cameraView.getVideoSize(quality);
        cameraView.setQuality(quality);
        idle();
        cameraView.startRecording(folder.newFile(quality + ".mp4"));
        idle();
        assertTrue("the recording should have started", cameraView.isRecording());
        ICameraModule module = ReflectionHelpers.getField(cameraView, "mCameraModule");
        MediaRecorder recorder = ReflectionHelpers.getField(module, "mVideoRecorder");
        ShadowMediaRecorder shadow = shadowOf(recorder);
        Size written = new Size(shadow.getVideoWidth(), shadow.getVideoHeight());
        cameraView.stopRecording();
        idle();
        assertEquals("what " + quality + " was said to record at",
                cut != null ? cut : said, written);
        return said;
    }

    private static void addCamera(int id, int facing) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = 90;
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(id, info);
    }

    private static void addProfile(int cameraId, int quality, int width, int height) {
        ShadowCamcorderProfile.addProfile(cameraId, quality,
                ShadowCamcorderProfile.createProfile(30, quality,
                        MediaRecorder.OutputFormat.MPEG_4, MediaRecorder.VideoEncoder.H264,
                        8_000_000, 30, width, height, MediaRecorder.AudioEncoder.AAC, 96_000,
                        44_100, 1));
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }
}
