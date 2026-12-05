package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.os.Build;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.lang.reflect.Field;
import java.util.EnumSet;
import java.util.List;

/**
 * One stabilization mode picked over the best available, on the Camera2 backend.
 *
 * <p>Run at API 29 and 37 on purpose: preview stabilization arrives in API 33, so only 37 offers
 * PREVIEW.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class StabilizationModeTest {
    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    private File output;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        FakeCamera2.addExposureAndStabilization(context, FakeCamera2.BACK_ID);
        // The front camera steadies recordings digitally, and has no OIS.
        FakeCamera2.setCharacteristic(context, FakeCamera2.FRONT_ID,
                CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES,
                new int[] {CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON});
        FakeCamera2.setCharacteristic(context, FakeCamera2.FRONT_ID,
                CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION,
                new int[] {CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF});
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        output = new File(context.getCacheDir(), "stabilization-mode-test.mp4");
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    @Test
    public void theModesOnOfferAreTheLenssWithOff() {
        open();
        EnumSet<CameraView.StabilizationMode> back = EnumSet.of(CameraView.StabilizationMode.OFF,
                CameraView.StabilizationMode.STANDARD, CameraView.StabilizationMode.OPTICAL);
        if (Build.VERSION.SDK_INT >= 33) {
            back.add(CameraView.StabilizationMode.PREVIEW);
        }
        assertEquals(back, module.getSupportedStabilizationModes());

        module.setLensFacing(CameraView.LensFacing.FRONT);
        FakeCamera2.idleMainLooper();
        assertEquals(EnumSet.of(CameraView.StabilizationMode.OFF,
                        CameraView.StabilizationMode.STANDARD),
                module.getSupportedStabilizationModes());
    }

    /** Without a pick, the mode reported is what stabilization turned on applies. */
    @Test
    public void theModeFollowsTheSwitchUntilOneIsPicked() {
        open();
        assertEquals(CameraView.StabilizationMode.OFF, module.getStabilizationMode());

        module.setStabilizationEnabled(true);
        FakeCamera2.idleMainLooper();
        assertEquals(Build.VERSION.SDK_INT >= 33 ? CameraView.StabilizationMode.PREVIEW
                : CameraView.StabilizationMode.STANDARD, module.getStabilizationMode());
    }

    /** STANDARD steadies a recording only, and leaves the lens to the camera. */
    @Test
    public void standardSteadiesARecording() {
        open();
        module.setStabilizationMode(CameraView.StabilizationMode.STANDARD);
        FakeCamera2.idleMainLooper();
        assertTrue(module.isStabilizationEnabled());
        assertEquals(CameraView.StabilizationMode.STANDARD, module.getStabilizationMode());
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF),
                repeating().get(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE));
        assertNull(repeating().get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE));

        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertTrue(activeSession() instanceof VideoSession);
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON),
                repeating().get(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE));
        assertNull(repeating().get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE));
    }

    @Test
    @Config(sdk = 37)
    public void previewSteadiesThePreviewAndAStill() {
        open();
        module.setStabilizationMode(CameraView.StabilizationMode.PREVIEW);
        FakeCamera2.idleMainLooper();
        assertEquals(Integer.valueOf(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION),
                repeating().get(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE));

        module.takePicture(new File(context.getCacheDir(), "stabilization-mode-still.jpg"));
        FakeCamera2.idleMainLooper();
        List<CaptureRequest> stills = ShadowCallbackCameraCaptureSession.getCaptures();
        assertEquals(1, stills.size());
        assertEquals(Integer.valueOf(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION),
                stills.get(0).get(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE));
    }

    /** OPTICAL moves the lens, with digital stabilization off, even while recording. */
    @Test
    public void opticalMovesTheLensAlone() {
        open();
        module.setStabilizationMode(CameraView.StabilizationMode.OPTICAL);
        FakeCamera2.idleMainLooper();
        assertOpticalOnly(repeating());

        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertOpticalOnly(repeating());
    }

    /** OFF turns every kind off, the lens's too, where the switch turned off leaves the defaults. */
    @Test
    public void offTurnsTheLensOffToo() {
        open();
        module.setStabilizationMode(CameraView.StabilizationMode.OFF);
        FakeCamera2.idleMainLooper();

        assertFalse(module.isStabilizationEnabled());
        assertEquals(CameraView.StabilizationMode.OFF, module.getStabilizationMode());
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF),
                repeating().get(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE));
        assertEquals(Integer.valueOf(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF),
                repeating().get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE));
    }

    /** The switch goes back to the best available, dropping the pick. */
    @Test
    public void theSwitchDropsThePick() {
        open();
        module.setStabilizationMode(CameraView.StabilizationMode.OPTICAL);
        FakeCamera2.idleMainLooper();

        module.setStabilizationEnabled(false);
        FakeCamera2.idleMainLooper();
        assertEquals(CameraView.StabilizationMode.OFF, module.getStabilizationMode());
        assertNull(repeating().get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE));
        assertNull(repeating().get(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE));
    }

    /** Picked OFF, the switch left off still drops the pick, and the defaults come back. */
    @Test
    public void theSwitchUnchangedStillDropsAnOffPick() {
        open();
        module.setStabilizationMode(CameraView.StabilizationMode.OFF);
        FakeCamera2.idleMainLooper();
        assertEquals(Integer.valueOf(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF),
                repeating().get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE));

        module.setStabilizationEnabled(false);
        FakeCamera2.idleMainLooper();
        assertNull(repeating().get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE));
    }

    @Test
    public void anOpenCameraRefusesAModeItLacks() {
        module.setLensFacing(CameraView.LensFacing.FRONT);
        open();
        Camera2Module.Session before = activeSession();

        module.setStabilizationMode(CameraView.StabilizationMode.OPTICAL);
        FakeCamera2.idleMainLooper();

        assertFalse(module.isStabilizationEnabled());
        assertEquals(CameraView.StabilizationMode.OFF, module.getStabilizationMode());
        assertSame(before, activeSession());
    }

    /**
     * A mode picked on one lens is kept on the other, which applies the best it has where it
     * lacks it, and the mode comes back on the first.
     */
    @Test
    public void aPickAppliesTheBestOnALensWithoutIt() {
        open();
        module.setStabilizationMode(CameraView.StabilizationMode.OPTICAL);
        FakeCamera2.idleMainLooper();

        module.setLensFacing(CameraView.LensFacing.FRONT);
        FakeCamera2.idleMainLooper();
        assertTrue(module.isUsingFrontFacingCamera());
        assertEquals(CameraView.StabilizationMode.OPTICAL, module.getStabilizationMode());
        assertNull("the front camera has no OIS to ask for",
                repeating().get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE));
        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertEquals("the best it has steadies the recording",
                Integer.valueOf(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON),
                repeating().get(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE));
        module.stopRecording();
        FakeCamera2.idleMainLooper();

        module.setLensFacing(CameraView.LensFacing.BACK);
        FakeCamera2.idleMainLooper();
        assertOpticalOnly(repeating());
    }

    @Test
    public void aChangeRebuildsTheSessionAndNoChangeDoesNot() {
        open();
        module.setStabilizationMode(CameraView.StabilizationMode.STANDARD);
        FakeCamera2.idleMainLooper();
        Camera2Module.Session before = activeSession();

        module.setStabilizationMode(CameraView.StabilizationMode.STANDARD);
        FakeCamera2.idleMainLooper();
        assertSame(before, activeSession());

        module.setStabilizationMode(CameraView.StabilizationMode.OPTICAL);
        FakeCamera2.idleMainLooper();
        assertNotSame(before, activeSession());
    }

    private static void assertOpticalOnly(CaptureRequest request) {
        assertEquals(Integer.valueOf(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF),
                request.get(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE));
        assertEquals(Integer.valueOf(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON),
                request.get(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE));
    }

    private void open() {
        module.open();
        FakeCamera2.idleMainLooper();
        assertNotNull("expected a session", activeSession());
    }

    private static CaptureRequest repeating() {
        CaptureRequest request = ShadowCallbackCameraCaptureSession.getLastRepeatingRequest();
        assertNotNull("expected a repeating request", request);
        return request;
    }

    /** Reaches the module's active session, which it keeps private. */
    private Camera2Module.Session activeSession() {
        try {
            Field field = Camera2Module.class.getDeclaredField("mActiveSession");
            field.setAccessible(true);
            return (Camera2Module.Session) field.get(module);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }
}
