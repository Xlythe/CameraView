package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Activity;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.DynamicRangeProfiles;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.opengl.EGL14;
import android.opengl.EGLExt;
import android.view.ViewGroup;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.gl.ColorFilter;
import com.xlythe.view.camera.gl.ColorMatrix;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.gl.HdrEglSurface;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowConfiguredEgl14;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowGeotaggingMediaRecorder;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;
import com.xlythe.view.camera.shadow.ShadowSurfaceInputMediaCodec;
import com.xlythe.view.camera.shadow.ShadowTimedAudioRecord;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.MediaCodecInfoBuilder;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaCodec;
import org.robolectric.shadows.ShadowMediaCodecList;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.time.Duration;
import java.util.List;

/**
 * An HDR recording carried through a lens switch on Camera2 (#659): drawn in HLG into an
 * {@link HlgRecorder}, through the effect or through a renderer of its own, it is handed on to the
 * other camera with its recorder and its renderer, as an SDR recording is. A camera that streams
 * no HLG goes on in SDR, moved into HLG.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {
        ShadowConfigurableCameraDevice.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowConfiguredEgl14.class,
        ShadowGeotaggingMediaRecorder.class,
        ShadowFrameSurfaceTexture.class,
        ShadowRecordingGles20.class,
        ShadowSurfaceInputMediaCodec.class,
        ShadowTimedAudioRecord.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class HdrLensSwitchCamera2Test {
    /** A GPU that samples raw Y'CbCr. */
    private static final String YUV_TARGET = "GL_OES_EGL_image_external GL_EXT_YUV_target";
    /** What an EGL with the HLG colour space says. */
    private static final String HLG_EXTENSIONS =
            "EGL_KHR_gl_colorspace EGL_EXT_gl_colorspace_bt2020_hlg";
    /** OpenGL ES 2.0 and 3.0. */
    private static final int ES2_AND_3 = 0x4 | 0x40;
    /** Windows and pbuffers. */
    private static final int WINDOW_AND_PBUFFER = EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT;

    private Activity activity;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    /** Where a recording goes. */
    private File output;

    @Before
    public void setUp() {
        ShadowConfigurableCameraDevice.reset();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfiguredEgl14.reset();
        ShadowFrameSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
        HdrEglSurface.resetCapabilities();
        ShadowMediaCodecList.reset();
        Camera2Module.resetMain10Level();
        ShadowGeotaggingMediaRecorder.forgetLocation();
        ShadowTimedAudioRecord.reset();
        // Encoders that pass what goes in straight out, which is all a recorder's plumbing needs.
        ShadowMediaCodec.addEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC,
                new ShadowMediaCodec.CodecConfig(4096, 4096, (in, out) -> out.put(in)));
        ShadowMediaCodec.addEncoder(MediaFormat.MIMETYPE_AUDIO_AAC,
                new ShadowMediaCodec.CodecConfig(4096, 4096, (in, out) -> out.put(in)));
        ShadowRecordingGles20.setExtensions(YUV_TARGET);
        ShadowConfiguredEgl14.addConfig(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, ES2_AND_3, EGL14.EGL_SURFACE_TYPE, WINDOW_AND_PBUFFER,
                EGLExt.EGL_RECORDABLE_ANDROID, 1);
        ShadowConfiguredEgl14.setExtensions(HLG_EXTENSIONS);
        ShadowConfiguredEgl14.addConfig(EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10, EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, ES2_AND_3, EGL14.EGL_SURFACE_TYPE, WINDOW_AND_PBUFFER);
        givenMain10Encoder();
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        Shadows.shadowOf(activity.getApplication()).grantPermissions(Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(activity);
        output = new File(activity.getCacheDir(), "hdr-lens-switch.mp4");
    }

    @After
    public void tearDown() {
        if (module != null) {
            module.close();
        }
        FakeCamera2.idleMainLooper();
        if (cameraView != null) {
            cameraView.release();
        }
        HdrEglSurface.resetCapabilities();
        Camera2Module.resetMain10Level();
        ShadowMediaCodec.clearCodecs();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    /**
     * With nothing drawn, an HDR recording is drawn in HLG by a renderer of its own into an HLG
     * recorder, so the switch is offered before and during it, and a toggle hands the same
     * recorder and renderer on to the front camera, which streams HLG into it too.
     */
    @Test
    public void anHdrRecordingIsCarriedToTheFrontCamera() {
        givenTenBitCamera(FakeCamera2.BACK_ID);
        givenTenBitCamera(FakeCamera2.FRONT_ID);
        openInHdr(true);
        assertTrue("offered before the recording", module.isLensSwitchWhileRecordingSupported());

        module.startRecording(output);
        settle();
        VideoSession before = activeVideoSession();
        assertTrue("an HLG recorder writes it", before.recordsThroughHlgRecorder());
        assertEquals("drawn by a renderer of its own",
                VideoSession.RecordingPath.RECORDING_RENDERER, before.getRecordingPath());
        assertNull("not MediaRecorder", ShadowGeotaggingMediaRecorder.getLastRecorder());
        FrameRenderThread renderer = rendererOf(before);
        assertTrue("its renderer draws HLG",
                renderer.isHdrInputReady() && renderer.canDrawHlgOutput());
        assertEquals("the camera streams HLG into the renderer", 2, hlgOutputs(lastSession()));
        assertTrue("offered during it", module.isLensSwitchWhileRecordingSupported());
        Object recorder = recorderOf(before);

        module.toggleCamera();
        awaitCarried();

        assertTrue(module.isRecording());
        VideoSession after = activeVideoSession();
        assertSame("the same recorder writes the same file", recorder, recorderOf(after));
        assertSame("the same renderer draws it", renderer, rendererOf(after));
        assertEquals("the front camera streams HLG into it too", 2,
                hlgOutputs(lastSession()));
        module.stopRecording();
        settle();
    }

    /**
     * Through the library's filter, an HDR recording is drawn by the effect into an HLG
     * recorder, and the toggle hands it on with the effect still drawing it.
     */
    @Test
    public void aFilteredHdrRecordingIsCarried() {
        givenTenBitCamera(FakeCamera2.BACK_ID);
        givenTenBitCamera(FakeCamera2.FRONT_ID);
        openInHdr(true);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        settle();
        assertTrue(module.isLensSwitchWhileRecordingSupported());

        module.startRecording(output);
        settle();
        VideoSession before = activeVideoSession();
        assertTrue(before.recordsThroughHlgRecorder());
        assertEquals(VideoSession.RecordingPath.EFFECT, before.getRecordingPath());
        FrameRenderThread effect = module.getEffect();
        Object recorder = recorderOf(before);
        assertTrue(module.isLensSwitchWhileRecordingSupported());

        module.toggleCamera();
        awaitCarried();

        VideoSession after = activeVideoSession();
        assertSame(recorder, recorderOf(after));
        assertEquals(VideoSession.RecordingPath.EFFECT, after.getRecordingPath());
        assertSame("the effect draws it on", effect, module.getEffect());
        module.stopRecording();
        settle();
    }

    /**
     * Carried on to a camera that streams no HLG, the recording goes on: that camera streams SDR
     * into the renderer, which draws each frame into the HLG encoder moved into HLG, where before
     * an HLG encoder was drawn no SDR frame at all.
     */
    @Test
    public void aCameraWithoutHlgGoesOnInSdr() {
        givenTenBitCamera(FakeCamera2.BACK_ID);
        openInHdr(true);
        module.startRecording(output);
        settle();
        VideoSession before = activeVideoSession();
        assertTrue(before.recordsThroughHlgRecorder());
        FrameRenderThread renderer = rendererOf(before);
        assertTrue(module.isLensSwitchWhileRecordingSupported());

        module.toggleCamera();
        awaitCarried();

        assertTrue(module.isRecording());
        assertEquals("the front camera streams SDR", 0, hlgOutputs(lastSession()));
        assertSame(renderer, rendererOf(activeVideoSession()));
        int toHlg = programOf(renderer, "mSdrToHlgProgram");
        int before2 = drawsWith(toHlg);
        ShadowFrameSurfaceTexture.setFrameDataSpace(0);
        SurfaceTexture input = renderer.getInputSurfaceTexture();
        assertNotNull(input);
        ShadowFrameSurfaceTexture.deliverFrame(input);
        assertTrue("an SDR frame is drawn into the HLG encoder", drawsWith(toHlg) > before2);
        module.stopRecording();
        settle();
    }

    /**
     * A recording the app asked to have no sound opens no microphone and needs no permission for
     * it, through the HLG recorder as through MediaRecorder.
     */
    @Test
    public void anHdrRecordingWithoutSoundOpensNoMicrophone() {
        givenTenBitCamera(FakeCamera2.BACK_ID);
        givenTenBitCamera(FakeCamera2.FRONT_ID);
        Shadows.shadowOf(activity.getApplication()).denyPermissions(
                Manifest.permission.RECORD_AUDIO);
        openInHdr(false);

        module.startRecording(output);
        settle();

        VideoSession session = activeVideoSession();
        assertTrue("recording without the microphone", module.isRecording());
        assertTrue(session.recordsThroughHlgRecorder());
        Object hlg = ReflectionHelpers.getField(recorderOf(session), "mHlgRecorder");
        assertNull("no microphone", ReflectionHelpers.getField(hlg, "mAudioRecord"));
        assertNull("no sound encoder", ReflectionHelpers.getField(hlg, "mAudioEncoder"));
        module.stopRecording();
        settle();
    }

    /** Without HLG windows, an HDR recording stays on the camera, and the switch waits. */
    @Test
    public void withoutHlgWindowsAnHdrRecordingWaits() {
        HdrEglSurface.resetCapabilities();
        ShadowConfiguredEgl14.setExtensions(null);
        givenTenBitCamera(FakeCamera2.BACK_ID);
        givenTenBitCamera(FakeCamera2.FRONT_ID);
        openInHdr(true);
        assertTrue(module.recordsHdr());
        assertFalse(module.isLensSwitchWhileRecordingSupported());

        module.startRecording(output);
        settle();
        VideoSession session = activeVideoSession();
        assertFalse(session.recordsThroughHlgRecorder());
        assertEquals(VideoSession.RecordingPath.CAMERA, session.getRecordingPath());
        assertFalse(module.isLensSwitchWhileRecordingSupported());
        module.stopRecording();
        settle();
    }

    /** Opens the module with HDR asked for, recording sound or not. */
    private void openInHdr(boolean sound) {
        cameraView = sound ? new FakeCamera2.TestCameraView(activity) : new Silent(activity);
        activity.setContentView(cameraView, new ViewGroup.LayoutParams(1080, 1920));
        cameraView.layout(0, 0, 1080, 1920);
        module = new Camera2Module(cameraView);
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.open();
        settle();
    }

    /** Idles until the recording runs in a session of the lens it was carried on to. */
    private void awaitCarried() {
        for (int i = 0; i < 20; i++) {
            settle();
            Object session = ReflectionHelpers.getField(module, "mActiveSession");
            if (session instanceof VideoSession && ((VideoSession) session).isCarried()) {
                return;
            }
        }
        throw new AssertionError("the recording was not carried");
    }

    private VideoSession activeVideoSession() {
        Object session = ReflectionHelpers.getField(module, "mActiveSession");
        assertTrue("expected a VideoSession, not " + session, session instanceof VideoSession);
        return (VideoSession) session;
    }

    private static Object recorderOf(VideoSession session) {
        return ReflectionHelpers.getField(session, "mVideoSurface");
    }

    private static FrameRenderThread rendererOf(VideoSession session) {
        return ReflectionHelpers.getField(session, "mRecordingRenderer");
    }

    /** The GL name of one of a renderer's programs. */
    private static int programOf(FrameRenderThread renderer, String field) {
        Object program = ReflectionHelpers.getField(renderer, field);
        assertNotNull(field, program);
        return ReflectionHelpers.getField(program, "mProgram");
    }

    /** How many draws so far used a program. */
    private static int drawsWith(int program) {
        int count = 0;
        for (ShadowRecordingGles20.Draw draw : ShadowRecordingGles20.draws()) {
            if (draw.program == program) {
                count++;
            }
        }
        return count;
    }

    /** How many of a session's outputs stream HLG10. */
    private static int hlgOutputs(ShadowConfigurableCameraDevice.Session session) {
        int count = 0;
        for (long profile : session.profiles) {
            if (profile == DynamicRangeProfiles.HLG10) {
                count++;
            }
        }
        return count;
    }

    /** Has a fake camera stream HLG10 beside an 8-bit output. */
    private void givenTenBitCamera(String id) {
        DynamicRangeProfiles profiles = new DynamicRangeProfiles(new long[] {
                DynamicRangeProfiles.HLG10,
                DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10, 0,
        });
        FakeCamera2.setCharacteristic(activity, id,
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, new int[] {
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE,
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT});
        FakeCamera2.setCharacteristic(activity, id,
                CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES, profiles);
    }

    /** An HEVC encoder that writes Main 10. */
    private static void givenMain10Encoder() {
        MediaCodecInfo.CodecProfileLevel main10 = new MediaCodecInfo.CodecProfileLevel();
        main10.profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10;
        main10.level = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51;
        MediaFormat format = new MediaFormat();
        format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC);
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
                .setName("test.hevc.encoder")
                .setIsEncoder(true)
                .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(format)
                        .setIsEncoder(true)
                        .setProfileLevels(new MediaCodecInfo.CodecProfileLevel[] {main10})
                        .setColorFormats(new int[] {
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface})
                        .build())
                .build());
        Camera2Module.resetMain10Level();
    }

    /** The newest session. */
    private static ShadowConfigurableCameraDevice.Session lastSession() {
        List<ShadowConfigurableCameraDevice.Session> sessions =
                ShadowConfigurableCameraDevice.getSessions();
        assertFalse("no session was built", sessions.isEmpty());
        return sessions.get(sessions.size() - 1);
    }

    private static void settle() {
        FakeCamera2.idleMainLooper();
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofSeconds(1));
        FakeCamera2.idleMainLooper();
    }

    /** A view whose recordings have no sound, as camera-compose asks for one. */
    private static final class Silent extends FakeCamera2.TestCameraView {
        Silent(Activity activity) {
            super(activity);
        }

        @Override
        protected boolean recordsSound() {
            return false;
        }
    }
}
