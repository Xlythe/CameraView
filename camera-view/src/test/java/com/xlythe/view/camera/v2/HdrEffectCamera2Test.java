package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Activity;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.DynamicRangeProfiles;
import android.view.Surface;
import android.view.ViewGroup;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.gl.ColorFilter;
import com.xlythe.view.camera.gl.ColorMatrix;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.GlFrame;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;
import com.xlythe.view.camera.stream.VideoRecorder;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/**
 * Which effects the Camera2 backend streams HLG into: only the library's own renderers, with HDR
 * asked for for an output that is HDR, on a camera and a GPU that can, and with the still beside
 * the preview left 8-bit. No output an effect draws is HDR yet, so the module here says one is;
 * the real one keeps every effect on the SDR stream it always had.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {
        ShadowConfigurableCameraDevice.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowFrameSurfaceTexture.class,
        ShadowRecordingGles20.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class HdrEffectCamera2Test {
    /** A GPU that samples raw Y'CbCr. */
    private static final String YUV_TARGET = "GL_OES_EGL_image_external GL_EXT_YUV_target";

    private Activity activity;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    /** What the module says about whether an effect draws an HDR output. */
    private boolean drawsHdrOutput = true;

    @Before
    public void setUp() {
        ShadowConfigurableCameraDevice.reset();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowFrameSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
        ShadowRecordingGles20.setExtensions(YUV_TARGET);
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        Shadows.shadowOf(activity.getApplication()).grantPermissions(Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(activity);
        cameraView = new FakeCamera2.TestCameraView(activity);
        activity.setContentView(cameraView, new ViewGroup.LayoutParams(1080, 1920));
        cameraView.layout(0, 0, 1080, 1920);
        module = new Camera2Module(cameraView) {
            @Override
            boolean drawsHdrOutput() {
                return drawsHdrOutput;
            }
        };
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
    }

    /** The library's filter, HDR asked for, a camera and a GPU that can: HLG into the effect. */
    @Test
    public void aLibraryFilterFramingHdrIsHandedTheHlgStream() {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();

        FrameRenderThread effect = module.getEffect();
        assertNotNull(effect);
        assertTrue(effect.isHdrInputAllowed());
        assertTrue(effect.isHdrInputReady());
        assertEquals(DynamicRangeProfiles.HLG10, module.effectInputProfile());
        ShadowConfigurableCameraDevice.Session session = lastSession();
        assertTrue("the preview streams HLG",
                session.profiles.contains(DynamicRangeProfiles.HLG10));
        assertTrue("and the still beside it stays 8-bit",
                session.profiles.contains(DynamicRangeProfiles.STANDARD));
        assertFalse("every output is SDR, so no window is held in HDR",
                module.hdrStreams().isShowing());
    }

    /**
     * With no HDR output to draw, which is every effect today, the library's filter keeps the
     * SDR stream and the OpenGL ES 2.0 context it always had, HDR asked for or not.
     */
    @Test
    public void withoutAnHdrOutputAFilterKeepsTheSdrStream() {
        drawsHdrOutput = false;
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();

        FrameRenderThread effect = module.getEffect();
        assertNotNull(effect);
        assertFalse(effect.isHdrInputAllowed());
        assertFalse(effect.isHdrInputReady());
        assertEquals(Camera2Module.STANDARD_PROFILE, module.effectInputProfile());
        assertNoTenBitOutput(lastSession());
    }

    /** The module as it is reports no HDR output for an effect. */
    @Test
    public void noEffectDrawsAnHdrOutputYet() {
        assertFalse(new Camera2Module(cameraView).drawsHdrOutput());
    }

    /** A caller's own renderer is drawn from SDR, exactly as before. */
    @Test
    public void aCallersRendererKeepsTheSdrStream() {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new CallersRenderer());
        module.open();
        settle();

        FrameRenderThread effect = module.getEffect();
        assertNotNull(effect);
        assertFalse(effect.isHdrInputAllowed());
        assertNoTenBitOutput(lastSession());
    }

    /** Without HDR asked for, the library's filter is drawn from SDR too. */
    @Test
    public void withoutHdrTheFilterKeepsTheSdrStream() {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();

        assertFalse(module.getEffect().isHdrInputAllowed());
        assertNoTenBitOutput(lastSession());
    }

    /** Turning HDR on with the filter running makes the effect again, able to draw HLG. */
    @Test
    public void askingForHdrWithTheFilterRunningMakesTheEffectAgain() {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();
        FrameRenderThread before = module.getEffect();

        module.setDynamicRange(CameraView.DynamicRange.HDR);
        settle();

        assertNotNull(module.getEffect());
        assertTrue(module.getEffect() != before);
        assertTrue(module.getEffect().isHdrInputAllowed());
        assertTrue(lastSession().profiles.contains(DynamicRangeProfiles.HLG10));

        module.setDynamicRange(CameraView.DynamicRange.SDR);
        settle();
        assertFalse(module.getEffect().isHdrInputAllowed());
        assertNoTenBitOutput(lastSession());
    }

    /** Swapping the filter for a caller's renderer goes back to SDR. */
    @Test
    public void swappingToACallersRendererGoesBackToSdr() {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();

        module.setFrameRenderer(new CallersRenderer());
        settle();

        assertFalse(module.getEffect().isHdrInputAllowed());
        assertNoTenBitOutput(lastSession());
    }

    /** A camera that will not put an HLG10 output and an 8-bit one in one request stays SDR. */
    @Test
    public void aCameraThatStreamsHlgOnlyAloneStaysSdr() {
        givenTenBitCameras(DynamicRangeProfiles.HLG10);
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();

        assertEquals(Camera2Module.STANDARD_PROFILE, module.effectInputProfile());
        assertNoTenBitOutput(lastSession());
    }

    /** A GPU that cannot sample HLG leaves the camera streaming SDR. */
    @Test
    public void aGpuThatCannotSampleHlgStaysSdr() {
        ShadowRecordingGles20.setExtensions("GL_OES_EGL_image_external");
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();

        assertFalse(module.getEffect().isHdrInputReady());
        assertNoTenBitOutput(lastSession());
    }

    /**
     * A stream the camera writes straight into an 8-bit encoder keeps the session SDR, since a
     * camera may write HLG into it too, and nothing would draw it back.
     */
    @Test
    public void aStreamKeepsTheSessionSdr() {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();
        Stream stream = new Stream();
        try {
            module.attachSurface(stream);
            settle();

            assertTrue(module.getEffect().isHdrInputReady());
            assertNoTenBitOutput(lastSession());
        } finally {
            module.detachSurface(stream);
            settle();
            stream.release();
        }
    }

    @Test
    public void anEmptyConstraintIsNoConstraint() {
        assertTrue(Camera2Module.streamsBeside(Collections.<Long>emptySet()));
        assertTrue(Camera2Module.streamsBeside(new HashSet<>(java.util.Arrays.asList(
                DynamicRangeProfiles.STANDARD, DynamicRangeProfiles.HLG10))));
        assertFalse(Camera2Module.streamsBeside(
                Collections.singleton(DynamicRangeProfiles.HLG10)));
    }

    /**
     * Has both fake cameras stream HLG10, sharing a request with the profiles in
     * {@code constraints}.
     */
    private void givenTenBitCameras(long constraints) {
        DynamicRangeProfiles profiles = new DynamicRangeProfiles(new long[] {
                DynamicRangeProfiles.HLG10, constraints, 0,
        });
        for (String id : new String[] {FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID}) {
            FakeCamera2.setCharacteristic(activity, id,
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, new int[] {
                            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE,
                            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT});
            FakeCamera2.setCharacteristic(activity, id,
                    CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES, profiles);
        }
    }

    /** The newest session. */
    private static ShadowConfigurableCameraDevice.Session lastSession() {
        List<ShadowConfigurableCameraDevice.Session> sessions =
                ShadowConfigurableCameraDevice.getSessions();
        assertFalse("no session was built", sessions.isEmpty());
        return sessions.get(sessions.size() - 1);
    }

    private static void assertNoTenBitOutput(ShadowConfigurableCameraDevice.Session session) {
        for (long profile : session.profiles) {
            assertEquals("an output streams 10-bit", DynamicRangeProfiles.STANDARD, profile);
        }
    }

    private static void settle() {
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofSeconds(1));
        FakeCamera2.idleMainLooper();
    }

    /** A stream's encoder surface. */
    private static final class Stream implements VideoRecorder.SurfaceProvider {
        /** What the stream's frames would be written into. */
        private final SurfaceTexture texture = new SurfaceTexture(0);
        /** The surface handed to the camera. */
        final Surface surface = new Surface(texture);

        @Override
        public Surface getSurface(int width, int height, int orientation, boolean flipped) {
            return surface;
        }

        void release() {
            surface.release();
            texture.release();
        }
    }

    /** A caller's renderer, which knows only SDR. */
    private static final class CallersRenderer implements FrameRenderer {
        @Override
        public boolean onDrawFrame(@NonNull GlFrame frame) {
            return false;
        }
    }
}
