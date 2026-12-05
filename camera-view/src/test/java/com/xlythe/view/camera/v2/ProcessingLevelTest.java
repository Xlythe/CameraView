package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;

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
 * Noise reduction and sharpening on the Camera2 backend: each level reaches the preview, a still
 * and a recording as NOISE_REDUCTION_MODE and EDGE_MODE, AUTO leaves the template's, and a lens
 * without a level keeps its own.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class ProcessingLevelTest {
    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    private File output;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        // The back camera lists every level; the front lists only FAST, as a cheap lens may.
        int[] every = {CameraMetadata.NOISE_REDUCTION_MODE_OFF,
                CameraMetadata.NOISE_REDUCTION_MODE_FAST,
                CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY};
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, every);
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, every);
        int[] fast = {CameraMetadata.NOISE_REDUCTION_MODE_FAST};
        FakeCamera2.setCharacteristic(context, FakeCamera2.FRONT_ID,
                CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, fast);
        FakeCamera2.setCharacteristic(context, FakeCamera2.FRONT_ID,
                CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, fast);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        output = new File(context.getCacheDir(), "processing-test.mp4");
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
    public void theLevelsOnOfferAreTheCamerasWithAuto() {
        open();

        assertEquals(EnumSet.allOf(CameraView.ProcessingLevel.class),
                module.getSupportedNoiseReductions());
        assertEquals(EnumSet.allOf(CameraView.ProcessingLevel.class),
                module.getSupportedSharpenings());

        module.setLensFacing(CameraView.LensFacing.FRONT);
        FakeCamera2.idleMainLooper();
        assertEquals(EnumSet.of(CameraView.ProcessingLevel.AUTO, CameraView.ProcessingLevel.FAST),
                module.getSupportedNoiseReductions());
        assertEquals(EnumSet.of(CameraView.ProcessingLevel.AUTO, CameraView.ProcessingLevel.FAST),
                module.getSupportedSharpenings());
    }

    @Test
    public void aCameraListingNothingOffersAutoAlone() {
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, null);
        open();

        assertEquals(EnumSet.of(CameraView.ProcessingLevel.AUTO),
                module.getSupportedNoiseReductions());
    }

    /** By default the template's own modes stand, exactly as before. */
    @Test
    public void autoAsksForNothing() {
        open();

        assertEquals(CameraView.ProcessingLevel.AUTO, module.getNoiseReduction());
        assertEquals(CameraView.ProcessingLevel.AUTO, module.getSharpening());
        assertNull(repeating().get(CaptureRequest.NOISE_REDUCTION_MODE));
        assertNull(repeating().get(CaptureRequest.EDGE_MODE));
    }

    @Test
    public void eachLevelReachesThePreviewAndAStill() {
        open();

        module.setNoiseReduction(CameraView.ProcessingLevel.OFF);
        module.setSharpening(CameraView.ProcessingLevel.HIGH_QUALITY);
        FakeCamera2.idleMainLooper();

        assertEquals(Integer.valueOf(CaptureRequest.NOISE_REDUCTION_MODE_OFF),
                repeating().get(CaptureRequest.NOISE_REDUCTION_MODE));
        assertEquals(Integer.valueOf(CaptureRequest.EDGE_MODE_HIGH_QUALITY),
                repeating().get(CaptureRequest.EDGE_MODE));

        module.takePicture(new File(context.getCacheDir(), "processing-still.jpg"));
        FakeCamera2.idleMainLooper();
        List<CaptureRequest> stills = ShadowCallbackCameraCaptureSession.getCaptures();
        assertEquals(1, stills.size());
        assertEquals(Integer.valueOf(CaptureRequest.NOISE_REDUCTION_MODE_OFF),
                stills.get(0).get(CaptureRequest.NOISE_REDUCTION_MODE));
        assertEquals(Integer.valueOf(CaptureRequest.EDGE_MODE_HIGH_QUALITY),
                stills.get(0).get(CaptureRequest.EDGE_MODE));
    }

    @Test
    public void aLevelReachesARecording() {
        open();
        module.setNoiseReduction(CameraView.ProcessingLevel.FAST);
        module.setSharpening(CameraView.ProcessingLevel.OFF);
        FakeCamera2.idleMainLooper();

        module.startRecording(output);
        FakeCamera2.idleMainLooper();

        assertTrue(activeSession() instanceof VideoSession);
        assertEquals(Integer.valueOf(CaptureRequest.NOISE_REDUCTION_MODE_FAST),
                repeating().get(CaptureRequest.NOISE_REDUCTION_MODE));
        assertEquals(Integer.valueOf(CaptureRequest.EDGE_MODE_OFF),
                repeating().get(CaptureRequest.EDGE_MODE));
    }

    /** Both are commonly session parameters, so a change builds a new session. */
    @Test
    public void aChangeRebuildsTheSessionAndNoChangeDoesNot() {
        open();
        Camera2Module.Session before = activeSession();

        module.setNoiseReduction(CameraView.ProcessingLevel.AUTO);
        FakeCamera2.idleMainLooper();
        assertSame(before, activeSession());

        module.setNoiseReduction(CameraView.ProcessingLevel.OFF);
        FakeCamera2.idleMainLooper();
        assertNotSame(before, activeSession());
    }

    /** An open camera without the level refuses it, as it refuses stabilization it lacks. */
    @Test
    public void anOpenCameraRefusesALevelItLacks() {
        module.setLensFacing(CameraView.LensFacing.FRONT);
        open();
        Camera2Module.Session before = activeSession();

        module.setNoiseReduction(CameraView.ProcessingLevel.HIGH_QUALITY);
        module.setSharpening(CameraView.ProcessingLevel.OFF);
        FakeCamera2.idleMainLooper();

        assertEquals(CameraView.ProcessingLevel.AUTO, module.getNoiseReduction());
        assertEquals(CameraView.ProcessingLevel.AUTO, module.getSharpening());
        assertSame("nothing changed, so nothing was rebuilt", before, activeSession());
        assertNull(repeating().get(CaptureRequest.NOISE_REDUCTION_MODE));
    }

    /**
     * A level set while closed is kept, and the lens that opens applies it where it lists it.
     * The other lens, which does not, keeps its own, and the level comes back on the first.
     */
    @Test
    public void aLevelKeptAcrossLensesAppliesWhereListed() {
        module.setNoiseReduction(CameraView.ProcessingLevel.OFF);
        open();
        assertEquals(Integer.valueOf(CaptureRequest.NOISE_REDUCTION_MODE_OFF),
                repeating().get(CaptureRequest.NOISE_REDUCTION_MODE));

        module.setLensFacing(CameraView.LensFacing.FRONT);
        FakeCamera2.idleMainLooper();
        assertTrue(module.isUsingFrontFacingCamera());
        assertEquals(CameraView.ProcessingLevel.OFF, module.getNoiseReduction());
        assertNull("the front camera lists no OFF",
                repeating().get(CaptureRequest.NOISE_REDUCTION_MODE));

        module.setLensFacing(CameraView.LensFacing.BACK);
        FakeCamera2.idleMainLooper();
        assertEquals(Integer.valueOf(CaptureRequest.NOISE_REDUCTION_MODE_OFF),
                repeating().get(CaptureRequest.NOISE_REDUCTION_MODE));
    }

    /** The two keys number OFF, FAST and HIGH_QUALITY alike, which the mapping relies on. */
    @Test
    public void bothKeysNumberTheLevelsAlike() {
        assertEquals(CameraMetadata.NOISE_REDUCTION_MODE_OFF, CameraMetadata.EDGE_MODE_OFF);
        assertEquals(CameraMetadata.NOISE_REDUCTION_MODE_FAST, CameraMetadata.EDGE_MODE_FAST);
        assertEquals(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY,
                CameraMetadata.EDGE_MODE_HIGH_QUALITY);
        assertNull(Camera2Module.processingMode(CameraView.ProcessingLevel.AUTO));
        assertEquals(EnumSet.of(CameraView.ProcessingLevel.AUTO),
                Camera2Module.processingLevels(null));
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
