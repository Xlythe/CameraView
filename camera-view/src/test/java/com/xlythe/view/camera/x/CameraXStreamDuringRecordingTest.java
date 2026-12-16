package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.graphics.ImageFormat;
import android.graphics.PixelFormat;
import android.graphics.SurfaceTexture;
import android.media.FakeImage;
import android.media.Image;
import android.media.ImageReader;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.camera.core.CameraState;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.processing.FakeSurfaceProcessors;
import androidx.lifecycle.LiveData;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Frames asked for from a CameraX view during a recording (#745, #764). An analysis is a camera
 * output of its own, and most cameras hold one beside a recording only by CameraX sharing a
 * stream, which it can't start under a running recording. So no output is bound for them under
 * it: frames are copied through GL from an effect of ours that gets the camera's frames - the
 * one a recording is drawn by, a time-lapse's, or else one bound on the preview alone, which
 * shares no stream. The recording carries on, still and all, and the frames are bound as an
 * analysis once it ends.
 *
 * <p>The fake camera feeds no encoder, so the Recorder never says the recording started, and
 * can end it on its own threads at any moment after: each test sets what the Start event leaves
 * behind itself, and reads what a bind did within the call that made it, before the main looper
 * runs again, as CameraXLensSwitchRecordingTest does.</p>
 *
 * <p>Robolectric's GL draws nothing, so a copy's pixels are a device's to check
 * (AnalysisDuringRecordingDeviceTest). Here a frame is handed to the effect's input and a copy
 * to the reader it asked for, which proves the plumbing from one to the stream.</p>
 *
 * <p>CameraX shares a stream through a GL copy that Robolectric can't run: a processor that
 * refuses stands in for it, so a bind that would share fails. Whether a bind shared is read
 * from the use cases CameraX bound.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXStreamDuringRecordingTest {
    /** Holds the files the recordings write, and deletes them after each test. */
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The host the view is attached to. */
    private FakeCameraXHost host;
    /** The view under test. */
    private CameraView view;
    /** The view's CameraX module. */
    private CameraXModule module;
    /** The frames asked for during the recording. */
    private final Frames frames = new Frames();
    /** What the feed writes copies with, in place of ImageWriters, which Robolectric lacks. */
    private final Writers writers = new Writers(frames);

    @Before
    public void setUp() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        FakeSurfaceProcessors.install();
        GlFrameFeed.sWriters = writers;
        // A provider left by an earlier test class describes that test's cameras and display.
        FakeCameraXHost.shutDownCameraX();
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
    }

    /** Opens the view in the shape asked for. */
    private void open(@NonNull CameraView.AspectRatio aspectRatio) {
        host = new FakeCameraXHost();
        view = host.getCameraView();
        assertEquals(CameraView.Backend.CAMERA_X, view.getBackend());
        module = ReflectionHelpers.getField(view, "mCameraModule");
        view.setAspectRatio(aspectRatio);
        view.open();
        assertTrue("CameraX should bind against the shadowed camera service",
                FakeCameraXHost.awaitBind(module));
        assertTrue("the shadowed camera opens", FakeCameraXHost.await(() -> {
            LiveData<CameraState> state =
                    ReflectionHelpers.getField(module, "mObservedCameraState");
            return state != null && state.getValue() != null
                    && state.getValue().getType() == CameraState.Type.OPEN;
        }));
    }

    @After
    public void tearDown() {
        if (host != null) {
            module.detachSurface(frames);
            view.close();
            FakeCameraXHost.idle();
            host.release();
        }
        // So no later test, in this class or another, binds against cameras from this one.
        FakeCameraXHost.shutDownCameraX();
        FakeSurfaceProcessors.reset();
        GlFrameFeed.sWriters = null;
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /**
     * Frames asked for during a recording we draw - one cropped to the view's shape, as every
     * recording is by default - are copied from the thread that draws it, with nothing bound
     * again: the recording, its still and its use cases are untouched. A frame the camera sends
     * there reaches the stream, at the size it reads and labelled for the lens. Before #764 the
     * frames waited for the recording to end on every camera but a few.
     */
    @Test
    public void framesAskedForDuringARecordingWeDrawAreCopiedFromIt() throws Exception {
        open(CameraView.AspectRatio.AUTO);
        Object recording = startRecording();
        Object capture = ReflectionHelpers.getField(module, "mVideoCapture");
        Object still = ReflectionHelpers.getField(module, "mImageCapture");
        assertNotNull(still);
        Object camera = ReflectionHelpers.getField(module, "mActiveCamera");
        List<?> bound = new ArrayList<>(ReflectionHelpers.getField(module, "mBoundUseCases"));
        FrameEffect recordingHost = ReflectionHelpers.getField(module, "mRecordingHost");
        assertNotNull("the recording is drawn by us", recordingHost);
        // A bind that shared a stream would be refused, and end the recording.
        FakeSurfaceProcessors.refuse();

        module.attachSurface(frames);

        String state = "state " + ReflectionHelpers.getField(module, "mState");
        assertCarriedOn(state, recording, capture);
        assertSame("nothing is bound again: " + state,
                camera, ReflectionHelpers.getField(module, "mActiveCamera"));
        assertEquals(state, bound, ReflectionHelpers.getField(module, "mBoundUseCases"));
        assertSame("the still stays: " + state, still,
                ReflectionHelpers.getField(module, "mImageCapture"));
        assertCopiedFrom(state, recordingHost);

        // A frame of the recording's, drawn into the copy, reaches the stream.
        FrameRenderThread thread = renderThreadOf(recordingHost);
        Size frameSize = ReflectionHelpers.getField(thread, "mInputSize");
        assertNotNull("CameraX gave the recording's stream to the effect", frameSize);
        ShadowFrameSurfaceTexture.deliverFrame(thread.getInputSurfaceTexture());
        ImageReader reader = ShadowInjectableImageReader.latestReader(PixelFormat.RGBA_8888);
        assertNotNull("the copy asked for a reader to be drawn into", reader);
        assertEquals("at the size the stream reads",
                GlFrameFeed.fitted(frameSize, null, CameraXModule.previewSizeArea(
                        RuntimeEnvironment.getApplication())),
                new Size(reader.getWidth(), reader.getHeight()));
        FakeImage copy = FakeImage.rgbaPixels(reader.getWidth(), reader.getHeight(),
                reader.getWidth() * 4, new byte[reader.getWidth() * reader.getHeight() * 4]);
        copy.setTimestamp(42_000L);
        ShadowInjectableImageReader.offerImage(reader, copy);
        assertTrue("a copy is written into the stream",
                FakeCameraXHost.await(() -> !writers.queued.isEmpty()));
        assertEquals(42_000L, writers.queued.get(0).getTimestamp());
        int sensor = ReflectionHelpers.getField(module, "mSensorOrientation");
        assertEquals(reader.getWidth() + "x" + reader.getHeight() + " at " + sensor
                + ", not flipped", frames.asked.get(0));

        FakeSurfaceProcessors.install();
        view.stopRecording();
        assertTrue("the recording is reported", FakeCameraXHost.await(() -> !view.isRecording()));
        assertBoundAfterTheRecording();
    }

    /**
     * Frames asked for during a recording nothing of ours draws - one in a shape of its own on
     * the back lens, which the camera writes straight into the encoder - are copied from an
     * effect bound on the preview alone, under the recording, which shares no stream and keeps
     * the still.
     */
    @Test
    public void framesAskedForDuringARecordingNothingOfOursDrawsAreCopiedFromThePreview()
            throws Exception {
        open(CameraView.AspectRatio.RATIO_16_9);
        Object recording = startRecording();
        Object capture = ReflectionHelpers.getField(module, "mVideoCapture");
        assertNull("the camera writes the recording itself",
                ReflectionHelpers.getField(module, "mRecordingHost"));
        assertNotNull(ReflectionHelpers.getField(module, "mImageCapture"));
        FakeSurfaceProcessors.refuse();

        module.attachSurface(frames);

        String state = "state " + ReflectionHelpers.getField(module, "mState");
        assertCarriedOn(state, recording, capture);
        assertFalse("no stream is shared: " + state, sharesAStream());
        FrameEffect copyHost = ReflectionHelpers.getField(module, "mCopyHost");
        assertNotNull("an effect is bound on the preview: " + state, copyHost);
        assertCopiedFrom(state, copyHost);
        assertNotNull("the still stays: " + state,
                ReflectionHelpers.getField(module, "mImageCapture"));
        assertTrue(view.isSnapshotWhileRecordingSupported());

        FakeSurfaceProcessors.install();
        view.stopRecording();
        assertTrue("the recording is reported", FakeCameraXHost.await(() -> !view.isRecording()));
        assertBoundAfterTheRecording();
        assertNull("the effect goes with the recording",
                ReflectionHelpers.getField(module, "mCopyHost"));
    }

    /**
     * Frames asked for before the Recorder says the recording started wait for it to, since
     * CameraX carries only a recording it has started through a bind, and are copied once it
     * has.
     */
    @Test
    public void framesAskedForAsTheRecordingStartsAreCopiedOnceItHas() throws Exception {
        open(CameraView.AspectRatio.RATIO_16_9);
        view.startRecording(folder.newFile("a.mp4"));
        assertTrue("the recording starts", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mVideoRecording") != null));
        Object recording = ReflectionHelpers.getField(module, "mVideoRecording");
        Object capture = ReflectionHelpers.getField(module, "mVideoCapture");

        module.attachSurface(frames);
        assertNull("nothing is copied before the recording has started",
                ReflectionHelpers.getField(module, "mGlFeed"));

        // What the Start event does: mark the recording started, then copy what waited for it.
        ReflectionHelpers.setField(module, "mVideoStarted", true);
        ReflectionHelpers.callInstanceMethod(module, "copyStreamsUnderRecording");

        String state = "state " + ReflectionHelpers.getField(module, "mState");
        assertCarriedOn(state, recording, capture);
        assertCopiedFrom(state, ReflectionHelpers.getField(module, "mCopyHost"));
    }

    /**
     * A time-lapse is drawn into an encoder of ours from the preview's stream, every frame of
     * which reaches the effect bound on the preview, so frames asked for during one are copied
     * from that stream, with nothing bound again.
     */
    @Test
    public void framesAskedForDuringATimeLapseAreCopiedFromItsStream() throws Exception {
        open(CameraView.AspectRatio.AUTO);
        view.setTimeLapseSpeed(8);
        view.startRecording(folder.newFile("a.mp4"));
        assertTrue("the time-lapse starts", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mOwnTimeLapse") != null));
        Object recording = ReflectionHelpers.getField(module, "mOwnTimeLapse");
        List<?> bound = new ArrayList<>(ReflectionHelpers.getField(module, "mBoundUseCases"));
        FrameEffect timeLapseHost = ReflectionHelpers.getField(module, "mTimeLapseHost");
        assertNotNull(timeLapseHost);

        module.attachSurface(frames);

        String state = "state " + ReflectionHelpers.getField(module, "mState");
        assertTrue("the time-lapse carries on: " + state, view.isRecording());
        assertSame(state, recording, ReflectionHelpers.getField(module, "mOwnTimeLapse"));
        assertEquals(state, bound, ReflectionHelpers.getField(module, "mBoundUseCases"));
        assertCopiedFrom(state, timeLapseHost);
        assertFalse("from the preview's stream",
                ReflectionHelpers.<Boolean>getField(module, "mFramesFromRecordingStream"));
    }

    /**
     * A lens switch under the recording binds no output for frames attached during it, which
     * would have CameraX share a stream under the recording, and copies them from the next
     * lens, labelled as its frames are.
     */
    @Test
    public void aLensSwitchCopiesTheFramesFromTheNextLens() throws Exception {
        open(CameraView.AspectRatio.AUTO);
        Object recording = startRecording();
        Object capture = ReflectionHelpers.getField(module, "mVideoCapture");
        module.attachSurface(frames);
        Object backCopy = ReflectionHelpers.getField(module, "mGlCopy");
        assertNotNull(backCopy);
        GlFrameFeed feed = ReflectionHelpers.getField(module, "mGlFeed");

        view.toggleCamera();

        String state = "state " + ReflectionHelpers.getField(module, "mState");
        assertEquals(state, CameraView.LensFacing.FRONT, view.getLensFacing());
        assertCarriedOn(state, recording, capture);
        assertFalse("no stream is shared: " + state, sharesAStream());
        assertSame("the same stream is fed: " + state, feed,
                ReflectionHelpers.getField(module, "mGlFeed"));
        Object frontCopy = ReflectionHelpers.getField(module, "mGlCopy");
        assertNotNull(state, frontCopy);
        assertNotSame("copied afresh for the front lens: " + state, backCopy, frontCopy);
        assertTrue("labelled as the front lens's frames",
                ReflectionHelpers.<Boolean>getField(frontCopy, "mFlipped"));
        assertCopiedFrom(state, ReflectionHelpers.getField(module, "mRecordingHost"));
    }

    /** The recording goes on: the same recording, through the same bound VideoCapture. */
    private void assertCarriedOn(String state, Object recording, Object capture) {
        assertTrue("the recording carries on: " + state, view.isRecording());
        assertSame(state, recording, ReflectionHelpers.getField(module, "mVideoRecording"));
        assertSame("the same VideoCapture is kept: " + state,
                capture, ReflectionHelpers.getField(module, "mVideoCapture"));
        assertTrue("the VideoCapture is bound: " + state, ReflectionHelpers
                .<List<?>>getField(module, "mBoundUseCases").contains(capture));
    }

    /** The frames are fed by copies from this effect, and no analysis is bound for them. */
    private void assertCopiedFrom(String state, FrameEffect source) {
        assertNotNull(state, source);
        GlFrameFeed feed = ReflectionHelpers.getField(module, "mGlFeed");
        assertNotNull("the frames are fed: " + state, feed);
        assertSame(state, frames, feed.stream());
        assertNotNull("by a copy: " + state, ReflectionHelpers.getField(module, "mGlCopy"));
        assertSame("from this effect: " + state, source,
                ReflectionHelpers.getField(module, "mGlCopySource"));
        assertNull("no analysis is bound for them: " + state,
                ReflectionHelpers.getField(module, "mStreamAnalysis"));
        for (Object useCase : ReflectionHelpers.<List<?>>getField(module, "mBoundUseCases")) {
            assertFalse(state, useCase instanceof ImageAnalysis);
        }
    }

    /** Once the recording ends, the frames are bound as an analysis, and nothing is copied. */
    private void assertBoundAfterTheRecording() {
        assertTrue("the frames are bound after it", FakeCameraXHost.await(() -> {
            StreamAnalysis analysis = ReflectionHelpers.getField(module, "mStreamAnalysis");
            return analysis != null && analysis.stream == frames;
        }));
        assertNull(ReflectionHelpers.getField(module, "mGlFeed"));
        assertNull(ReflectionHelpers.getField(module, "mGlCopy"));
    }

    /** The render thread an effect draws on. */
    private static FrameRenderThread renderThreadOf(FrameEffect effect) {
        Object processor = ReflectionHelpers.getField(effect, "mProcessor");
        return ReflectionHelpers.getField(processor, "mRenderThread");
    }

    /** Whether CameraX bound a stream shared between use cases, as its StreamSharing is. */
    private boolean sharesAStream() {
        Object camera = ReflectionHelpers.getField(module, "mActiveCamera");
        Object adapter = ReflectionHelpers.callInstanceMethod(camera, "getCameraUseCaseAdapter");
        Collection<?> bound = ReflectionHelpers.callInstanceMethod(adapter, "getCameraUseCases");
        for (Object useCase : bound) {
            if (useCase.getClass().getSimpleName().equals("StreamSharing")) return true;
        }
        return false;
    }

    /**
     * Starts a recording and leaves what the Recorder's Start event leaves behind, which the fake
     * camera never sends.
     *
     * @return the recording
     */
    @NonNull
    private Object startRecording() throws Exception {
        view.startRecording(folder.newFile("a.mp4"));
        assertTrue("the recording starts", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mVideoRecording") != null));
        ReflectionHelpers.setField(module, "mVideoStarted", true);
        Object recording = ReflectionHelpers.getField(module, "mVideoRecording");
        assertNotNull(recording);
        return recording;
    }

    /**
     * Frames for analysis, as a frame stream asks for them: handed over by CameraX's analysis,
     * or written into its surface by copies.
     */
    private static final class Frames implements FrameStream.FrameSurfaceProvider {
        /** Each surface asked for, as "WxH at R, flipped or not". */
        final List<String> asked = new CopyOnWriteArrayList<>();
        /** The size its surface was last asked for at. */
        volatile Size size;

        @Override
        public Surface getSurface(int width, int height, int orientation, boolean flipped) {
            asked.add(width + "x" + height + " at " + orientation
                    + (flipped ? ", flipped" : ", not flipped"));
            size = new Size(width, height);
            return new Surface(new SurfaceTexture(0));
        }

        @Override
        public int getImageFormat() {
            return ImageFormat.YUV_420_888;
        }

        @Override
        public void offerFrame(@NonNull Image image, int orientation, boolean flipped,
                @NonNull Runnable release) {
            release.run();
        }
    }

    /** Writers into the frames' surface, which keep what is queued. */
    private static final class Writers implements GlFrameFeed.Writers {
        /** The stream whose surface is written into, which says its size. */
        private final Frames mFrames;
        /** Every image queued, in order. */
        final List<Image> queued = new CopyOnWriteArrayList<>();

        Writers(Frames frames) {
            mFrames = frames;
        }

        @NonNull
        @Override
        public GlFrameFeed.Writer writerFor(@NonNull Surface surface) {
            Size size = mFrames.size;
            return new GlFrameFeed.Writer() {
                @NonNull
                @Override
                public Image dequeueInputImage() {
                    return FakeImage.yuv420(size.getWidth(), size.getHeight(), 0, 2);
                }

                @Override
                public void queueInputImage(@NonNull Image image) {
                    queued.add(image);
                }

                @Override
                public void close() {}
            };
        }
    }
}
