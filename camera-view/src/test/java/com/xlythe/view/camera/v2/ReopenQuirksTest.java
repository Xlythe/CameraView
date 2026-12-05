package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraMetadata;
import android.view.Surface;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.stream.VideoRecorder;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;

import java.io.File;
import java.lang.reflect.Field;

/**
 * The device quirks that close the camera and open it again for a new session, run through the
 * real session machinery: on a phone a quirk names, a new session comes with a new camera device,
 * and on a phone none names, it comes on the camera that stayed open.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class})
public class ReopenQuirksTest {
    private final Context context = RuntimeEnvironment.getApplication();
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    /** Where a recording is written. */
    private File video;
    /** An encoder's stream, attached by the tests that stream. */
    private Stream stream;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        video = new File(context.getCacheDir(), "reopen-quirks.mp4");
    }

    @After
    public void tearDown() {
        if (module != null) {
            module.close();
            FakeCamera2.idleMainLooper();
            cameraView.release();
        }
        if (stream != null) {
            stream.release();
        }
        video.delete();
        ShadowCallbackCameraCaptureSession.reset();
    }

    /**
     * An Exynos 7870 Samsung crashes on a new session on an open camera, so a new quality closes
     * the camera and opens it again, and the new session starts on the new device.
     */
    @Test
    public void anExynos7870SamsungReopensTheCameraForANewSession() throws Exception {
        exynos7870();
        open(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL);
        CameraDevice before = device();
        int sessions = ShadowCallbackCameraCaptureSession.getRepeatingRequests().size();

        module.setQuality(CameraView.Quality.MEDIUM);
        FakeCamera2.idleMainLooper();

        assertNotNull(device());
        assertNotSame("a new camera device", before, device());
        assertTrue("the new session started",
                ShadowCallbackCameraCaptureSession.getRepeatingRequests().size() > sessions);
    }

    /** Its recording starts on the camera opened again for it. */
    @Test
    public void anExynos7870SamsungRecordsOnTheCameraOpenedAgain() throws Exception {
        exynos7870();
        open(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL);
        CameraDevice before = device();

        module.startRecording(video);
        FakeCamera2.idleMainLooper();

        assertNotSame(before, device());
        assertTrue("recording", activeSession() instanceof VideoSession);
        module.stopRecording();
        FakeCamera2.idleMainLooper();
    }

    /**
     * A session asked for while the camera is closing to open again takes the place of the one
     * it was opening for, as it would have followed it on a camera that stays open.
     */
    @Test
    public void aSessionAskedForWhileTheCameraReopensTakesItsPlace() throws Exception {
        exynos7870();
        open(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL);

        module.setQuality(CameraView.Quality.MEDIUM);
        stream = new Stream();
        module.attachSurface(stream);
        FakeCamera2.idleMainLooper();

        assertTrue("the stream's session started", activeSession() instanceof StreamSession);
    }

    /** A camera closed while it reopens stays closed, and starts no session. */
    @Test
    public void aCameraClosedWhileItReopensStaysClosed() throws Exception {
        exynos7870();
        open(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL);

        module.setQuality(CameraView.Quality.MEDIUM);
        module.close();
        FakeCamera2.idleMainLooper();

        assertNull(device());
        assertNull(activeSession());
    }

    /** A LEGACY camera up to API 32 deadlocks on a new session, so it is opened again too. */
    @Test
    @Config(sdk = 29)
    public void aLegacyCameraReopensForANewSessionUpToApi32() throws Exception {
        open(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY);
        CameraDevice before = device();

        module.setQuality(CameraView.Quality.MEDIUM);
        FakeCamera2.idleMainLooper();

        assertNotSame(before, device());
    }

    /** From API 33 a LEGACY camera keeps its camera open, as before. */
    @Test
    @Config(sdk = 33)
    public void aLegacyCameraKeepsItsCameraOpenFromApi33() throws Exception {
        open(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY);
        CameraDevice before = device();

        module.setQuality(CameraView.Quality.MEDIUM);
        FakeCamera2.idleMainLooper();

        assertSame(before, device());
    }

    /** Every other phone starts a new session on the camera that stayed open, as before. */
    @Test
    public void anUnlistedPhoneKeepsItsCameraOpenForANewSession() throws Exception {
        open(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL);
        CameraDevice before = device();
        int sessions = ShadowCallbackCameraCaptureSession.getRepeatingRequests().size();

        module.setQuality(CameraView.Quality.MEDIUM);
        FakeCamera2.idleMainLooper();

        assertSame(before, device());
        assertTrue(ShadowCallbackCameraCaptureSession.getRepeatingRequests().size() > sessions);
    }

    private void open(int hardwareLevel) {
        FakeCamera2.addBackAndFrontCameras(context, true /* faceDetection */, hardwareLevel);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        module.open();
        FakeCamera2.idleMainLooper();
    }

    /** Has Build describe a Galaxy J7 (2017), on an Exynos 7870. */
    private static void exynos7870() {
        ShadowBuild.setManufacturer("samsung");
        ShadowBuild.setBrand("samsung");
        ShadowBuild.setModel("SM-J730F");
        ShadowBuild.setDevice("j7y17lte");
        ShadowBuild.setHardware("samsungexynos7870");
    }

    /** The camera device the module has open, read where it keeps it. */
    private CameraDevice device() throws ReflectiveOperationException {
        Field field = Camera2Module.class.getDeclaredField("mCameraDevice");
        field.setAccessible(true);
        return (CameraDevice) field.get(module);
    }

    /** The session the module is running, read where it keeps it. */
    private Camera2Module.Session activeSession() throws ReflectiveOperationException {
        Field field = Camera2Module.class.getDeclaredField("mActiveSession");
        field.setAccessible(true);
        return (Camera2Module.Session) field.get(module);
    }

    /** An encoder's input, as a stream hands the camera one. */
    private static final class Stream implements VideoRecorder.SurfaceProvider {
        /** What the stream's frames would be written into. */
        private final SurfaceTexture texture = new SurfaceTexture(0);
        /** The surface handed to the camera. */
        private final Surface surface = new Surface(texture);

        @Override
        public Surface getSurface(int width, int height, int orientation, boolean flipped) {
            return surface;
        }

        void release() {
            surface.release();
            texture.release();
        }
    }
}
