package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CaptureRequest;
import android.view.Surface;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowTemplatedCameraDevice;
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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The device quirks that change how the Camera2 backend records, run through the real session
 * machinery: on a phone a quirk names, what it changes, and on a phone none names, nothing.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowCallbackCameraCaptureSession.class,
        ShadowTemplatedCameraDevice.class})
public class RecordingQuirksTest {
    private final Context context = RuntimeEnvironment.getApplication();
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    /** Where a recording is written. */
    private File video;
    /** Where a picture taken while recording would be written. */
    private File picture;
    /** How many pictures failed. */
    private final AtomicInteger failures = new AtomicInteger();
    /** An encoder's stream, attached by the tests that stream. */
    private Stream stream;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        ShadowTemplatedCameraDevice.reset();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}
            @SuppressWarnings("deprecation")
            @Override public void onFailure() { failures.incrementAndGet(); }
        });
        module = new Camera2Module(cameraView);
        video = new File(context.getCacheDir(), "recording-quirks.mp4");
        picture = new File(context.getCacheDir(), "recording-quirks.jpg");
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        if (stream != null) {
            stream.release();
        }
        video.delete();
        picture.delete();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowTemplatedCameraDevice.reset();
    }

    /**
     * A Galaxy A53 loses a picture taken while recording, so it records without a still, and a
     * picture asked for is refused before it reaches the camera.
     */
    @Test
    public void aGalaxyA53RecordsWithoutAStill() throws Exception {
        phone("samsung", "samsung", "SM-A536B");
        assertFalse(module.isSnapshotWhileRecordingSupported());

        startRecording();
        assertEquals("the preview and the recorder", 2, activeSession().getSurfaces().size());
        int captures = ShadowCallbackCameraCaptureSession.getCaptures().size();
        module.takePicture(picture);
        FakeCamera2.idleMainLooper();

        assertEquals("the picture is refused", 1, failures.get());
        assertEquals("before it reaches the camera",
                captures, ShadowCallbackCameraCaptureSession.getCaptures().size());
    }

    /** Every other phone records beside a still, as it always has. */
    @Test
    public void anUnlistedPhoneRecordsBesideAStill() throws Exception {
        assertTrue(module.isSnapshotWhileRecordingSupported());

        startRecording();

        assertEquals("the preview, the still and the recorder",
                3, activeSession().getSurfaces().size());
    }

    /** A Pixel 5 loses a picture taken while its front camera records, and only its front. */
    @Test
    public void aPixel5RecordsWithoutAStillOnlyOnItsFrontCamera() {
        phone("Google", "google", "Pixel 5");
        assertTrue("its back camera keeps one", module.isSnapshotWhileRecordingSupported());

        module.setLensFacing(CameraView.LensFacing.FRONT);

        assertFalse(module.isSnapshotWhileRecordingSupported());
    }

    /**
     * A Pixel 8's front camera records noise under the record template's intent, so its
     * recording asks for the preview's, from the record template still.
     */
    @Test
    public void aPixel8RecordsWithThePreviewIntentOnItsFrontCamera() throws Exception {
        phone("Google", "google", "Pixel 8");
        module.setLensFacing(CameraView.LensFacing.FRONT);

        startRecording();

        assertTrue(ShadowTemplatedCameraDevice.getTemplates()
                .contains(CameraDevice.TEMPLATE_RECORD));
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW),
                recordingIntent());
    }

    /** Its back camera records as every other phone does. */
    @Test
    public void aPixel8RecordsAsBeforeOnItsBackCamera() throws Exception {
        phone("Google", "google", "Pixel 8");

        startRecording();

        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD),
                recordingIntent());
    }

    /** A TCL underexposes under the record template, so it records from the preview's. */
    @Test
    public void aTclRecordsFromThePreviewTemplate() throws Exception {
        phone("TCL", "TCL", "T790Y");

        startRecording();

        assertFalse("no request is built from the record template",
                ShadowTemplatedCameraDevice.getTemplates().contains(CameraDevice.TEMPLATE_RECORD));
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW),
                recordingIntent());
    }

    /** Every other phone records from the record template, with its intent, as before. */
    @Test
    public void anUnlistedPhoneRecordsFromTheRecordTemplate() throws Exception {
        startRecording();

        assertTrue(ShadowTemplatedCameraDevice.getTemplates()
                .contains(CameraDevice.TEMPLATE_RECORD));
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD),
                recordingIntent());
    }

    /** A Huawei's preview lags beside the record template, an encoder's stream included. */
    @Test
    public void aHuaweiStreamsToAnEncoderWithThePreviewIntent() {
        phone("HUAWEI", "HUAWEI", "ELS-NX9");

        startStreaming();

        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW),
                repeatingIntent());
    }

    /** Every other phone names the record intent on an encoder's stream, as before. */
    @Test
    public void anUnlistedPhoneStreamsToAnEncoderWithTheRecordIntent() {
        startStreaming();

        assertTrue(ShadowTemplatedCameraDevice.getTemplates()
                .contains(CameraDevice.TEMPLATE_RECORD));
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD),
                repeatingIntent());
    }

    private void startRecording() {
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(video);
        FakeCamera2.idleMainLooper();
    }

    private void startStreaming() {
        module.open();
        FakeCamera2.idleMainLooper();
        stream = new Stream();
        module.attachSurface(stream);
        FakeCamera2.idleMainLooper();
    }

    /** The capture intent of the recording's repeating request. */
    private Integer recordingIntent() throws ReflectiveOperationException {
        assertTrue("recording", activeSession() instanceof VideoSession);
        return repeatingIntent();
    }

    /** The capture intent of the request the camera is repeating. */
    private static Integer repeatingIntent() {
        CaptureRequest request = ShadowCallbackCameraCaptureSession.getLastRepeatingRequest();
        assertNotNull("a repeating request", request);
        return request.get(CaptureRequest.CONTROL_CAPTURE_INTENT);
    }

    /** The session the module is running, read where the module keeps it. */
    private Camera2Module.Session activeSession() throws ReflectiveOperationException {
        Field field = Camera2Module.class.getDeclaredField("mActiveSession");
        field.setAccessible(true);
        return (Camera2Module.Session) field.get(module);
    }

    /** Has Build describe a phone. */
    private static void phone(String manufacturer, String brand, String model) {
        ShadowBuild.setManufacturer(manufacturer);
        ShadowBuild.setBrand(brand);
        ShadowBuild.setModel(model);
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
