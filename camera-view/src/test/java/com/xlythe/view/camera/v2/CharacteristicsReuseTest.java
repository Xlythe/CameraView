package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowCountingCameraManager;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * A session swap reads no camera characteristics from the camera service (#506).
 *
 * <p>Each read is a binder call, and a swap made several on the main thread while it held the
 * preview. The open device's characteristics are read once, when it opens, and kept for as long
 * as that device is the active camera.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowCountingCameraManager.class, ShadowConfigurableCameraDevice.class})
public class CharacteristicsReuseTest {
    /** The application the fake cameras are registered with. */
    private final Context context = RuntimeEnvironment.getApplication();
    /** The view the module draws into. */
    private FakeCamera2.TestCameraView cameraView;
    /** The module under test. */
    private Camera2Module module;

    @Before
    public void setUp() {
        ShadowCountingCameraManager.reset();
        ShadowConfigurableCameraDevice.reset();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        ShadowConfigurableCameraDevice.reset();
    }

    /** Building the session that replaces the one running asks the camera service nothing. */
    @Test
    public void aSwapReadsNoCharacteristics() {
        open();
        int sessions = ShadowConfigurableCameraDevice.getSessions().size();
        ShadowCountingCameraManager.reset();

        module.setQuality(CameraView.Quality.MEDIUM);
        FakeCamera2.idleMainLooper();

        assertEquals("the next session was built", sessions + 1,
                ShadowConfigurableCameraDevice.getSessions().size());
        assertEquals(0, ShadowCountingCameraManager.reads());
    }

    /** A switch of lens describes the camera it switched to, not the one opened before. */
    @Test
    public void aLensSwitchDescribesTheNewCamera() throws Exception {
        open();
        assertEquals(Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK),
                module.getCameraCharacteristics().get(CameraCharacteristics.LENS_FACING));

        module.setLensFacing(CameraView.LensFacing.FRONT);
        FakeCamera2.idleMainLooper();

        assertEquals(FakeCamera2.FRONT_ID, module.getActiveCamera());
        assertEquals(Integer.valueOf(CameraCharacteristics.LENS_FACING_FRONT),
                module.getCameraCharacteristics().get(CameraCharacteristics.LENS_FACING));
    }

    /** A device opened again reads its characteristics again, rather than keeping the last. */
    @Test
    public void aReopenedDeviceReadsItsCharacteristicsAgain() {
        open();
        module.close();
        FakeCamera2.idleMainLooper();
        ShadowCountingCameraManager.reset();

        open();

        assertTrue("the new device's characteristics were read",
                ShadowCountingCameraManager.reads() > 0);
    }

    /** Opens the camera and waits for its first session. */
    private void open() {
        module.open();
        FakeCamera2.idleMainLooper();
        assertNotNull("the camera opened", module.getCameraCharacteristics());
        assertTrue("a session was built", !ShadowConfigurableCameraDevice.getSessions().isEmpty());
    }
}
