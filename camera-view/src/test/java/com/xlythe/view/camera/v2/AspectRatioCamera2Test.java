package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.ImageFormat;
import android.media.ImageReader;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Size;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamera;

import java.io.File;

/**
 * The shape of Camera2's pictures, apart from the preview's: a ratio asked for takes the largest
 * size of that shape whatever it costs, AUTO keeps matching the preview, and a change while the
 * camera is open rebuilds the session around the new shape.
 *
 * <p>The fake camera lists 1920x1080 and 1280x720, which are 16:9, and 640x480, which is 4:3.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class})
public class AspectRatioCamera2Test {
    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    /** Where a recording goes. */
    private File output;

    /** How long the camera may take to start configuring a session the test holds. */
    private static final long HOLD_TIMEOUT_MILLIS = 5000;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        output = new File(context.getCacheDir(), "aspect-ratio.mp4");
    }

    @After
    public void tearDown() {
        ShadowConfigurableCameraDevice.releaseSessions();
        module.close();
        cameraView.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        ShadowCamera.clearCameraInfo();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    /** 4:3 takes 640x480, the only 4:3 size, though 16:9 offers more than twice the pixels. */
    @Test
    public void fourByThreeTakesTheLargestFourByThreeSize() {
        module.setAspectRatio(CameraView.AspectRatio.RATIO_4_3);
        open();

        assertEquals(FakeCamera2.SIZE_480P, stillSize());
    }

    /** A square is cropped from a 4:3 picture, so the camera is asked for one. */
    @Test
    public void aSquareIsTakenFromTheLargestFourByThreeSize() {
        module.setAspectRatio(CameraView.AspectRatio.RATIO_1_1);
        open();

        assertEquals(FakeCamera2.SIZE_480P, stillSize());
    }

    @Test
    public void sixteenByNineTakesTheLargestSixteenByNineSize() {
        module.setAspectRatio(CameraView.AspectRatio.RATIO_16_9);
        open();

        assertEquals(FakeCamera2.SIZE_1080P, stillSize());
    }

    /** A ratio overrides matching the preview turned off, which keeps its own setting. */
    @Test
    public void aRatioOverridesMatchingThePreview() {
        module.setMatchPreviewAspectRatio(false);
        module.setAspectRatio(CameraView.AspectRatio.RATIO_4_3);
        open();

        assertEquals(FakeCamera2.SIZE_480P, stillSize());
        assertEquals(false, module.isMatchPreviewAspectRatioEnabled());
    }

    /** AUTO, the default, takes what it took before: the largest size, with nothing to match. */
    @Test
    public void autoWithNothingToMatchTakesTheLargest() {
        module.setMatchPreviewAspectRatio(false);
        open();

        assertEquals(CameraView.AspectRatio.AUTO, module.getAspectRatio());
        assertEquals(FakeCamera2.SIZE_1080P, stillSize());
    }

    /** Changed while open, the session is rebuilt around a reader of the new shape. */
    @Test
    public void aChangeWhileOpenRebuildsTheSession() {
        module.setAspectRatio(CameraView.AspectRatio.RATIO_16_9);
        open();
        assertEquals(FakeCamera2.SIZE_1080P, stillSize());

        module.setAspectRatio(CameraView.AspectRatio.RATIO_4_3);
        FakeCamera2.idleMainLooper();

        assertEquals(FakeCamera2.SIZE_480P, stillSize());
    }

    /**
     * Changed as a recording stops, while the camera is still configuring the picture session
     * built to follow it, the change rebuilds that session once it is configured (#666). That
     * session was built for the shape before.
     */
    @Test
    @Config(shadows = {ShadowConfigurableCameraDevice.class})
    public void aChangeAsARecordingStopsRebuildsTheSessionAfterIt() throws Exception {
        module.setAspectRatio(CameraView.AspectRatio.RATIO_4_3);
        open();
        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertTrue("the recording should have started", module.isRecording());

        ShadowConfigurableCameraDevice.holdSessionsOffMainThread();
        module.stopRecording();
        idleUntilASessionIsHeld();
        module.setAspectRatio(CameraView.AspectRatio.RATIO_16_9);
        idle();
        ShadowConfigurableCameraDevice.releaseSessions();
        FakeCamera2.idleMainLooper();

        assertEquals(FakeCamera2.SIZE_1080P, stillSize());
    }

    /** Changed while the camera configures the session for the change before, it still applies. */
    @Test
    @Config(shadows = {ShadowConfigurableCameraDevice.class})
    public void aChangeWhileASessionIsConfiguredRebuildsIt() throws Exception {
        module.setAspectRatio(CameraView.AspectRatio.RATIO_16_9);
        open();

        ShadowConfigurableCameraDevice.holdSessionsOffMainThread();
        module.setAspectRatio(CameraView.AspectRatio.RATIO_4_3);
        idleUntilASessionIsHeld();
        module.setAspectRatio(CameraView.AspectRatio.RATIO_16_9);
        idle();
        ShadowConfigurableCameraDevice.releaseSessions();
        FakeCamera2.idleMainLooper();

        assertEquals(FakeCamera2.SIZE_1080P, stillSize());
    }

    /** Two changes in a row end at the second, though the first's session is still on its way. */
    @Test
    public void twoChangesInARowEndAtTheSecond() {
        module.setAspectRatio(CameraView.AspectRatio.RATIO_16_9);
        open();
        assertEquals(FakeCamera2.SIZE_1080P, stillSize());

        module.setAspectRatio(CameraView.AspectRatio.RATIO_4_3);
        module.setAspectRatio(CameraView.AspectRatio.RATIO_16_9);
        FakeCamera2.idleMainLooper();

        assertEquals(FakeCamera2.SIZE_1080P, stillSize());
    }

    private void open() {
        module.open();
        FakeCamera2.idleMainLooper();
    }

    /**
     * Runs the main looper and the closing thread until the camera is configuring a session it
     * holds, as a slow camera leaves one.
     */
    private static void idleUntilASessionIsHeld() throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + HOLD_TIMEOUT_MILLIS;
        while (ShadowConfigurableCameraDevice.getHeldSessions() == 0) {
            assertTrue("no session was asked for", SystemClock.elapsedRealtime() < deadline);
            idle();
            DeviceCloser.awaitIdleForTesting();
            // The configuring thread reaches the hold on its own schedule.
            Thread.sleep(5);
        }
        idle();
    }

    /** Runs what the main looper has now. */
    private static void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private static Size stillSize() {
        ImageReader reader = ShadowInjectableImageReader.latestReader(ImageFormat.JPEG);
        assertNotNull("the session should have made a still reader", reader);
        return new Size(reader.getWidth(), reader.getHeight());
    }
}
