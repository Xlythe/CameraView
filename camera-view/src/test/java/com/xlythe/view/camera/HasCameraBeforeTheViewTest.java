package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.Camera;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;

import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowCameraManager;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * {@link CameraView#hasCamera(Context, CameraView.LensFacing)}: which cameras a view would have,
 * asked before there is one, as an app does to pick its starting lens and to decide whether to
 * offer a flip. The answer has to be the one the view it then makes gives.
 *
 * <p>The cameras here differ by backend. The camera service lists a back and a front camera and
 * a plugged-in one that only measures depth, which Camera2 can open and CameraX doesn't list. The
 * old camera API lists only the back camera. So an answer from the wrong backend shows. CameraX's
 * answer is tested with CameraX, in CameraXHasCameraTest.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowAnnouncingCameraManager.class})
public class HasCameraBeforeTheViewTest {
    /** The backends a view can be asked for that every build has. */
    private static final CameraView.Backend[] BACKENDS = {
            CameraView.Backend.AUTO, CameraView.Backend.CAMERA2, CameraView.Backend.LEGACY};

    /** The application. */
    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        FakeCamera2.addBackAndFrontCameras(context);
        FakeCamera2.plugInUsbCamera(context);
        FakeCamera2.setCharacteristic(context, FakeCamera2.USB_ID,
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
                new int[] {CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT});
        Camera.CameraInfo back = new Camera.CameraInfo();
        back.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        back.orientation = 90;
        ShadowCamera.addCameraInfo(0, back);
    }

    @After
    public void tearDown() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
    }

    /** For every backend and lens, the answer is the one a view made next gives. */
    @Test
    public void theAnswerIsTheOneTheViewGives() {
        for (CameraView.Backend backend : BACKENDS) {
            CameraView.setDefaultBackend(backend);
            CameraView cameraView = new CameraView(context);
            assertEquals(backend + " picks the backend asked for",
                    backend == CameraView.Backend.LEGACY
                            ? CameraView.Backend.LEGACY : CameraView.Backend.CAMERA2,
                    cameraView.getBackend());
            for (CameraView.LensFacing lens : CameraView.LensFacing.values()) {
                assertEquals(backend + ", " + lens, cameraView.hasCamera(lens),
                        CameraView.hasCamera(context, lens));
            }
        }
    }

    /** Without asking for a backend, the answer is Camera2's, which opens the depth camera. */
    @Test
    public void withoutAskingTheAnswerIsCamera2s() {
        assertTrue("the back camera", CameraView.hasCamera(context, CameraView.LensFacing.BACK));
        assertTrue("the front camera", CameraView.hasCamera(context, CameraView.LensFacing.FRONT));
        assertTrue("the plugged-in camera",
                CameraView.hasCamera(context, CameraView.LensFacing.EXTERNAL));
    }

    /** Asked for the old camera API, the answer is its list: the back camera only. */
    @Test
    public void askedForTheOldApiTheAnswerIsItsList() {
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);

        assertTrue("the back camera", CameraView.hasCamera(context, CameraView.LensFacing.BACK));
        assertFalse("no front camera in the old list",
                CameraView.hasCamera(context, CameraView.LensFacing.FRONT));
        assertFalse("the old API never lists a plugged-in camera",
                CameraView.hasCamera(context, CameraView.LensFacing.EXTERNAL));
    }

    /** A camera the device doesn't have isn't assumed. */
    @Test
    public void aMissingCameraIsNotAssumed() {
        ShadowCameraManager cameras = Shadow.extract(context.getSystemService(CameraManager.class));
        cameras.removeCamera(FakeCamera2.FRONT_ID);
        cameras.removeCamera(FakeCamera2.USB_ID);

        assertTrue("the back camera", CameraView.hasCamera(context, CameraView.LensFacing.BACK));
        assertFalse("no front camera", CameraView.hasCamera(context, CameraView.LensFacing.FRONT));
        assertFalse("nothing plugged in",
                CameraView.hasCamera(context, CameraView.LensFacing.EXTERNAL));
    }

    /** It can be asked off the main thread, where reading the camera list doesn't hold up a frame. */
    @Test
    public void itCanBeAskedOffTheMainThread() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> front = executor.submit(
                    () -> CameraView.hasCamera(context, CameraView.LensFacing.FRONT));
            assertTrue(front.get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }
}
