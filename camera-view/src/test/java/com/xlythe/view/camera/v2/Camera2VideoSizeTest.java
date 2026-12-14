package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.util.Size;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;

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

/**
 * What a Camera2 view says each quality records at, against the size a recording at that quality
 * then has the camera write.
 *
 * <p>The fake back camera writes 1920x1080, 1280x720 and 640x480 and has no 4K, so MAX and HIGH
 * come to the same size.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class})
public class Camera2VideoSizeTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The view under test, on Camera2, the shape of the camera's frames. */
    private FakeCamera2.TestCameraView cameraView;

    @Before
    public void setUp() {
        Application context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(context);
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        assertEquals(CameraView.Backend.CAMERA2, cameraView.getBackend());
    }

    @After
    public void tearDown() {
        cameraView.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    /** A camera that is not open has no size to give. */
    @Test
    public void aClosedCameraHasNoSize() {
        assertNull(cameraView.getVideoSize(CameraView.Quality.HIGH));
    }

    /** Each quality's size is the size the camera then writes a recording at. */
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

        assertNotNull(cameraView.getVideoSize(CameraView.Quality.HIGH));
        assertEquals(cameraView.getVideoSize(CameraView.Quality.HIGH),
                cameraView.getVideoSize(CameraView.Quality.MAX));
        assertNotEquals(cameraView.getVideoSize(CameraView.Quality.HIGH),
                cameraView.getVideoSize(CameraView.Quality.MEDIUM));
    }

    /** A 4:3 shape narrows each quality to the camera's 4:3 size, as the recording does. */
    @Test
    public void aShapeAskedForNarrowsTheSize() throws Exception {
        cameraView.setAspectRatio(CameraView.AspectRatio.RATIO_4_3);
        open();

        assertEquals(new Size(640, 480), recordedAt(CameraView.Quality.HIGH));
    }

    /** The front camera answers for itself once the view switches to it. */
    @Test
    public void theFrontCameraAnswersForItself() throws Exception {
        open();
        cameraView.toggleCamera();
        FakeCamera2.idleMainLooper();
        assertEquals(CameraView.LensFacing.FRONT, cameraView.getLensFacing());

        assertEquals(new Size(1280, 720), recordedAt(CameraView.Quality.MEDIUM));
    }

    private void open() {
        cameraView.open();
        FakeCamera2.idleMainLooper();
        assertTrue(cameraView.isOpen());
    }

    /**
     * Asks the view for a quality's size, then records at that quality and checks that the camera
     * writes the recording at the same size.
     *
     * @return the size the view gave
     */
    private Size recordedAt(CameraView.Quality quality) throws Exception {
        Size said = cameraView.getVideoSize(quality);
        cameraView.setQuality(quality);
        FakeCamera2.idleMainLooper();
        cameraView.startRecording(folder.newFile(quality + ".mp4"));
        FakeCamera2.idleMainLooper();
        assertTrue("the recording should have started", cameraView.isRecording());
        ICameraModule module = ReflectionHelpers.getField(cameraView, "mCameraModule");
        VideoSession session = ReflectionHelpers.getField(module, "mActiveSession");
        VideoSession.VideoSurface surface = ReflectionHelpers.getField(session, "mVideoSurface");
        Size written = new Size(surface.getWidth(), surface.getHeight());
        cameraView.stopRecording();
        FakeCamera2.idleMainLooper();
        assertEquals("what " + quality + " was said to record at", written, said);
        return said;
    }
}
