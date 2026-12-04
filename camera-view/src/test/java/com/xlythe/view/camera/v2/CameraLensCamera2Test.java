package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.os.Build;

import com.xlythe.view.camera.CameraLens;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.util.List;

/**
 * Picking a lens on the Camera2 backend, on a fake of the S25 Ultra's back camera: a logical
 * camera in front of a 2.2 mm ultra-wide, a 6.3 mm main lens and telephotos of 7.9 and 18.6 mm.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class,
        ShadowConfigurableCameraDevice.class}, qualifiers = "w360dp-h800dp-xxxhdpi")
public class CameraLensCamera2Test {
    private final Context context = RuntimeEnvironment.getApplication();
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;

    @Before
    public void setUp() throws Exception {
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        FakeCamera2.addLogicalBackCamera(context);
        FakeCamera2.makeLensesStreamable(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    @Test
    public void theLensesAreListedWidestFirst() {
        open();
        List<CameraLens> lenses = module.getLenses();

        assertEquals(4, lenses.size());
        assertEquals("the ultra-wide", 0.6f, lenses.get(0).getZoomRatio(), 0.01f);
        assertEquals("the main lens", 1f, lenses.get(1).getZoomRatio(), 0.01f);
        assertEquals(2.74f, lenses.get(2).getZoomRatio(), 0.01f);
        assertEquals(5.06f, lenses.get(3).getZoomRatio(), 0.01f);
        assertEquals(2.2f, lenses.get(0).getFocalLength(), 0f);
        assertEquals(13, lenses.get(0).getEquivalentFocalLength());
        assertEquals(22, lenses.get(1).getEquivalentFocalLength());
        assertEquals(61, lenses.get(2).getEquivalentFocalLength());
        assertEquals(113, lenses.get(3).getEquivalentFocalLength());
    }

    /** One lens is no choice. */
    @Test
    public void aCameraWithOneLensListsNone() {
        module.setLensFacing(CameraView.LensFacing.FRONT);
        open();

        assertTrue(module.getLenses().isEmpty());
    }

    /** A lens behind the logical one that cannot frame a picture, such as a depth camera. */
    @Test
    public void aLensThatCannotStreamIsLeftOut() throws Exception {
        FakeCamera2.setCharacteristic(context, FakeCamera2.PHYSICAL_IDS[3],
                android.hardware.camera2.CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
                new int[] {android.hardware.camera2.CameraMetadata
                        .REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT});
        open();

        assertEquals(3, module.getLenses().size());
    }

    @Test
    public void aLensPickedDrawsEveryStreamFromIt() {
        open();
        CameraLens telephoto = module.getLenses().get(2);
        int before = ShadowConfigurableCameraDevice.getCreatedConfigurations().size();

        module.setLens(telephoto);
        FakeCamera2.idleMainLooper();

        assertSame(telephoto, module.getLens());
        List<SessionConfiguration> created =
                ShadowConfigurableCameraDevice.getCreatedConfigurations();
        assertTrue("a session was built for the lens", created.size() > before);
        List<OutputConfiguration> outputs = created.get(created.size() - 1)
                .getOutputConfigurations();
        assertFalse(outputs.isEmpty());
        for (OutputConfiguration output : outputs) {
            assertEquals(telephoto.getPhysicalCameraId(), physicalCameraId(output));
        }
    }

    /** The zoom stays at the lens picked, and leaves the stream uncropped. */
    @Test
    public void theZoomIsHeldAtTheLens() {
        open();
        module.setZoomRatio(2f);
        CameraLens ultraWide = module.getLenses().get(0);

        module.setLens(ultraWide);
        FakeCamera2.idleMainLooper();

        assertFalse(module.isZoomSupported());
        assertEquals(ultraWide.getZoomRatio(), module.getMinZoomRatio(), 0f);
        assertEquals(ultraWide.getZoomRatio(), module.getMaxZoomRatio(), 0f);
        assertEquals(ultraWide.getZoomRatio(), module.getZoomRatio(), 0f);
        assertEquals(1, module.getZoomPresets().length);
        CaptureRequest request = repeating();
        if (Build.VERSION.SDK_INT >= 30) {
            assertNull(request.get(CaptureRequest.CONTROL_ZOOM_RATIO));
        }
        assertNull(request.get(CaptureRequest.SCALER_CROP_REGION));

        module.setZoomRatio(4f);
        assertEquals("a zoom asked for meanwhile stays at the lens",
                ultraWide.getZoomRatio(), module.getZoomRatio(), 0f);
    }

    /** Null hands the lenses back to the camera, which zooms across them again. */
    @Test
    public void nullLetsTheCameraSwitchLensesAgain() {
        open();
        module.setLens(module.getLenses().get(3));
        FakeCamera2.idleMainLooper();
        int configured = ShadowConfigurableCameraDevice.getCreatedConfigurations().size();
        int sessions = ShadowConfigurableCameraDevice.getSessions().size();

        module.setLens(null);
        FakeCamera2.idleMainLooper();

        assertNull(module.getLens());
        assertTrue(module.isZoomSupported());
        assertEquals(Build.VERSION.SDK_INT >= 30 ? 0.6f : 1f, module.getMinZoomRatio(), 0f);
        assertTrue("a new session", ShadowConfigurableCameraDevice.getSessions().size() > sessions);
        // Built from its surfaces alone, as before, or from outputs naming no lens.
        List<SessionConfiguration> created =
                ShadowConfigurableCameraDevice.getCreatedConfigurations();
        for (int i = configured; i < created.size(); i++) {
            for (OutputConfiguration output : created.get(i).getOutputConfigurations()) {
                assertNull(physicalCameraId(output));
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            assertNotNull(repeating().get(CaptureRequest.CONTROL_ZOOM_RATIO));
        }
    }

    /** A lens of the back camera is kept on the front one, and applies again on the back. */
    @Test
    public void aLensOfTheOtherCameraIsKept() {
        open();
        CameraLens telephoto = module.getLenses().get(2);
        module.setLens(telephoto);
        FakeCamera2.idleMainLooper();

        module.setLensFacing(CameraView.LensFacing.FRONT);
        FakeCamera2.idleMainLooper();
        assertTrue(module.isUsingFrontFacingCamera());
        assertSame(telephoto, module.getLens());
        assertTrue("the front camera zooms as it would with none", module.isZoomSupported());
        int frontSessions = ShadowConfigurableCameraDevice.getCreatedConfigurations().size();

        module.setLensFacing(CameraView.LensFacing.BACK);
        FakeCamera2.idleMainLooper();
        List<SessionConfiguration> created =
                ShadowConfigurableCameraDevice.getCreatedConfigurations();
        assertTrue(created.size() > frontSessions);
        assertEquals(telephoto.getPhysicalCameraId(), physicalCameraId(
                created.get(created.size() - 1).getOutputConfigurations().get(0)));
        assertFalse(module.isZoomSupported());
    }

    @Test
    public void theSameLensAgainBuildsNoSession() {
        open();
        CameraLens main = module.getLenses().get(1);
        module.setLens(main);
        FakeCamera2.idleMainLooper();
        int sessions = ShadowConfigurableCameraDevice.getSessions().size();

        module.setLens(main);
        FakeCamera2.idleMainLooper();

        assertEquals(sessions, ShadowConfigurableCameraDevice.getSessions().size());
    }

    private void open() {
        module.open();
        FakeCamera2.idleMainLooper();
        assertNotNull("expected a repeating request", repeating());
    }

    private static CaptureRequest repeating() {
        return ShadowCallbackCameraCaptureSession.getLastRepeatingRequest();
    }

    /** The lens an output streams from, which OutputConfiguration keeps to itself. */
    private static String physicalCameraId(OutputConfiguration output) {
        return ReflectionHelpers.getField(output, "mPhysicalCameraId");
    }
}
