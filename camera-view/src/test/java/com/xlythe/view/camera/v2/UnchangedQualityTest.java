package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;

import android.content.Context;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;

/**
 * Setting the quality the camera already has leaves the session as it is, since a rebuild
 * stalls the preview, and an app restoring its settings in onResume sets them all (#239). A
 * change still rebuilds it, with the new dimensions.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class UnchangedQualityTest {
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;

    @Before
    public void setUp() {
        ShadowCallbackCameraCaptureSession.reset();
        Context context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        module.open();
        FakeCamera2.idleMainLooper();
        assertNotNull("expected a session", activeSession());
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    @Test
    public void anUnchangedQualityKeepsTheSession() {
        Camera2Module.Session before = activeSession();

        module.setQuality(module.getQuality());
        FakeCamera2.idleMainLooper();

        assertSame(before, activeSession());
    }

    @Test
    public void aChangedQualityRebuildsTheSession() {
        Camera2Module.Session before = activeSession();
        CameraView.Quality other = module.getQuality() == CameraView.Quality.LOW
                ? CameraView.Quality.HIGH : CameraView.Quality.LOW;

        module.setQuality(other);
        FakeCamera2.idleMainLooper();

        assertNotSame(before, activeSession());
        assertNotNull(activeSession());
        assertEquals(other, module.getQuality());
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
