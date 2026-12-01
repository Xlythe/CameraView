package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.OpenCameras;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConcurrentCameraManager;
import com.xlythe.view.camera.shadow.ShadowGeotaggingMediaRecorder;
import com.xlythe.view.camera.shadow.ShadowRefusingCameraDevice;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCameraManager;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;

/**
 * Two Camera2 views in one app: the back camera in one, the front in the other.
 *
 * <p>Where the device lists the two as streaming together, both open, and both sessions are held
 * to the sizes the platform promises cameras streaming together until one closes. Where it does
 * not, the second opens as it always has, the camera service deciding: one activity's view
 * opening before the last activity's onStop() closes its own has to keep working.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowConcurrentCameraManager.class,
        ShadowGeotaggingMediaRecorder.class,
        ShadowRefusingCameraDevice.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class ConcurrentCamera2Test {
    private Context context;
    private FakeCamera2.TestCameraView backView;
    private FakeCamera2.TestCameraView frontView;
    private Camera2Module back;
    private Camera2Module front;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        OpenCameras.resetForTesting();
        ShadowConcurrentCameraManager.reset();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowGeotaggingMediaRecorder.forgetLocation();
        FakeCamera2.addBackAndFrontCameras(context);
        backView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        frontView = FakeCamera2.laidOutCameraView(context, 360, 480);
        back = new Camera2Module(backView);
        front = new Camera2Module(frontView);
        front.setLensFacing(CameraView.LensFacing.FRONT);
    }

    @After
    public void tearDown() {
        front.close();
        back.close();
        FakeCamera2.idleMainLooper();
        backView.release();
        frontView.release();
        OpenCameras.resetForTesting();
    }

    @Nullable
    private static Camera2Module.Session activeSession(@NonNull Camera2Module module) {
        return ReflectionHelpers.getField(module, "mActiveSession");
    }

    @NonNull
    private static Size previewSize(@NonNull Camera2Module module) {
        Camera2Module.Session session = activeSession(module);
        assertNotNull("the camera has no session", session);
        SessionImpl.CameraSurface surface = ((PreviewSession) session).getPreviewSurface();
        return new Size(surface.getWidth(), surface.getHeight());
    }

    private static boolean fits(@NonNull Size size, @NonNull Size cap) {
        return size.getWidth() <= cap.getWidth() && size.getHeight() <= cap.getHeight();
    }

    @Test
    public void twoCamerasTheDeviceStreamsTogetherBothOpen() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
                FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID);
        back.open();
        FakeCamera2.idleMainLooper();
        Size alone = previewSize(back);
        assertFalse(back.isBesideOtherCameras());

        front.open();
        FakeCamera2.idleMainLooper();

        assertNotNull("the front camera should have opened", activeSession(front));
        assertNotNull("the back camera should still be open", activeSession(back));
        assertTrue(back.isBesideOtherCameras());
        assertTrue(front.isBesideOtherCameras());
        assertTrue("the back preview should be rebuilt to the concurrent size, not " + alone,
                fits(previewSize(back), Camera2Module.CONCURRENT_PREVIEW_SIZE));
        assertTrue(fits(previewSize(front), Camera2Module.CONCURRENT_PREVIEW_SIZE));
        assertFalse("alone, the preview is larger than the concurrent size: " + alone,
                fits(alone, Camera2Module.CONCURRENT_PREVIEW_SIZE));
    }

    @Test
    public void theCameraLeftOpenGoesBackToItsOwnSizes() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
                FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID);
        back.open();
        FakeCamera2.idleMainLooper();
        Size alone = previewSize(back);
        front.open();
        FakeCamera2.idleMainLooper();

        front.close();
        FakeCamera2.idleMainLooper();

        assertFalse(back.isBesideOtherCameras());
        assertEquals(alone, previewSize(back));
    }

    @Test
    public void handingOverToTheOtherLensWithoutConcurrentSetsOpensAsEver() {
        // Activity A's view has the back camera, and activity B's opens the front one in its
        // onStart(), before A's onStop(). The device lists no cameras as streaming together.
        back.open();
        FakeCamera2.idleMainLooper();

        front.open();
        FakeCamera2.idleMainLooper();
        assertNotNull("B is not turned away", activeSession(front));
        assertFalse(front.isBesideOtherCameras());
        assertFalse("nobody shrinks for a camera opened as ever", back.isBesideOtherCameras());

        // A's onStop().
        back.close();
        FakeCamera2.idleMainLooper();
        assertNotNull(activeSession(front));
        assertEquals("A's entry is gone", 1, OpenCameras.countHolders());
    }

    @Test
    public void handingOverTheSameCameraGivesItToTheNewestView() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
                FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID);
        front.setLensFacing(CameraView.LensFacing.BACK);
        back.open();
        FakeCamera2.idleMainLooper();

        // B's onStart(), before A's onStop().
        front.open();
        FakeCamera2.idleMainLooper();
        assertNotNull("the newest open has the camera", activeSession(front));
        assertEquals("A's entry went with the camera", 1, OpenCameras.countHolders());

        // A's onStop().
        back.close();
        FakeCamera2.idleMainLooper();
        assertNotNull(activeSession(front));
        assertFalse(front.isBesideOtherCameras());
        assertEquals(1, OpenCameras.countHolders());
    }

    @Test
    public void aCameraThatFailedDoesNotKeepTheNextViewOut() {
        front.setLensFacing(CameraView.LensFacing.BACK);
        // Every session refused: the back view's camera fails, and nobody closes the view.
        ShadowRefusingCameraDevice.setMaxOutputs(0);
        back.open();
        FakeCamera2.idleMainLooper();
        assertEquals("ERROR", statusOf(backView));
        ShadowRefusingCameraDevice.setMaxOutputs(Integer.MAX_VALUE);

        front.open();
        FakeCamera2.idleMainLooper();

        assertNotNull("the failed view no longer has the camera", activeSession(front));
        assertEquals("nor an entry", 1, OpenCameras.countHolders());
    }

    @Test
    public void aRecordingAtFullSizeIsNotShrunkForANewcomer() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
                FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID);
        File output = new File(context.getCacheDir(), "concurrent-test.mp4");
        back.open();
        FakeCamera2.idleMainLooper();
        back.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertTrue(back.isRecording());

        front.open();
        FakeCamera2.idleMainLooper();

        assertNotNull("the newcomer opens as it always has", activeSession(front));
        assertTrue(back.isRecording());
        assertFalse("a recording cannot shrink to make room", back.isBesideOtherCameras());
        assertFalse(front.isBesideOtherCameras());
        back.stopRecording();
        FakeCamera2.idleMainLooper();
        if (!output.delete()) {
            output.deleteOnExit();
        }
    }

    @Test
    public void besideAnotherCameraARecordingCarriesNoStill() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
                FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID);
        File output = new File(context.getCacheDir(), "concurrent-test.mp4");
        back.open();
        FakeCamera2.idleMainLooper();
        front.open();
        FakeCamera2.idleMainLooper();

        back.startRecording(output);
        FakeCamera2.idleMainLooper();

        Camera2Module.Session session = activeSession(back);
        assertTrue(session instanceof VideoSession);
        assertFalse("beside another camera, the recording is the one output",
                ((VideoSession) session).hasStillCapture());
        back.stopRecording();
        FakeCamera2.idleMainLooper();
        if (!output.delete()) {
            output.deleteOnExit();
        }
    }

    @Test
    public void itPromisesTheOtherLensWhereTheDeviceStreamsBothTogether() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
                FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID);

        // Neither camera is open yet.
        assertTrue(back.canStreamWith(CameraView.LensFacing.FRONT));
        assertTrue(front.canStreamWith(CameraView.LensFacing.BACK));
        assertTrue(backView.canStreamWith(CameraView.LensFacing.FRONT));
    }

    @Test
    public void whereItPromisesTheOtherLensBothOpenBesideEachOtherAndRecord() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
                FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID);
        assertTrue(back.canStreamWith(CameraView.LensFacing.FRONT));
        File backOutput = new File(context.getCacheDir(), "concurrent-back.mp4");
        File frontOutput = new File(context.getCacheDir(), "concurrent-front.mp4");
        back.open();
        FakeCamera2.idleMainLooper();
        front.open();
        FakeCamera2.idleMainLooper();
        assertTrue(back.isBesideOtherCameras());
        assertTrue(front.isBesideOtherCameras());
        assertTrue("the answer stands once both are open",
                back.canStreamWith(CameraView.LensFacing.FRONT));

        back.startRecording(backOutput);
        front.startRecording(frontOutput);
        FakeCamera2.idleMainLooper();

        assertTrue(back.isRecording());
        assertTrue(front.isRecording());
        assertTrue(back.isBesideOtherCameras());
        assertTrue(front.isBesideOtherCameras());
        back.stopRecording();
        front.stopRecording();
        FakeCamera2.idleMainLooper();
        for (File output : new File[] {backOutput, frontOutput}) {
            if (!output.delete()) {
                output.deleteOnExit();
            }
        }
    }

    @Test
    public void itPromisesNothingWhereTheDeviceListsNoSetWithBoth() {
        assertFalse(back.canStreamWith(CameraView.LensFacing.FRONT));
        assertFalse(front.canStreamWith(CameraView.LensFacing.BACK));
    }

    @Test
    public void itPromisesNothingForItsOwnLens() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
                FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID);

        assertFalse(back.canStreamWith(CameraView.LensFacing.BACK));
        assertFalse(front.canStreamWith(CameraView.LensFacing.FRONT));
    }

    @Test
    public void itPromisesNothingForALensTheDeviceLacks() {
        // Two back cameras that stream together, and no front one.
        ShadowCameraManager cameras = Shadow.extract(context.getSystemService(CameraManager.class));
        cameras.removeCamera(FakeCamera2.FRONT_ID);
        FakeCamera2.addCamera(context, "2", CameraMetadata.LENS_FACING_BACK, 90);
        ShadowConcurrentCameraManager.setConcurrentCameraIds(FakeCamera2.BACK_ID, "2");

        assertFalse(back.canStreamWith(CameraView.LensFacing.FRONT));
    }

    /** The view's lifecycle status, which has no public accessor. */
    @NonNull
    private static String statusOf(@NonNull CameraView view) {
        Object status = ReflectionHelpers.callInstanceMethod(CameraView.class, view, "getStatus");
        return String.valueOf(status);
    }
}
