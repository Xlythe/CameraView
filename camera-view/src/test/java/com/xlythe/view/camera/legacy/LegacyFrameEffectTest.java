package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.GlFrame;
import com.xlythe.view.camera.gl.TimeLapse;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowGeotaggingMediaRecorder;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.shadow.ShadowRecordingEglExt;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCamcorderProfile;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaRecorder;
import org.robolectric.util.ReflectionHelpers;

/**
 * The old camera API's frames drawn through GL while a renderer draws them: the camera writes
 * into the renderer, which draws the preview into the view and a recording into MediaRecorder's
 * surface. With nothing drawing they go through GL too wherever there is another camera, so a
 * recording can be carried on to it through a lens switch; with nothing drawing and one camera,
 * the camera writes into the view and the recorder as before.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowListingCamcorderProfile.class,
        ShadowFrameSurfaceTexture.class,
        ShadowRecordingGles20.class,
        ShadowRecordingEglExt.class,
        LegacyFrameEffectTest.ShadowTexturedCamera.class})
public class LegacyFrameEffectTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The maximum duration the limit tests record to, in milliseconds of video. */
    private static final int MAX_DURATION_MILLIS = 2_000;

    /** The view, whose texture a camera writing straight into it is given. */
    private TestCameraView cameraView;
    /** The backend under test. */
    private LegacyCameraModule module;
    /** Counts the frames it is asked to draw, and draws the camera's. */
    private final CountingRenderer renderer = new CountingRenderer();

    /** Supplies the SurfaceTexture a TextureView never produces without a hardware layer. */
    private static class TestCameraView extends CameraView {
        /** The view's texture. */
        private final SurfaceTexture mSurfaceTexture = new SurfaceTexture(0);

        TestCameraView(Context context) {
            super(context);
        }

        @Override
        public SurfaceTexture getSurfaceTexture() {
            return mSurfaceTexture;
        }

        void release() {
            mSurfaceTexture.release();
        }
    }

    /** A camera that remembers the texture its preview was pointed at. */
    @Implements(Camera.class)
    public static class ShadowTexturedCamera extends ShadowCamera {
        /** Where the preview goes, or null before it is pointed anywhere. */
        @Nullable private SurfaceTexture mPreviewTexture;

        @Implementation
        protected void setPreviewTexture(SurfaceTexture texture) {
            mPreviewTexture = texture;
        }

        @Nullable
        SurfaceTexture getPreviewTexture() {
            return mPreviewTexture;
        }
    }

    /** Draws the camera's frame, counting each. */
    private static final class CountingRenderer implements FrameRenderer {
        /** How many frames it drew. */
        final AtomicInteger frames = new AtomicInteger();
        /** How many times it was started. */
        final AtomicInteger started = new AtomicInteger();
        /** How many times it was stopped. */
        final AtomicInteger stopped = new AtomicInteger();

        @Override
        public void onRendererStarted() {
            started.incrementAndGet();
        }

        @Override
        public void onRendererStopped() {
            stopped.incrementAndGet();
        }

        @Override
        public boolean onDrawFrame(@NonNull GlFrame frame) {
            frames.incrementAndGet();
            frame.drawCameraFrame();
            return true;
        }
    }

    @Before
    public void setUp() {
        ShadowFrameSurfaceTexture.reset();
        Context context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
        addCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT);
        cameraView = new TestCameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        module = new LegacyCameraModule(cameraView);
    }

    @After
    public void tearDown() {
        module.close();
        ShadowLooper.shadowMainLooper().idle();
        cameraView.release();
        ShadowCamera.clearCameraInfo();
        ShadowFrameSurfaceTexture.reset();
    }

    /** GL runs here, so the old API draws frames as the other backends do. */
    @Test
    public void framesCanBeDrawn() {
        assertTrue(module.isFrameEffectSupported());
    }

    /**
     * Closing hands the renderer's teardown to the thread the camera is released on, after the
     * release: the main thread doesn't wait for the GL thread to let go, the renderer isn't torn
     * down under a camera still writing into it, and the view's texture waits for both.
     */
    @Test
    public void closingTearsTheRendererDownAfterTheCameraIsReleased() {
        List<Runnable> held = new ArrayList<>();
        LegacyCameraCloser.setReleaser(held::add);
        try {
            module.setFrameRenderer(renderer);
            open();
            FrameRenderThread thread = ReflectionHelpers.getField(module.getEffect(), "mRenderer");
            AtomicBoolean textureFree = new AtomicBoolean();

            module.close();
            module.runOnceClosed(() -> textureFree.set(true));

            assertNotNull("the renderer is up while the camera is released", thread.getHandler());
            assertFalse(textureFree.get());
            assertEquals("one release, the renderer's teardown with it", 1, held.size());

            held.remove(0).run();
            ShadowLooper.shadowMainLooper().idle();

            assertNull("torn down once the camera is released", thread.getHandler());
            assertTrue("the view's texture waits for both", textureFree.get());
        } finally {
            // A release left held would keep every later open waiting.
            for (Runnable release : held) {
                release.run();
            }
            LegacyCameraCloser.setReleaser(Runnable::run);
        }
    }

    /**
     * A recording asked for while a renderer reopens a lone camera, to move its frames into GL,
     * starts through the renderer once the camera is open again, rather than failing as not open
     * while the view still says it is (#696). Another camera would have the frames in GL already.
     */
    @Test
    public void aRecordingAskedForAsARendererReopensTheCameraStartsOnceItIsOpen()
            throws Exception {
        onlyTheBackCamera();
        List<Runnable> held = new ArrayList<>();
        open();
        LegacyCameraCloser.setReleaser(held::add);
        try {
            module.setFrameRenderer(renderer);
            ShadowLooper.shadowMainLooper().idle();
            assertNull("the camera reopens", camera());
            assertEquals("once the one closed for the renderer is released", 1, held.size());

            module.startRecording(folder.newFile("reopened.mp4"));

            assertTrue("waiting for the camera counts as recording", module.isRecording());
            held.remove(0).run();
            ShadowLooper.shadowMainLooper().idle();
            assertNotNull(camera());
            assertEquals("recorded through the renderer", MediaRecorder.VideoSource.SURFACE,
                    videoSource());
            module.stopRecording();
        } finally {
            // A release left held would keep every later open waiting.
            for (Runnable release : held) {
                release.run();
            }
            LegacyCameraCloser.setReleaser(Runnable::run);
        }
    }

    /** With a renderer, the camera writes into it and it draws each frame for the view. */
    @Test
    public void aRendererDrawsThePreview() {
        module.setFrameRenderer(renderer);
        open();

        SurfaceTexture written = previewTexture();
        assertNotNull(written);
        assertNotSame("the camera writes into the renderer", cameraView.getSurfaceTexture(),
                written);
        ShadowFrameSurfaceTexture.deliverFrame(written);
        assertEquals(1, renderer.frames.get());
    }

    /** Without one, a lone camera writes into the view, as it always has. */
    @Test
    public void withoutARendererALoneCameraWritesIntoTheView() {
        onlyTheBackCamera();
        open();

        assertSame(cameraView.getSurfaceTexture(), previewTexture());
        assertNull(module.getEffect());
    }

    /**
     * Without one, where there is another camera, the camera still writes into a renderer, which
     * draws its frames as they are, so a recording can be carried on through a lens switch. A
     * picture is the camera's own JPEG, since nothing draws on it.
     */
    @Test
    public void withoutARendererTheFramesGoThroughGlForASwitch() {
        open();

        SurfaceTexture written = previewTexture();
        assertNotSame("the camera writes into the renderer", cameraView.getSurfaceTexture(),
                written);
        assertNotNull(module.getEffect());
        assertNull("nothing draws a picture", module.getDrawingEffect());
        ShadowFrameSurfaceTexture.deliverFrame(written);
        assertEquals("nothing drew it", 0, renderer.frames.get());
    }

    /** Setting and taking off a renderer moves a lone open camera's frames to it and back. */
    @Test
    public void aRendererSetOrTakenOffMovesAnOpenCamera() {
        onlyTheBackCamera();
        open();
        module.setFrameRenderer(renderer);
        ShadowLooper.shadowMainLooper().idle();

        SurfaceTexture written = previewTexture();
        assertNotSame(cameraView.getSurfaceTexture(), written);
        ShadowFrameSurfaceTexture.deliverFrame(written);
        assertEquals(1, renderer.frames.get());

        module.setFrameRenderer(null);
        ShadowLooper.shadowMainLooper().idle();
        assertSame(cameraView.getSurfaceTexture(), previewTexture());
    }

    /**
     * A renderer set while the frames already go through GL, as a front camera's do with nothing
     * to draw, is started before it draws, without a reopen; one swapped for it is stopped.
     */
    @Test
    public void aRendererSetWhileFramesGoThroughGlIsStarted() {
        module.setLensFacing(CameraView.LensFacing.FRONT);
        open();
        SurfaceTexture written = previewTexture();
        assertNotSame("a front camera's frames go through GL", cameraView.getSurfaceTexture(),
                written);

        module.setFrameRenderer(renderer);
        ShadowLooper.shadowMainLooper().idle();
        assertSame("the camera stays open", written, previewTexture());
        ShadowFrameSurfaceTexture.deliverFrame(written);
        assertEquals(1, renderer.started.get());
        assertEquals(1, renderer.frames.get());

        CountingRenderer next = new CountingRenderer();
        module.setFrameRenderer(next);
        ShadowLooper.shadowMainLooper().idle();
        ShadowFrameSurfaceTexture.deliverFrame(written);
        assertEquals(1, renderer.stopped.get());
        assertEquals(1, next.started.get());
        assertEquals(1, next.frames.get());
    }

    /**
     * A recording with a renderer is drawn into the recorder's surface: the camera stays this
     * process's, and a front camera's frames are written mirrored, as its preview shows them.
     */
    @Test
    public void aRecordingIsDrawnThroughTheRenderer() throws Exception {
        module.setLensFacing(CameraView.LensFacing.FRONT);
        module.setFrameRenderer(renderer);
        open();

        module.startRecording(folder.newFile("drawn.mp4"));

        assertTrue(module.isRecording());
        assertEquals(MediaRecorder.VideoSource.SURFACE, videoSource());
        assertFalse("the camera stays this process's", isUnlocked());
        assertTrue(module.isFrontVideoMirrored());
        module.stopRecording();
    }

    /**
     * Without a renderer, where there is another camera, a recording is drawn through GL all the
     * same, to be carried on through a lens switch: mirrored at the front, as its preview is.
     */
    @Test
    public void withoutARendererARecordingIsDrawnForASwitch() throws Exception {
        module.setLensFacing(CameraView.LensFacing.FRONT);
        open();

        module.startRecording(folder.newFile("carriable.mp4"));

        assertTrue(module.isRecording());
        assertEquals(MediaRecorder.VideoSource.SURFACE, videoSource());
        assertFalse("the camera stays this process's", isUnlocked());
        assertTrue(module.isFrontVideoMirrored());
        module.stopRecording();
    }

    /**
     * Without a renderer or another camera, a back camera whose recording already shows what the
     * preview does hands the recorder its frames itself: the 16:9 profile through a 9:16 view.
     */
    @Test
    public void withoutARendererTheRecorderTakesALoneCamera() throws Exception {
        onlyTheBackCamera();
        open();

        assertSame(cameraView.getSurfaceTexture(), previewTexture());
        module.startRecording(folder.newFile("direct.mp4"));

        assertTrue(module.isRecording());
        assertEquals(MediaRecorder.VideoSource.DEFAULT, videoSource());
        assertTrue("the recorder has the camera", isUnlocked());
        assertEquals(1280, recorderWidth());
        assertEquals(720, recorderHeight());
        module.stopRecording();
    }

    /**
     * A lone front camera goes through GL with nothing to draw, since the recorder would take
     * its frames unmirrored: its recording is drawn mirrored, as its preview shows it.
     */
    @Test
    public void aFrontRecordingIsDrawnMirroredWithNothingToDraw() throws Exception {
        ShadowCamera.clearCameraInfo();
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_FRONT);
        module.setLensFacing(CameraView.LensFacing.FRONT);
        open();

        assertNotSame("the camera writes into the renderer", cameraView.getSurfaceTexture(),
                previewTexture());
        assertNull("a picture stays the camera's own", module.getDrawingEffect());
        module.startRecording(folder.newFile("front.mp4"));

        assertTrue(module.isRecording());
        assertEquals(MediaRecorder.VideoSource.SURFACE, videoSource());
        assertFalse("the camera stays this process's", isUnlocked());
        assertTrue(module.isFrontVideoMirrored());
        module.stopRecording();
    }

    /**
     * A back camera whose recording hasn't the view's shape goes through GL too, and its
     * recording is cut to the view's shape: the 16:9 profile through a 1080x2340 view keeps
     * 1280x590 of it, as the view keeps of the preview.
     */
    @Test
    public void aRecordingOfAnotherShapeIsDrawnCutToTheView() throws Exception {
        cameraView.layout(0, 0, 1080, 2340);
        open();

        assertNotSame(cameraView.getSurfaceTexture(), previewTexture());
        module.startRecording(folder.newFile("cut.mp4"));

        assertEquals(MediaRecorder.VideoSource.SURFACE, videoSource());
        assertEquals(1280, recorderWidth());
        assertEquals(590, recorderHeight());
        module.stopRecording();
    }

    /**
     * Matching turned off moves a lone open camera's frames back to the view: nothing is cut.
     * Another camera would keep them in GL, for a lens switch.
     */
    @Test
    public void turningMatchingOffMovesTheFramesBack() {
        onlyTheBackCamera();
        cameraView.layout(0, 0, 1080, 2340);
        open();
        assertNotSame(cameraView.getSurfaceTexture(), previewTexture());

        module.setMatchPreviewAspectRatio(false);
        ShadowLooper.shadowMainLooper().idle();

        assertSame(cameraView.getSurfaceTexture(), previewTexture());
    }

    /** With matching off, a lone camera's whole frame is what is asked for, so it writes it. */
    @Test
    public void withMatchingOffTheRecorderTakesTheWholeFrame() throws Exception {
        onlyTheBackCamera();
        cameraView.layout(0, 0, 1080, 2340);
        module.setMatchPreviewAspectRatio(false);
        open();

        assertSame(cameraView.getSurfaceTexture(), previewTexture());
        module.startRecording(folder.newFile("whole.mp4"));

        assertEquals(MediaRecorder.VideoSource.DEFAULT, videoSource());
        assertEquals(1280, recorderWidth());
        assertEquals(720, recorderHeight());
        module.stopRecording();
    }

    /**
     * Below API 21 there is no GL path: the recorder takes a front camera's frames itself,
     * unmirrored, and the module says so.
     */
    @Test
    public void belowApi21AFrontRecordingIsTheCamerasOwn() throws Exception {
        int sdk = android.os.Build.VERSION.SDK_INT;
        ReflectionHelpers.setStaticField(android.os.Build.VERSION.class, "SDK_INT", 20);
        try {
            module.setLensFacing(CameraView.LensFacing.FRONT);
            open();

            assertFalse(module.isFrameEffectSupported());
            assertSame(cameraView.getSurfaceTexture(), previewTexture());
            module.startRecording(folder.newFile("old.mp4"));

            assertEquals(MediaRecorder.VideoSource.DEFAULT, videoSource());
            assertFalse(module.isFrontVideoMirrored());
            module.stopRecording();
        } finally {
            ReflectionHelpers.setStaticField(android.os.Build.VERSION.class, "SDK_INT", sdk);
        }
    }

    /**
     * A time-lapse drawn through the renderer is kept by it: the renderer keeps one frame in every
     * ten and stamps them a frame apart, once the recorder has started, so the recorder is told no
     * capture rate and writes every frame it is given.
     */
    @Test
    @Config(shadows = ShadowGeotaggingMediaRecorder.class)
    public void aTimeLapseThroughTheRendererIsKeptByIt() throws Exception {
        ShadowGeotaggingMediaRecorder.forgetEverything();
        module.setTimeLapseSpeed(10);
        module.setFrameRenderer(renderer);
        open();

        module.startRecording(folder.newFile("drawn-time-lapse.mp4"));

        assertEquals(MediaRecorder.VideoSource.SURFACE, videoSource());
        assertNull("the recorder writes every frame it is given",
                ShadowGeotaggingMediaRecorder.getLastCaptureRate());
        TimeLapse timeLapse = recordingTimeLapse();
        assertNotNull("the renderer keeps the time-lapse's frames", timeLapse);
        assertTrue("its schedule runs once the recorder has started",
                ReflectionHelpers.<Boolean>getField(timeLapse, "mStarted"));
        module.stopRecording();
        assertNull(recordingTimeLapse());
    }

    /**
     * Without a renderer, a lone camera's recorder keeps a time-lapse's frames itself, at a
     * capture rate.
     */
    @Test
    @Config(shadows = ShadowGeotaggingMediaRecorder.class)
    public void withoutARendererTheRecorderKeepsATimeLapse() throws Exception {
        onlyTheBackCamera();
        ShadowGeotaggingMediaRecorder.forgetEverything();
        module.setTimeLapseSpeed(10);
        open();

        module.startRecording(folder.newFile("direct-time-lapse.mp4"));

        assertEquals(MediaRecorder.VideoSource.DEFAULT, videoSource());
        assertEquals(LegacyCameraModule.timeLapseCaptureRate(30, 10),
                ShadowGeotaggingMediaRecorder.getLastCaptureRate(), 1e-9);
        assertNull(recordingTimeLapse());
        module.stopRecording();
    }

    /**
     * A time-lapse drawn through the renderer pauses its schedule rather than the recorder, which
     * would take the time paused off the frames after it on the scale they were taken at.
     */
    @Test
    @Config(sdk = 37, shadows = ShadowGeotaggingMediaRecorder.class)
    public void aTimeLapseThroughTheRendererPausesItsSchedule() throws Exception {
        ShadowGeotaggingMediaRecorder.forgetEverything();
        module.setTimeLapseSpeed(10);
        module.setFrameRenderer(renderer);
        open();
        module.startRecording(folder.newFile("paused-time-lapse.mp4"));
        ShadowGeotaggingMediaRecorder recorder =
                Shadow.extract(ShadowGeotaggingMediaRecorder.getLastRecorder());
        TimeLapse timeLapse = recordingTimeLapse();
        assertNotNull(timeLapse);

        module.pauseRecording();

        assertTrue(module.isRecordingPaused());
        assertEquals("the recorder runs on", 0, recorder.getPauseCount());
        assertTrue(ReflectionHelpers.<Boolean>getField(timeLapse, "mPaused"));

        module.resumeRecording();

        assertFalse(module.isRecordingPaused());
        assertEquals(0, recorder.getResumeCount());
        assertFalse(ReflectionHelpers.<Boolean>getField(timeLapse, "mPaused"));
        module.stopRecording();
    }

    /**
     * On Android 9 the module ends a recording drawn through GL at its maximum duration, not the
     * recorder: MediaRecorder's own limit on a surface there can crash mediaserver.
     */
    @Test
    @Config(sdk = 28, shadows = ShadowGeotaggingMediaRecorder.class)
    public void onAndroid9TheModuleEndsADrawnRecordingAtItsMaximumDuration() throws Exception {
        startALimitedRecording(1);

        assertEquals(MediaRecorder.VideoSource.SURFACE, videoSource());
        assertTrue("the recorder is given no limit", recorderMaxDuration() <= 0);
        idleFor(MAX_DURATION_MILLIS - 100);
        assertTrue("the recording runs until its limit", module.isRecording());
        idleFor(200);
        assertFalse("and then it ends", module.isRecording());
    }

    /**
     * A time-lapse takes its speed's worth longer to reach its limit, and its renderer keeps no
     * frame past it.
     */
    @Test
    @Config(sdk = 28, shadows = ShadowGeotaggingMediaRecorder.class)
    public void onAndroid9ATimeLapsesLimitIsTheLengthOfItsVideo() throws Exception {
        startALimitedRecording(10);

        assertTrue("the recorder is given no limit", recorderMaxDuration() <= 0);
        TimeLapse timeLapse = recordingTimeLapse();
        assertNotNull(timeLapse);
        assertEquals(MAX_DURATION_MILLIS * 1_000_000L,
                (long) ReflectionHelpers.<Long>getField(timeLapse, "mLimitNanos"));
        idleFor(MAX_DURATION_MILLIS * 10 - 100);
        assertTrue(module.isRecording());
        idleFor(200);
        assertFalse(module.isRecording());
    }

    /** The time paused doesn't count towards the limit the module keeps. */
    @Test
    @Config(sdk = 30, shadows = ShadowGeotaggingMediaRecorder.class)
    public void theTimePausedDoesNotCountTowardsTheModulesLimit() throws Exception {
        startALimitedRecording(1);
        idleFor(MAX_DURATION_MILLIS / 2);
        module.pauseRecording();

        idleFor(MAX_DURATION_MILLIS * 2);
        assertTrue("a paused recording waits", module.isRecording());

        module.resumeRecording();
        idleFor(MAX_DURATION_MILLIS / 2 - 100);
        assertTrue("the rest of the limit is still to run", module.isRecording());
        idleFor(200);
        assertFalse(module.isRecording());
    }

    /** A recording stopped before its limit leaves nothing behind to stop the next one. */
    @Test
    @Config(sdk = 28, shadows = ShadowGeotaggingMediaRecorder.class)
    public void aDrawnRecordingStoppedFirstLeavesNoStopBehind() throws Exception {
        startALimitedRecording(1);
        idleFor(MAX_DURATION_MILLIS / 2);
        module.stopRecording();
        ShadowLooper.shadowMainLooper().idle();

        module.startRecording(folder.newFile("next.mp4"));
        idleFor(MAX_DURATION_MILLIS / 2 + 100);

        assertTrue("the first recording's limit doesn't end the next", module.isRecording());
        module.stopRecording();
    }

    /**
     * The recorder keeps the limit from Android 12, where its stop checks the encoder is still
     * there, and wherever the camera writes into it itself, with no surface, as a lone camera
     * does with nothing drawn.
     */
    @Test
    @Config(shadows = ShadowGeotaggingMediaRecorder.class)
    public void elsewhereTheRecorderKeepsTheLimit() throws Exception {
        assertEquals(0, LegacyCameraModule.ownDurationLimitMillis(1_000, 25));
        assertEquals(1_000, LegacyCameraModule.ownDurationLimitMillis(1_000, 26));
        assertEquals(1_000, LegacyCameraModule.ownDurationLimitMillis(1_000, 30));
        assertEquals(0, LegacyCameraModule.ownDurationLimitMillis(1_000, 31));
        assertEquals("no limit", 0, LegacyCameraModule.ownDurationLimitMillis(
                CameraView.INDEFINITE_VIDEO_DURATION, 28));

        onlyTheBackCamera();
        ShadowGeotaggingMediaRecorder.forgetEverything();
        module.setMaxVideoDuration(MAX_DURATION_MILLIS);
        open();
        module.startRecording(folder.newFile("direct-limited.mp4"));

        assertEquals(MediaRecorder.VideoSource.DEFAULT, videoSource());
        assertEquals(MAX_DURATION_MILLIS, recorderMaxDuration());
        module.stopRecording();
    }

    /** A renderer set during a recording moves a lone camera once the recording ends. */
    @Test
    public void aRendererSetDuringARecordingWaitsForItToEnd() throws Exception {
        onlyTheBackCamera();
        open();
        module.startRecording(folder.newFile("waits.mp4"));

        module.setFrameRenderer(renderer);
        ShadowLooper.shadowMainLooper().idle();
        assertTrue("the recording carries on", module.isRecording());

        module.stopRecording();
        ShadowLooper.shadowMainLooper().idle();
        assertNotSame(cameraView.getSurfaceTexture(), previewTexture());
    }

    /**
     * A renderer draws a front camera's frames turned the other way from the display orientation
     * the camera is given, since the camera mirrors that frame before it turns it.
     */
    @Test
    public void aFrontCamerasFrameTurnsTheOtherWay() {
        assertEquals(90, LegacyCameraModule.shownRotation(90, false));
        assertEquals(270, LegacyCameraModule.shownRotation(90, true));
        assertEquals(90, LegacyCameraModule.shownRotation(270, true));
        assertEquals(0, LegacyCameraModule.shownRotation(0, true));
        assertEquals(180, LegacyCameraModule.shownRotation(180, true));
    }

    /** Leaves the back camera alone on the device, with no other to switch to. */
    private static void onlyTheBackCamera() {
        ShadowCamera.clearCameraInfo();
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
    }

    private void open() {
        module.open();
        ShadowLooper.shadowMainLooper().idle();
        assertNotNull("the camera opened", camera());
    }

    private Camera camera() {
        return ReflectionHelpers.getField(module, "mCamera");
    }

    /** The texture the open camera writes its preview into. */
    private SurfaceTexture previewTexture() {
        ShadowTexturedCamera shadow = Shadow.extract(camera());
        return shadow.getPreviewTexture();
    }

    /** Whether the camera was handed to a recorder. */
    private boolean isUnlocked() {
        return !Shadows.shadowOf(camera()).isLocked();
    }

    /**
     * Starts a recording through the renderer with a maximum of {@link #MAX_DURATION_MILLIS} of
     * video, at a time-lapse speed.
     */
    private void startALimitedRecording(int timeLapseSpeed) throws Exception {
        ShadowGeotaggingMediaRecorder.forgetEverything();
        module.setMaxVideoDuration(MAX_DURATION_MILLIS);
        module.setTimeLapseSpeed(timeLapseSpeed);
        module.setFrameRenderer(renderer);
        open();
        module.startRecording(folder.newFile("limited.mp4"));
        assertTrue("the recording started", module.isRecording());
    }

    /** The maximum duration the last recorder was given, 0 or less for none. */
    private static int recorderMaxDuration() {
        MediaRecorder recorder = ShadowGeotaggingMediaRecorder.getLastRecorder();
        assertNotNull("a recorder was set up", recorder);
        ShadowMediaRecorder shadow = Shadow.extract(recorder);
        return shadow.getMaxDuration();
    }

    /** Runs the main looper's clock this far ahead, running what comes due. */
    private static void idleFor(long millis) {
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(millis));
    }

    /** The time-lapse the renderer keeps the recording's frames by, or null for none. */
    @Nullable
    private TimeLapse recordingTimeLapse() {
        return ReflectionHelpers.getField(module, "mRecordingTimeLapse");
    }

    /** The video source the running recorder was given. */
    private int videoSource() {
        MediaRecorder recorder = ReflectionHelpers.getField(module, "mVideoRecorder");
        assertNotNull("a recorder runs", recorder);
        ShadowMediaRecorder shadow = Shadows.shadowOf(recorder);
        return shadow.getVideoSource();
    }

    /** The width the running recorder was told to write. */
    private int recorderWidth() {
        MediaRecorder recorder = ReflectionHelpers.getField(module, "mVideoRecorder");
        return Shadows.shadowOf(recorder).getVideoWidth();
    }

    /** The height the running recorder was told to write. */
    private int recorderHeight() {
        MediaRecorder recorder = ReflectionHelpers.getField(module, "mVideoRecorder");
        return Shadows.shadowOf(recorder).getVideoHeight();
    }

    private static void addCamera(int id, int facing) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = facing == Camera.CameraInfo.CAMERA_FACING_FRONT ? 270 : 90;
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(id, info);
        for (int quality : new int[] {
                CamcorderProfile.QUALITY_LOW,
                CamcorderProfile.QUALITY_HIGH,
                CamcorderProfile.QUALITY_480P,
                CamcorderProfile.QUALITY_720P,
                CamcorderProfile.QUALITY_1080P,
        }) {
            ShadowCamcorderProfile.addProfile(id, quality,
                    ShadowCamcorderProfile.createProfile(30, quality,
                            MediaRecorder.OutputFormat.MPEG_4, MediaRecorder.VideoEncoder.H264,
                            8_000_000, 30, 1280, 720, MediaRecorder.AudioEncoder.AAC, 96_000,
                            44_100, 1));
        }
    }
}
