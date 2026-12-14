package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.graphics.RectF;
import android.view.View;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CameraViewAccess;
import com.xlythe.view.camera.OpenCameras;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.GlFrame;
import com.xlythe.view.camera.gl.RecordingInset;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConcurrentCameraManager;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.concurrent.TimeUnit;

/**
 * A recording inset between two Camera2 views on the back and front cameras: what it asks of
 * them, the other preview read into it while this camera is open, and what takes it off.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowConcurrentCameraManager.class,
        ShadowFrameSurfaceTexture.class,
        ShadowRecordingGles20.class})
public class Camera2RecordingInsetTest {
    /** Where the tests put the inset: the top right corner. */
    private static final RectF CORNER = new RectF(0.6f, 0.05f, 0.95f, 0.4f);

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The view recording, on the back camera. */
    private FakeCamera2.TestCameraView back;
    /** The view inset into it, on the front camera. */
    private FakeCamera2.TestCameraView front;

    @Before
    public void setUp() {
        Application context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        OpenCameras.resetForTesting();
        ShadowConcurrentCameraManager.reset();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowFrameSurfaceTexture.reset();
        FakeCamera2.addBackAndFrontCameras(context);
        back = laidOut(context, 1080, 1920);
        front = laidOut(context, 360, 480);
        front.setLensFacing(CameraView.LensFacing.FRONT);
    }

    @After
    public void tearDown() {
        front.close();
        back.close();
        FakeCamera2.idleMainLooper();
        back.release();
        front.release();
        OpenCameras.resetForTesting();
        ShadowConcurrentCameraManager.reset();
    }

    /** Two cameras the device streams together can be recorded together. */
    @Test
    public void camerasStreamingTogetherCanBeRecordedTogether() {
        openBoth(true);

        assertTrue(back.isRecordingInsetSupported(front));
        assertTrue(front.isRecordingInsetSupported(back));
        assertFalse("a view can't inset itself", back.isRecordingInsetSupported(back));
    }

    /** Cameras the device does not stream together can't be. */
    @Test
    public void camerasThatDoNotStreamTogetherCannot() {
        openBoth(false);

        assertFalse(back.isRecordingInsetSupported(front));
        assertThrows(IllegalStateException.class, () -> back.setRecordingInset(front, CORNER));
        assertNull(CameraViewAccess.getRecordingInset(back));
    }

    /** A closed camera can't be. */
    @Test
    public void aClosedCameraCannot() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
                FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID);
        back.open();
        FakeCamera2.idleMainLooper();

        assertFalse(back.isRecordingInsetSupported(front));
    }

    /**
     * The inset draws in the frame renderer's place, and the view reads the other preview into
     * it; the app sees no renderer of its own.
     */
    @Test
    public void theInsetDrawsTheOtherPreview() {
        openBoth(true);

        back.setRecordingInset(front, CORNER);
        FakeCamera2.idleMainLooper();

        RecordingInset inset = CameraViewAccess.getRecordingInset(back);
        assertNotNull(inset);
        assertEquals(CORNER, inset.getBounds());
        assertSame("the inset draws the frames", inset, module(back).getFrameRenderer());
        assertNull("the app set no renderer", back.getFrameRenderer());
        assertTrue("the other preview is read", inset.getReads() > 0);
        assertTrue(inset.hasPendingPicture());
        assertFalse("a view that insets this one can't be inset into it",
                front.isRecordingInsetSupported(back));

        int reads = inset.getReads();
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS);
        assertTrue("read again, about 15 times a second: " + (inset.getReads() - reads),
                inset.getReads() - reads >= 10 && inset.getReads() - reads <= 16);
    }

    /** Null for both takes the inset off, and the camera's own frames show again. */
    @Test
    public void nullTakesTheInsetOff() {
        openBoth(true);
        back.setRecordingInset(front, CORNER);
        FakeCamera2.idleMainLooper();
        RecordingInset inset = CameraViewAccess.getRecordingInset(back);

        back.setRecordingInset(null, null);
        FakeCamera2.idleMainLooper();

        assertNull(CameraViewAccess.getRecordingInset(back));
        assertNull(module(back).getFrameRenderer());
        int reads = inset.getReads();
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS);
        assertEquals("the other preview is no longer read", reads, inset.getReads());
        assertFalse(inset.hasPendingPicture());
    }

    /** An app's renderer takes the inset off, and stops it being set again. */
    @Test
    public void anAppRendererTakesTheInsetOff() {
        openBoth(true);
        back.setRecordingInset(front, CORNER);
        FakeCamera2.idleMainLooper();
        FrameRenderer renderer = new FrameRenderer() {
            @Override public boolean onDrawFrame(@NonNull GlFrame frame) {
                frame.drawCameraFrame();
                return true;
            }
        };

        back.setFrameRenderer(renderer);
        FakeCamera2.idleMainLooper();

        assertNull(CameraViewAccess.getRecordingInset(back));
        assertSame(renderer, back.getFrameRenderer());
        assertFalse(back.isRecordingInsetSupported(front));
    }

    /**
     * The inset stays through the camera closing and opening again: it stops reading the other
     * preview while closed, and starts again once open.
     */
    @Test
    public void theInsetStaysThroughAReopen() {
        openBoth(true);
        back.setRecordingInset(front, CORNER);
        FakeCamera2.idleMainLooper();
        RecordingInset inset = CameraViewAccess.getRecordingInset(back);

        back.close();
        FakeCamera2.idleMainLooper();
        int reads = inset.getReads();
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS);
        assertEquals("nothing is read while the camera is closed", reads, inset.getReads());
        assertFalse("and the inset is hidden", inset.hasPendingPicture());

        back.open();
        FakeCamera2.idleMainLooper();
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS);

        assertSame(inset, CameraViewAccess.getRecordingInset(back));
        assertSame(inset, module(back).getFrameRenderer());
        assertTrue("read again once open", inset.getReads() > reads);
    }

    /** The inset hides while the other camera is closed, and shows once it opens again. */
    @Test
    public void theInsetHidesWhileTheOtherCameraIsClosed() {
        openBoth(true);
        back.setRecordingInset(front, CORNER);
        FakeCamera2.idleMainLooper();
        RecordingInset inset = CameraViewAccess.getRecordingInset(back);

        front.close();
        FakeCamera2.idleMainLooper();
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS);
        assertFalse("hidden while the other camera is closed", inset.hasPendingPicture());
        assertSame("but still set", inset, CameraViewAccess.getRecordingInset(back));

        int reads = inset.getReads();
        front.open();
        FakeCamera2.idleMainLooper();
        // A closed view replaces its preview with a new one, which a window would lay out.
        layOut(front, 360, 480);
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS);
        assertTrue("read again once the other camera opens", inset.getReads() > reads);
        assertTrue(inset.hasPendingPicture());
    }

    /** Bounds outside the frame, empty ones, or half a pair are refused. */
    @Test
    public void badBoundsAreRefused() {
        openBoth(true);

        assertThrows(IllegalArgumentException.class,
                () -> back.setRecordingInset(front, new RectF(0.5f, 0.5f, 1.2f, 0.9f)));
        assertThrows(IllegalArgumentException.class,
                () -> back.setRecordingInset(front, new RectF(0.5f, 0.5f, 0.5f, 0.9f)));
        assertThrows(IllegalArgumentException.class, () -> back.setRecordingInset(front, null));
        assertThrows(IllegalArgumentException.class, () -> back.setRecordingInset(null, CORNER));
        assertNull(CameraViewAccess.getRecordingInset(back));
    }

    /** The inset can't change during a recording, which would change what it records. */
    @Test
    public void theInsetCantChangeDuringARecording() throws Exception {
        openBoth(true);
        back.startRecording(folder.newFile("a.mp4"));
        FakeCamera2.idleMainLooper();
        assertTrue(back.isRecording());

        assertThrows(IllegalStateException.class, () -> back.setRecordingInset(front, CORNER));

        back.stopRecording();
        FakeCamera2.idleMainLooper();
    }

    /** Opens both cameras, listed as streaming together or not. */
    private void openBoth(boolean together) {
        if (together) {
            ShadowConcurrentCameraManager.setConcurrentCameraIds(
                    FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID);
        }
        back.open();
        FakeCamera2.idleMainLooper();
        front.open();
        FakeCamera2.idleMainLooper();
        assertTrue(back.isOpen());
        assertTrue(front.isOpen());
    }

    @NonNull
    private static Camera2Module module(@NonNull CameraView view) {
        return (Camera2Module) CameraViewAccess.getCameraModule(view);
    }

    /** A view measured and laid out, so its preview has a size to read at. */
    @NonNull
    private static FakeCamera2.TestCameraView laidOut(
            @NonNull Application context, int width, int height) {
        FakeCamera2.TestCameraView view = new FakeCamera2.TestCameraView(context);
        layOut(view, width, height);
        return view;
    }

    /** Measures and lays out the view and its preview, as a window would. */
    private static void layOut(@NonNull View view, int width, int height) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);
    }
}
