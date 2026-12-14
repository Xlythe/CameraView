package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.media.FakeImage;
import android.media.ImageReader;

import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResultRecorder;
import com.xlythe.view.camera.CaptureResultsAccess;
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
import org.robolectric.shadows.ShadowPausedAsyncTask;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;

/**
 * A picture or recording asked of Camera2 while the lens switches waits for the next camera and
 * is then taken (#703). The switch closes the camera and opens the other one, and the view stays
 * open throughout, so an app has nothing to wait for. Each capture here is asked for on the line
 * after the switch, before the main looper runs again.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class})
public class Camera2CaptureDuringSwitchTest {
    /** The smallest JPEG that Exif can be written into. */
    private static final byte[] EMPTY_JPEG = {
            (byte) 0xFF, (byte) 0xD8, // SOI
            (byte) 0xFF, (byte) 0xD9, // EOI
    };

    /** Holds the files the captures write, and deletes them after each test. */
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The view under test, on Camera2. */
    private FakeCamera2.TestCameraView cameraView;

    @Before
    public void setUp() {
        Application context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(context);
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        // The picture's write runs on AsyncTask's pool; inline, it finishes within the test.
        ShadowPausedAsyncTask.overrideExecutor(Runnable::run);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        assertEquals(CameraView.Backend.CAMERA2, cameraView.getBackend());
        cameraView.open();
        FakeCamera2.idleMainLooper();
        assertTrue("the camera opens", cameraView.isOpen());
    }

    @After
    public void tearDown() {
        cameraView.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    /** A recording asked for as the lens switches is recorded by the next camera. */
    @Test
    public void aRecordingAskedForDuringASwitchIsRecordedOnTheNextLens() throws Exception {
        File file = folder.newFile("a.mp4");
        CaptureResultRecorder recording = new CaptureResultRecorder();

        cameraView.toggleCamera();
        cameraView.startRecording(file, recording);
        assertTrue("it counts as recording from when it is asked for", cameraView.isRecording());
        FakeCamera2.idleMainLooper();

        assertEquals(CameraView.LensFacing.FRONT, cameraView.getLensFacing());
        assertTrue("nothing is reported yet: " + recording.results(),
                recording.results().isEmpty());
        assertTrue(cameraView.isRecording());
        Object session = ReflectionHelpers.getField(module(), "mActiveSession");
        assertTrue("the next camera records into " + session, session instanceof VideoSession
                && ((VideoSession) session).isRecording());

        cameraView.stopRecording();
        FakeCamera2.idleMainLooper();
        CaptureResultsAccess.awaitReports();
        FakeCamera2.idleMainLooper();
        assertEquals(file, recording.awaitSuccess().getFile());
        assertEquals("one report", 1, recording.results().size());
    }

    /** A picture asked for as the lens switches is taken by the next camera. */
    @Test
    public void aPictureAskedForDuringASwitchIsTakenOnTheNextLens() throws Exception {
        File file = folder.newFile("a.jpg");
        CaptureResultRecorder picture = new CaptureResultRecorder();

        cameraView.toggleCamera();
        cameraView.takePicture(file, picture);
        FakeCamera2.idleMainLooper();
        deliverFrame();

        assertEquals(CameraView.LensFacing.FRONT, cameraView.getLensFacing());
        assertEquals(file, picture.awaitSuccess().getFile());
    }

    /** A recording stopped before the next camera opens is called off, and nothing records. */
    @Test
    public void aRecordingStoppedBeforeTheNextLensOpensIsCancelled() throws Exception {
        CaptureResultRecorder recording = new CaptureResultRecorder();

        cameraView.toggleCamera();
        cameraView.startRecording(folder.newFile("a.mp4"), recording);
        cameraView.stopRecording();

        recording.awaitError(CameraError.Cancelled.class);
        assertFalse(cameraView.isRecording());
        FakeCamera2.idleMainLooper();
        assertFalse("nothing records once the camera is open", cameraView.isRecording());
        assertEquals("one report", 1, recording.results().size());
        assertTrue("the camera stays open", cameraView.isOpen());
    }

    /** Closing the camera before the next one opens calls off what waits for it. */
    @Test
    public void closingBeforeTheNextLensOpensCancelsWhatWaits() throws Exception {
        CaptureResultRecorder recording = new CaptureResultRecorder();
        CaptureResultRecorder picture = new CaptureResultRecorder();

        cameraView.toggleCamera();
        cameraView.startRecording(folder.newFile("a.mp4"), recording);
        cameraView.takePicture(folder.newFile("a.jpg"), picture);
        cameraView.close();
        FakeCamera2.idleMainLooper();

        recording.awaitError(CameraError.Cancelled.class);
        picture.awaitError(CameraError.Cancelled.class);
        assertFalse(cameraView.isRecording());
    }

    /** The view's Camera2 module. */
    private Camera2Module module() {
        return ReflectionHelpers.getField(cameraView, "mCameraModule");
    }

    /** Hands the picture session's reader the JPEG the camera took. */
    private void deliverFrame() {
        ImageReader reader = ShadowInjectableImageReader.latestReader();
        assertNotNull("the picture session should have made a reader", reader);
        ShadowInjectableImageReader.offerImage(reader, FakeImage.jpeg(1920, 1080, EMPTY_JPEG));
        FakeCamera2.idleMainLooper();
        FakeCamera2.idleMainLooper();
    }
}
