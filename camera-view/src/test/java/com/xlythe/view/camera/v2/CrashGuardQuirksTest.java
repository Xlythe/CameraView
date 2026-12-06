package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.util.Log;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.shadow.ShadowAbortCountingCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowThrowingCameraCharacteristics;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;
import org.robolectric.shadows.ShadowLog;

import java.lang.reflect.Field;

/**
 * The device quirks that keep the Camera2 backend from crashing, run through the real session
 * machinery: on a phone a quirk names, what it changes, and on a phone none names, nothing.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30, 37}, shadows = {
        ShadowAbortCountingCameraCaptureSession.class,
        ShadowThrowingCameraCharacteristics.class})
public class CrashGuardQuirksTest {
    /** The logical back camera's active array, which a crop is taken from. */
    private static final Rect ACTIVE_ARRAY = new Rect(0, 0, 4000, 3000);

    private final Context context = RuntimeEnvironment.getApplication();
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;

    @Before
    public void setUp() {
        ShadowAbortCountingCameraCaptureSession.reset();
        ShadowThrowingCameraCharacteristics.reset();
        ShadowLog.clear();
    }

    @After
    public void tearDown() {
        if (module != null) {
            module.close();
            FakeCamera2.idleMainLooper();
            cameraView.release();
        }
        ShadowAbortCountingCameraCaptureSession.reset();
        ShadowThrowingCameraCharacteristics.reset();
    }

    /**
     * A Galaxy A02s throws reading its zoom ratio range. Its camera opens anyway, and zooms by
     * cropping, as a camera without the control does.
     */
    @Test
    public void aGalaxyA02sOpensItsCameraThoughItsZoomRatioRangeThrows() throws Exception {
        phone("samsung", "samsung", "SM-A025F");
        ShadowThrowingCameraCharacteristics.throwOn(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);

        openLogicalBackCamera();

        assertNotNull("the session started",
                ShadowAbortCountingCameraCaptureSession.getLastRepeatingRequest());
        assertEquals(1f, module.getMinZoomRatio(), 0f);
        assertEquals("the camera's maximum digital zoom", 8f, module.getMaxZoomRatio(), 0f);
        module.setZoomRatio(2f);
        assertEquals(Camera2Module.calculateCropRegion(ACTIVE_ARRAY, 2f),
                activeSession().getCropRegion());
        assertNull("no ratio the camera never confirmed", activeSession().getZoomRatio());
        assertFalse("a phone known to throw isn't warned about", warnedAboutZoom());
    }

    /**
     * A phone CameraX doesn't name that throws is caught as well, as CameraX catches it: the
     * alternative is a crash. It's warned about, since nobody knew it would.
     */
    @Test
    public void anUnlistedPhoneThatThrowsIsCaughtAndWarnedAbout() throws Exception {
        ShadowThrowingCameraCharacteristics.throwOn(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);

        openLogicalBackCamera();

        assertNotNull("the session started",
                ShadowAbortCountingCameraCaptureSession.getLastRepeatingRequest());
        assertEquals(8f, module.getMaxZoomRatio(), 0f);
        assertTrue(warnedAboutZoom());
    }

    /** A camera that answers is zoomed by its ratio, on a phone the quirk names or not. */
    @Test
    public void aCameraThatAnswersIsZoomedByItsRatioAsBefore() throws Exception {
        phone("samsung", "samsung", "SM-A025F");

        openLogicalBackCamera();

        assertEquals(0.6f, module.getMinZoomRatio(), 0f);
        assertEquals(10f, module.getMaxZoomRatio(), 0f);
        module.setZoomRatio(2f);
        assertEquals(Float.valueOf(2f), activeSession().getZoomRatio());
        assertNull(activeSession().getCropRegion());
        assertFalse(warnedAboutZoom());
    }

    /**
     * A Tecno's HAL crashes when a session's captures are aborted, so a session is replaced
     * there without aborting them, and the next one still starts.
     */
    @Test
    public void aTecnoReplacesASessionWithoutAbortingItsCaptures() throws Exception {
        phone("TECNO MOBILE LIMITED", "TECNO", "TECNO KJ5");
        openBackCamera();
        int sessionsStarted = ShadowAbortCountingCameraCaptureSession.getRepeatingRequests().size();

        module.setQuality(CameraView.Quality.MEDIUM);
        FakeCamera2.idleMainLooper();

        assertEquals(0, ShadowAbortCountingCameraCaptureSession.getAbortCount());
        assertTrue("the next session started",
                ShadowAbortCountingCameraCaptureSession.getRepeatingRequests().size()
                        > sessionsStarted);
    }

    /** Every other phone aborts the old session's captures, as it always has. */
    @Test
    public void anUnlistedPhoneAbortsTheCapturesOfASessionItReplaces() throws Exception {
        openBackCamera();
        int sessionsStarted = ShadowAbortCountingCameraCaptureSession.getRepeatingRequests().size();
        assertEquals("nothing to abort before a session is replaced",
                0, ShadowAbortCountingCameraCaptureSession.getAbortCount());

        module.setQuality(CameraView.Quality.MEDIUM);
        FakeCamera2.idleMainLooper();

        assertEquals(1, ShadowAbortCountingCameraCaptureSession.getAbortCount());
        assertTrue("the next session started",
                ShadowAbortCountingCameraCaptureSession.getRepeatingRequests().size()
                        > sessionsStarted);
    }

    private void openBackCamera() throws Exception {
        FakeCamera2.addBackAndFrontCameras(context);
        open();
    }

    private void openLogicalBackCamera() throws Exception {
        FakeCamera2.addLogicalBackCamera(context);
        open();
    }

    private void open() throws Exception {
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        module.open();
        FakeCamera2.idleMainLooper();
    }

    /** Whether the module warned that the camera couldn't report its zoom ratio range. */
    private static boolean warnedAboutZoom() {
        for (ShadowLog.LogItem item : ShadowLog.getLogsForTag(ICameraModule.TAG)) {
            if (item.type == Log.WARN && item.msg.contains("zoom ratio range")) {
                return true;
            }
        }
        return false;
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
}
