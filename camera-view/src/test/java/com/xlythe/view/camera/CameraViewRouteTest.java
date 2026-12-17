package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.os.Looper;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;
import com.xlythe.view.camera.v2.Camera2Module;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A recording the chosen backend can't make and camera2 can - slow motion or log on CameraX -
 * goes through a camera2 module, with every setting carried across, and the camera comes back to
 * the chosen backend once it's set back.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 34, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowFrameSurfaceTexture.class,
        ShadowInjectableImageReader.class,
        ShadowRecordingGles20.class})
public class CameraViewRouteTest {
    /** The view under test. */
    private CameraView cameraView;

    /** The factory the test replaced, put back after. */
    private CameraView.RouteModuleFactory original;

    /** Every camera2 module the view was handed, in order. */
    private final List<ICameraModule> routed = new ArrayList<>();

    @Before
    public void setUp() {
        Context context = RuntimeEnvironment.getApplication();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
        Shadows.shadowOf((android.app.Application) context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        original = CameraView.sRouteModuleFactory;
        CameraView.sRouteModuleFactory = view -> {
            ICameraModule module = new Camera2Module(view);
            routed.add(module);
            return module;
        };
    }

    @After
    public void tearDown() {
        CameraView.sRouteModuleFactory = original;
    }

    @Test
    public void slowMotionTheBackendCantRecordGoesThroughCamera2AndBack() {
        ICameraModule chosen = chooseModuleThatRoutes();
        cameraView.setVideoFrameRate(60);

        cameraView.setSlowMotionFrameRate(120);
        idle();
        assertEquals(1, routed.size());
        assertSame(routed.get(0), module());
        assertEquals(120, cameraView.getSlowMotionFrameRate());
        assertEquals("carried across", 60, cameraView.getVideoFrameRate());

        cameraView.setSlowMotionFrameRate(0);
        idle();
        assertSame(chosen, module());
        assertEquals(0, cameraView.getSlowMotionFrameRate());
        assertEquals(1, routed.size());
    }

    @Test
    public void logTheBackendCantRecordGoesThroughCamera2AndBack() {
        ICameraModule chosen = chooseModuleThatRoutes();

        cameraView.setDynamicRange(CameraView.DynamicRange.LOG);
        idle();
        assertSame(routed.get(0), module());

        cameraView.setDynamicRange(CameraView.DynamicRange.SDR);
        idle();
        assertSame(chosen, module());
    }

    @Test
    public void whatTheBackendRecordsItselfStaysWithIt() {
        ICameraModule chosen = module();

        cameraView.setSlowMotionFrameRate(120);
        idle();

        assertSame("camera2 itself routes nothing", chosen, module());
        assertTrue(routed.isEmpty());
    }

    /**
     * A recording asked for while the camera reopens on camera2 waits for it to open, rather than
     * failing on a camera that isn't open yet.
     */
    @Test
    public void aRecordingAskedForDuringTheReopenWaitsForTheCamera() throws Exception {
        AtomicInteger failures = openCountingFailures();

        cameraView.setSlowMotionFrameRate(120);
        cameraView.startRecording(File.createTempFile("route", ".mp4"));

        assertEquals("failed on a camera still reopening", 0, failures.get());
        assertNotNull(ReflectionHelpers.getField(cameraView, "mRouteRecordingFile"));
        idle();
        assertNull("not handed to the camera once open",
                ReflectionHelpers.getField(cameraView, "mRouteRecordingFile"));
    }

    /** One held for the reopen fails if the camera closes before it opens. */
    @Test
    public void aHeldRecordingFailsIfTheCameraCloses() throws Exception {
        AtomicInteger failures = openCountingFailures();

        cameraView.setSlowMotionFrameRate(120);
        cameraView.startRecording(File.createTempFile("route", ".mp4"));
        cameraView.close();

        assertEquals(1, failures.get());
    }

    /** Opens the camera on a module that routes, counting the recordings that fail. */
    @NonNull
    private AtomicInteger openCountingFailures() {
        chooseModuleThatRoutes();
        cameraView.open();
        idle();
        assertTrue("the fake camera should open", cameraView.isOpen());
        AtomicInteger failures = new AtomicInteger();
        cameraView.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
            @Override public void onVideoConfirmation() {}

            @Override public void onVideoCaptured(File file) {}

            @Override public void onFailure() {
                failures.incrementAndGet();
            }
        });
        return failures;
    }

    /**
     * Puts a module in the view's that, as CameraX does on a camera it records neither on, asks
     * for slow motion at 120 and log to go through camera2.
     */
    @NonNull
    private ICameraModule chooseModuleThatRoutes() {
        ICameraModule chosen = new Camera2Module(cameraView) {
            @Override
            public boolean wantsCamera2Route() {
                return getSlowMotionFrameRate() == 120
                        || getDynamicRange() == CameraView.DynamicRange.LOG;
            }

            @Override
            public void setDynamicRange(CameraView.DynamicRange dynamicRange) {
                // Kept, as CameraX keeps log for camera2 to record.
                setDynamicRangeForTest(this, dynamicRange);
            }
        };
        ReflectionHelpers.setField(cameraView, "mCameraModule", chosen);
        return chosen;
    }

    /** Writes the module's dynamic range as the base class keeps it, past camera2's checks. */
    private static void setDynamicRangeForTest(
            @NonNull ICameraModule module, @NonNull CameraView.DynamicRange dynamicRange) {
        ReflectionHelpers.setField(ICameraModule.class, module, "mDynamicRange", dynamicRange);
    }

    @NonNull
    private ICameraModule module() {
        return ReflectionHelpers.getField(cameraView, "mCameraModule");
    }

    private static void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
}
