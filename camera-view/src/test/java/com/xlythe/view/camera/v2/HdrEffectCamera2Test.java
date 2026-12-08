package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.DynamicRangeProfiles;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.opengl.EGL14;
import android.opengl.EGLExt;
import android.view.Display;
import android.view.Surface;
import android.view.ViewGroup;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.gl.ColorFilter;
import com.xlythe.view.camera.gl.ColorMatrix;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.GlFrame;
import com.xlythe.view.camera.gl.HdrEglSurface;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowConfiguredEgl14;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowGeotaggingMediaRecorder;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;
import com.xlythe.view.camera.shadow.ShadowSurfaceInputMediaCodec;
import com.xlythe.view.camera.shadow.ShadowTimedAudioRecord;
import com.xlythe.view.camera.stream.VideoRecorder;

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

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/**
 * Which effects the Camera2 backend streams HLG into, and shows or records in HDR: only the
 * library's own renderers, with HDR asked for, on a camera that streams HLG beside an 8-bit
 * still, and a GPU and EGL that draw it onto an HLG window, while an HDR output is in use. That
 * is the preview on an HDR display, which is then an HLG window held in HDR like the camera's own
 * HDR preview, or a recording in HEVC Main 10; every other output is tone-mapped.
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
public class HdrEffectCamera2Test {
    /** A GPU that samples raw Y'CbCr. */
    private static final String YUV_TARGET = "GL_OES_EGL_image_external GL_EXT_YUV_target";
    /** What an EGL with the HLG colour space says. */
    private static final String HLG_EXTENSIONS =
            "EGL_KHR_gl_colorspace EGL_EXT_gl_colorspace_bt2020_hlg";
    /** OpenGL ES 2.0 and 3.0. */
    private static final int ES2_AND_3 = 0x4 | 0x40;
    /** Windows and pbuffers. */
    private static final int WINDOW_AND_PBUFFER = EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT;
    /** BT.2020, HLG, limited range: what a camera's HLG10 stream says. */
    private static final int HLG_DATASPACE = (6 << 16) | (8 << 22) | (2 << 27);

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
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        Shadows.shadowOf(activity.getApplication()).grantPermissions(Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(activity);
        cameraView = new FakeCamera2.TestCameraView(activity);
        activity.setContentView(cameraView, new ViewGroup.LayoutParams(1080, 1920));
        cameraView.layout(0, 0, 1080, 1920);
        module = new Camera2Module(cameraView);
        output = new File(activity.getCacheDir(), "hdr-effect-recording.mp4");
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        HdrEglSurface.resetCapabilities();
        Camera2Module.resetMain10Level();
        ShadowMediaCodec.clearCodecs();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    /**
     * The library's filter, HDR asked for, on an HDR display, with a camera, a GPU and an EGL that
     * can: HLG into the effect, and the preview an HLG window held in HDR.
     */
    @Test
    public void aLibraryFilterShowsTheHdrPreview() {
        givenEverythingHdr();
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();

        FrameRenderThread effect = module.getEffect();
        assertNotNull(effect);
        assertTrue(effect.isHdrInputReady());
        assertTrue(effect.canDrawHlgOutput());
        assertEquals(DynamicRangeProfiles.HLG10, module.effectInputProfile(false));
        ShadowConfigurableCameraDevice.Session session = lastSession();
        assertTrue("the preview streams HLG",
                session.profiles.contains(DynamicRangeProfiles.HLG10));
        assertTrue("and the still beside it stays 8-bit",
                session.profiles.contains(DynamicRangeProfiles.STANDARD));
        assertTrue(module.hdrStreams().isShowing());
        assertEquals(ActivityInfo.COLOR_MODE_HDR, activity.getWindow().getColorMode());

        ShadowFrameSurfaceTexture.setFrameDataSpace(HLG_DATASPACE);
        ShadowFrameSurfaceTexture.deliverFrame(effect.getInputSurfaceTexture());
        assertTrue("the view is drawn through an HLG window", madeAnHlgWindow());
    }

    @Test
    public void theHdrPreviewIsSupportedThroughALibraryFilter() {
        givenEverythingHdr();
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();
        assertTrue(module.isHdrPreviewSupported());

        module.setFrameRenderer(new CallersRenderer());
        settle();
        assertFalse("not through a caller's renderer", module.isHdrPreviewSupported());
    }

    /** On an SDR display there is no HDR output, so the filter keeps today's SDR stream. */
    @Test
    public void onAnSdrDisplayAFilterKeepsTheSdrStream() {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        givenHlgWindows();
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();

        assertFalse(module.getEffect().isHdrInputAllowed());
        assertNoTenBitOutput(lastSession());
        assertFalse(module.hdrStreams().isShowing());
    }

    /** Where EGL makes no HLG window, nothing would show HLG, so the filter keeps SDR too. */
    @Test
    public void withoutHlgWindowsAFilterKeepsTheSdrStream() {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        makeTheDisplayHdr();
        ShadowConfiguredEgl14.setExtensions(HLG_EXTENSIONS);
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();

        assertFalse(module.getEffect().isHdrInputAllowed());
        assertNoTenBitOutput(lastSession());
        assertFalse(module.hdrStreams().isShowing());
    }

    /** A caller's own renderer is drawn from SDR, exactly as before. */
    @Test
    public void aCallersRendererKeepsTheSdrStream() {
        givenEverythingHdr();
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new CallersRenderer());
        module.open();
        settle();

        FrameRenderThread effect = module.getEffect();
        assertNotNull(effect);
        assertFalse(effect.isHdrInputAllowed());
        assertNoTenBitOutput(lastSession());
        assertFalse(module.hdrStreams().isShowing());
    }

    /** Without HDR asked for, the library's filter is drawn from SDR too. */
    @Test
    public void withoutHdrTheFilterKeepsTheSdrStream() {
        givenEverythingHdr();
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();

        assertFalse(module.getEffect().isHdrInputAllowed());
        assertNoTenBitOutput(lastSession());
        assertFalse(module.hdrStreams().isShowing());
    }

    /** Turning HDR on with the filter running makes the effect again, and shows it in HDR. */
    @Test
    public void askingForHdrWithTheFilterRunningShowsItInHdr() {
        givenEverythingHdr();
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
        assertTrue(module.hdrStreams().isShowing());

        module.setDynamicRange(CameraView.DynamicRange.SDR);
        settle();
        assertFalse(module.getEffect().isHdrInputAllowed());
        assertNoTenBitOutput(lastSession());
        assertFalse(module.hdrStreams().isShowing());
    }

    /** Swapping the filter for a caller's renderer goes back to SDR. */
    @Test
    public void swappingToACallersRendererGoesBackToSdr() {
        givenEverythingHdr();
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();

        module.setFrameRenderer(new CallersRenderer());
        settle();

        assertFalse(module.getEffect().isHdrInputAllowed());
        assertNoTenBitOutput(lastSession());
        assertFalse(module.hdrStreams().isShowing());
    }

    /** A camera that will not put an HLG10 output and an 8-bit one in one request stays SDR. */
    @Test
    public void aCameraThatStreamsHlgOnlyAloneStaysSdr() {
        givenTenBitCameras(DynamicRangeProfiles.HLG10);
        givenHlgWindows();
        makeTheDisplayHdr();
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();

        assertEquals(Camera2Module.STANDARD_PROFILE, module.effectInputProfile(false));
        assertNoTenBitOutput(lastSession());
        assertFalse(module.hdrStreams().isShowing());
    }

    /** A GPU that cannot sample HLG leaves the camera streaming SDR. */
    @Test
    public void aGpuThatCannotSampleHlgStaysSdr() {
        ShadowRecordingGles20.setExtensions("GL_OES_EGL_image_external");
        givenEverythingHdr();
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();

        assertFalse(module.getEffect().isHdrInputReady());
        assertNoTenBitOutput(lastSession());
        assertFalse(module.hdrStreams().isShowing());
    }

    /**
     * A stream the camera writes straight into an 8-bit encoder keeps the session SDR, since a
     * camera may write HLG into it too, and nothing would draw it back.
     */
    @Test
    public void aStreamKeepsTheSessionSdr() {
        givenEverythingHdr();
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

    /**
     * A recording beside the filtered HDR preview is SDR, written by MediaRecorder as a recording
     * through the filter always has been: the effect tone-maps the camera's HLG into it.
     */
    @Test
    public void aRecordingBesideTheHdrPreviewIsSdr() {
        givenEverythingHdr();
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();
        File recording = new File(activity.getCacheDir(), "hdr-preview-recording.mp4");
        try {
            module.startRecording(recording);
            settle();

            assertFalse(module.recordsHdr());
            assertTrue("the preview stays HDR", module.hdrStreams().isShowing());
            assertTrue(lastSession().profiles.contains(DynamicRangeProfiles.HLG10));
            MediaRecorder recorder = ShadowGeotaggingMediaRecorder.getLastRecorder();
            assertNotNull(recorder);
            assertTrue("not HEVC Main 10", Shadows.shadowOf(recorder).getVideoEncoder()
                    != MediaRecorder.VideoEncoder.HEVC);
            ShadowFrameSurfaceTexture.setFrameDataSpace(HLG_DATASPACE);
            ShadowFrameSurfaceTexture.deliverFrame(module.getEffect().getInputSurfaceTexture());
            int eightBit = 0;
            for (ShadowConfiguredEgl14.WindowSurface surface
                    : ShadowConfiguredEgl14.getWindowSurfaces()) {
                if (Integer.valueOf(8).equals(surface.config.get(EGL14.EGL_RED_SIZE))
                        && !surface.attributes.containsKey(
                                ShadowConfiguredEgl14.EGL_GL_COLORSPACE_KHR)) {
                    eightBit++;
                }
            }
            assertTrue("the recorder is drawn in 8 bits", eightBit > 0);
            assertTrue("beside the HLG window", madeAnHlgWindow());

            module.stopRecording();
            settle();
        } finally {
            if (recording.exists() && !recording.delete()) {
                recording.deleteOnExit();
            }
        }
    }

    // ---------- The recording ----------

    /** A library filter can record HDR where the camera, an encoder and EGL can. */
    @Test
    public void aLibraryFilterRecordsHdr() {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        givenHlgWindows();
        givenMain10Encoder();
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();
        assertTrue(module.isDynamicRangeSupported(CameraView.DynamicRange.HDR));

        module.setFrameRenderer(new CallersRenderer());
        settle();
        assertFalse("not through a caller's renderer",
                module.isDynamicRangeSupported(CameraView.DynamicRange.HDR));
    }

    /**
     * On an SDR display, the camera streams HLG into the filter only while it records, and the
     * recording is made by an HLG recorder, not MediaRecorder, drawn through an HLG window over
     * its encoder's surface.
     */
    @Test
    public void aFilteredHdrRecordingIsHlgOnlyWhileItRecords() {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        givenHlgWindows();
        givenMain10Encoder();
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();
        assertTrue(module.getEffect().isHdrInputAllowed());
        assertNoTenBitOutput(lastSession());

        module.startRecording(output);
        settle();
        assertTrue(module.recordsHdr());
        assertTrue("the preview streams HLG while recording",
                lastSession().profiles.contains(DynamicRangeProfiles.HLG10));
        Camera2Module.Session session = activeSession();
        assertTrue(session instanceof VideoSession);
        assertTrue("an HLG recorder, not MediaRecorder",
                ((VideoSession) session).recordsThroughHlgRecorder());
        assertNull("no MediaRecorder", ShadowGeotaggingMediaRecorder.getLastRecorder());
        assertFalse("an SDR display shows no HDR", module.hdrStreams().isShowing());
        ShadowFrameSurfaceTexture.setFrameDataSpace(HLG_DATASPACE);
        ShadowFrameSurfaceTexture.deliverFrame(module.getEffect().getInputSurfaceTexture());
        assertTrue("the encoder is drawn through an HLG window", madeAnHlgWindow());

        module.stopRecording();
        settle();
        assertNoTenBitOutput(lastSession());
    }

    /**
     * Log, with no renderer of the caller's, brings up the pipeline: the camera streams HLG into
     * it, even before recording, so the preview is shown through the LUT, and a recording would
     * be in log, through the HLG recorder an HDR recording drawn through an effect uses.
     */
    @Test
    public void logIsRecordedThroughThePipeline() {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        givenHlgWindows();
        givenMain10Encoder();
        module.open();
        settle();
        assertTrue(module.isDynamicRangeSupported(CameraView.DynamicRange.LOG));
        assertNull("no pipeline before log", module.getEffect());

        module.setDynamicRange(CameraView.DynamicRange.LOG);
        settle();
        FrameRenderThread effect = module.getEffect();
        assertNotNull("log brings the pipeline up", effect);
        assertTrue(effect.isHdrInputAllowed());
        assertTrue(effect.isLogEncoding());
        assertTrue("the preview streams HLG, for the LUT",
                lastSession().profiles.contains(DynamicRangeProfiles.HLG10));

        assertTrue("recorded in log", module.recordsLog());
        assertTrue("through the HLG recorder", module.recordsHdr());

        module.setDynamicRange(CameraView.DynamicRange.SDR);
        settle();
        assertNull("and takes it down again", module.getEffect());
    }

    /** Log is never shown as an HDR preview: it is shown through its LUT, in SDR. */
    @Test
    public void logIsNotAnHdrPreview() {
        givenEverythingHdr();
        givenMain10Encoder();
        module.setDynamicRange(CameraView.DynamicRange.LOG);
        module.open();
        settle();
        assertFalse(module.showsHdrPreview());
        assertFalse(module.hdrStreams().isShowing());
    }

    /** A caller's renderer draws SDR, so log can't be encoded through it. */
    @Test
    public void aCallersRendererCannotRecordLog() {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        givenHlgWindows();
        givenMain10Encoder();
        module.setFrameRenderer(new CallersRenderer());
        module.open();
        settle();
        assertFalse(module.isDynamicRangeSupported(CameraView.DynamicRange.LOG));

        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        settle();
        assertTrue("one of the library's own draws HLG",
                module.isDynamicRangeSupported(CameraView.DynamicRange.LOG));
    }

    /** A camera without HLG, or an older release, can't record log. */
    @Test
    public void logNeedsHlg() {
        givenMain10Encoder();
        module.open();
        settle();
        assertFalse(module.isDynamicRangeSupported(CameraView.DynamicRange.LOG));
    }

    /**
     * An HDR recording drawn through a filter pauses its HLG recorder, which keeps nothing
     * captured in the pause, and carries on when resumed.
     */
    @Test
    public void aFilteredHdrRecordingPausesItsHlgRecorder() throws ReflectiveOperationException {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        givenHlgWindows();
        givenMain10Encoder();
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();
        assertTrue("the next recording goes to an HLG recorder, which pauses",
                module.isRecordingPauseSupported());

        module.startRecording(output);
        settle();
        VideoSession session = (VideoSession) activeSession();
        assertTrue(session.recordsThroughHlgRecorder());
        assertTrue(module.isRecordingPauseSupported());
        module.pauseRecording();
        settle();

        assertTrue(module.isRecording());
        assertTrue(module.isRecordingPaused());
        Object recorder = readField(VideoSession.VideoSurface.class,
                readField(VideoSession.class, session, "mVideoSurface"), "mHlgRecorder");
        List<?> pauses = (List<?>) readField(HlgRecorder.class, recorder, "mPauseStarts");
        List<?> resumes = (List<?>) readField(HlgRecorder.class, recorder, "mPauseEnds");
        assertEquals("the HLG recorder is paused", 1, pauses.size());
        assertEquals(0, resumes.size());

        module.resumeRecording();
        settle();

        assertFalse(module.isRecordingPaused());
        assertEquals("and resumed", 1, resumes.size());
        module.stopRecording();
        settle();
    }

    /**
     * The HLG recorder starts through the session as MediaRecorder does, so the camera's motion
     * is timed from the first frame it keeps.
     */
    @Test
    public void anHlgRecordingTimesTheMotionFromItsStart() throws ReflectiveOperationException {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        givenHlgWindows();
        givenMain10Encoder();
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
        module.open();
        settle();
        Method startMotion = ICameraModule.class.getDeclaredMethod("startRecordingMotion");
        startMotion.setAccessible(true);
        startMotion.invoke(module);
        Object motion = readField(ICameraModule.class, module, "mMotion");

        module.startRecording(output);
        settle();

        assertTrue(((VideoSession) activeSession()).recordsThroughHlgRecorder());
        assertTrue("the recorder's start is noted",
                (long) readField(motion.getClass(), motion, "mRecorderStartNs") >= 0);
        module.stopRecording();
        settle();
    }

    private static Object readField(Class<?> owner, Object instance, String name)
            throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }

    /** The active session, which the module keeps to itself. */
    private Camera2Module.Session activeSession() {
        try {
            Field field = Camera2Module.class.getDeclaredField("mActiveSession");
            field.setAccessible(true);
            return (Camera2Module.Session) field.get(module);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    /** A caller's renderer records SDR, as it always has. */
    @Test
    public void aCallersRendererRecordsSdr() {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        givenHlgWindows();
        givenMain10Encoder();
        module.setDynamicRange(CameraView.DynamicRange.HDR);
        module.setFrameRenderer(new CallersRenderer());
        module.open();
        settle();

        module.startRecording(output);
        settle();
        assertFalse(module.recordsHdr());
        assertNoTenBitOutput(lastSession());
    }

    @Test
    public void anEmptyConstraintIsNoConstraint() {
        assertTrue(Camera2Module.streamsBeside(Collections.<Long>emptySet()));
        assertTrue(Camera2Module.streamsBeside(new HashSet<>(java.util.Arrays.asList(
                DynamicRangeProfiles.STANDARD, DynamicRangeProfiles.HLG10))));
        assertFalse(Camera2Module.streamsBeside(
                Collections.singleton(DynamicRangeProfiles.HLG10)));
    }

    /** A camera beside an 8-bit still, an HDR display, and HLG windows. */
    private void givenEverythingHdr() {
        givenTenBitCameras(DynamicRangeProfiles.STANDARD | DynamicRangeProfiles.HLG10);
        givenHlgWindows();
        makeTheDisplayHdr();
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

    /** EGL with the HLG colour space and a 10-bit config for OpenGL ES 3.0 windows. */
    private static void givenHlgWindows() {
        ShadowConfiguredEgl14.setExtensions(HLG_EXTENSIONS);
        ShadowConfiguredEgl14.addConfig(EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10, EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, ES2_AND_3, EGL14.EGL_SURFACE_TYPE, WINDOW_AND_PBUFFER);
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

    private void makeTheDisplayHdr() {
        Display display = cameraView.getDisplay();
        Shadows.shadowOf(display).setDisplayHdrCapabilities(display.getDisplayId(),
                1000f, 500f, 0.0005f, Display.HdrCapabilities.HDR_TYPE_HLG,
                Display.HdrCapabilities.HDR_TYPE_HDR10);
    }

    /** Whether any window surface was made 10-bit in BT.2020 HLG. */
    private static boolean madeAnHlgWindow() {
        for (ShadowConfiguredEgl14.WindowSurface surface
                : ShadowConfiguredEgl14.getWindowSurfaces()) {
            Integer colorSpace =
                    surface.attributes.get(ShadowConfiguredEgl14.EGL_GL_COLORSPACE_KHR);
            if (colorSpace != null && colorSpace == 0x3540
                    && Integer.valueOf(10).equals(surface.config.get(EGL14.EGL_RED_SIZE))) {
                return true;
            }
        }
        return false;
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
        // A replaced session stops on the closing thread, and only then lets go of its hold on
        // the window, which settles in the second after.
        FakeCamera2.idleMainLooper();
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
