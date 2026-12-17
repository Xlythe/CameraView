package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.net.Uri;
import android.util.Log;
import android.view.Surface;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.ICameraModule;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.GlFrame;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;
import com.xlythe.view.camera.shadow.ShadowRetiringCameraCaptureSession;
import com.xlythe.view.camera.stream.VideoRecorder;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCameraCharacteristics;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A Camera2 session being replaced: its camera session stops off the main thread, and what it
 * drew into is let go of only once it has, or once the wait for it has given up.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = {29, 37}, shadows = {
        ShadowRetiringCameraCaptureSession.class,
        ShadowConfigurableCameraDevice.class,
        ShadowInjectableImageReader.class,
        ShadowFrameSurfaceTexture.class,
        ShadowRecordingGles20.class})
public class SessionRetirementTest {
    /** Kept beside the session's steps where a swap starts, so only what follows is read. */
    private static final String SWAP = "swap";

    /** Kept beside the session's steps where the camera is closed. */
    private static final String CLOSE = "closing the camera";

    /** Kept beside the session's steps where a session is finalized. */
    private static final String FINALIZED = "finalizing a session";

    /** How a camera session is let go of, in order, all of it on the closing thread. */
    private static final List<String> STOPPED_OFF_MAIN = Arrays.asList(
            "stopRepeating off main", "abortCaptures off main", "close off main");

    /**
     * How a closing camera's session is let go of, on the closing thread: as it always was, its
     * queued requests are left to finish.
     */
    private static final List<String> CLOSED_OFF_MAIN = Arrays.asList(
            "stopRepeating off main", "close off main");

    private final Context context = RuntimeEnvironment.getApplication();
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    /** Whether a picture failed. */
    private final AtomicBoolean failed = new AtomicBoolean();

    @Before
    public void setUp() {
        ShadowRetiringCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
        ShadowLog.clear();
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onShutter() {}
            @Override public void onImageConfirmation() {}
            @Override public void onImageCaptured(File file) {}
            @Override public void onImageSaved(@NonNull Uri uri) {}
            @Override public void onFailure() { failed.set(true); }
        });
        module = new Camera2Module(cameraView);
    }

    @After
    public void tearDown() {
        // Before anything waits on the closing thread, which a held abort would keep busy.
        ShadowRetiringCameraCaptureSession.releaseAborts();
        ShadowRetiringCameraCaptureSession.releaseStops();
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        ShadowRetiringCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
    }

    /**
     * Replacing a session stops, aborts and closes its camera session on the closing thread,
     * which is where the wait for the HAL to flush now falls, and then builds the next.
     */
    @Test
    public void aReplacedSessionStopsOffTheMainThread() {
        open();
        int sessions = ShadowConfigurableCameraDevice.getSessions().size();

        swap();
        FakeCamera2.idleMainLooper();

        assertEquals(STOPPED_OFF_MAIN, eventsSinceSwap().subList(0, 3));
        assertEquals("the next session was built", sessions + 1,
                ShadowConfigurableCameraDevice.getSessions().size());
    }

    /**
     * A session the camera may still draw into once its abort has returned, as a high-speed one
     * is, is let go of only once its camera session reports it has closed, and the next is built
     * after that: let go of when the abort returned, an S25 Ultra's slow-motion encoder left the
     * camera refusing every session after.
     */
    @Test
    public void aSessionDrawnIntoAfterItsAbortGoesOnceItsCameraSessionHasClosed() {
        open();
        startSessionDrawnIntoAfterAbort();
        int sessions = ShadowConfigurableCameraDevice.getSessions().size();
        ShadowRetiringCameraCaptureSession.holdCloses();

        swap();
        FakeCamera2.idleMainLooper();
        assertEquals(STOPPED_OFF_MAIN, eventsSinceSwap().subList(0, 3));
        assertFalse("let go of while the camera could still draw into it",
                eventsSinceSwap().contains("released on main"));
        assertEquals("built before the camera session closed", sessions,
                ShadowConfigurableCameraDevice.getSessions().size());

        ShadowRetiringCameraCaptureSession.releaseCloses();
        FakeCamera2.idleMainLooper();

        assertTrue("let go of once it closed", eventsSinceSwap().contains("released on main"));
        assertEquals("the next session was built", sessions + 1,
                ShadowConfigurableCameraDevice.getSessions().size());
    }

    /**
     * Such a session goes once its camera has closed, as a camera closed under a session with
     * requests under way never reports that session closed, and waiting out the timeout holds a
     * recording's file back for a second.
     */
    @Test
    public void aSessionDrawnIntoAfterItsAbortGoesOnceTheCameraHasClosed() {
        open();
        startSessionDrawnIntoAfterAbort();
        ShadowRetiringCameraCaptureSession.holdCloses();

        swap();
        FakeCamera2.idleMainLooper();
        assertFalse(eventsSinceSwap().contains("released on main"));
        module.close();
        FakeCamera2.idleMainLooper();

        assertTrue("let go of once the camera closed",
                eventsSinceSwap().contains("released on main"));
        assertFalse("waited out the timeout", warned("did not stop within"));
    }

    /**
     * A stream's owner is told it may close its surface only once the session that filled it
     * has stopped on the closing thread: until then the camera may still be writing into it.
     */
    @Test
    public void aStreamsSurfaceIsHandedBackOnlyOnceItsSessionHasClosed() {
        open();
        Stream stream = new Stream();
        try {
            module.attachSurface(stream);
            FakeCamera2.idleMainLooper();
            assertTrue("the session carries the stream", lastSession().surfaces.contains(
                    stream.surface));

            ShadowRetiringCameraCaptureSession.holdAborts();
            ShadowRetiringCameraCaptureSession.record(SWAP);
            module.detachSurface(stream,
                    () -> ShadowRetiringCameraCaptureSession.record("released"));
            ShadowLooper.idleMainLooper();
            assertFalse("handed back while the camera was still flushing into it",
                    eventsSinceSwap().contains("released on main"));

            ShadowRetiringCameraCaptureSession.releaseAborts();
            FakeCamera2.idleMainLooper();

            List<String> events = eventsSinceSwap();
            assertEquals(STOPPED_OFF_MAIN, events.subList(0, 3));
            assertEquals("released on main", events.get(3));
            assertFalse("the next session goes without it",
                    lastSession().surfaces.contains(stream.surface));
        } finally {
            stream.release();
        }
    }

    /**
     * An effect let go of stops, taking its input with it, only once the session drawing into
     * that input has closed.
     */
    @Test
    public void anEffectStopsOnlyOnceItsSessionHasClosed() {
        module.setFrameRenderer(new StopRecordingRenderer());
        open();
        assertNotNull("the frames go through GL", module.getEffect());

        ShadowRetiringCameraCaptureSession.record(SWAP);
        module.setFrameRenderer(null);
        assertNull(module.getEffect());
        assertFalse("stopped while the camera still drew into it",
                eventsSinceSwap().contains("effect stopped off main"));
        FakeCamera2.idleMainLooper();

        List<String> events = eventsSinceSwap();
        assertEquals(STOPPED_OFF_MAIN, events.subList(0, 3));
        assertEquals("the renderer stops on its own thread", "effect stopped off main",
                events.get(3));
    }

    /**
     * A session asked for while the one before is still stopping waits for it, and only the
     * newest of those asked for meanwhile is built.
     */
    @Test
    public void aSessionAskedForMeanwhileWaitsAndOnlyTheNewestIsBuilt() {
        open();
        int sessions = ShadowConfigurableCameraDevice.getSessions().size();
        ShadowRetiringCameraCaptureSession.holdAborts();

        swap();
        ShadowLooper.idleMainLooper();
        Stream stream = new Stream();
        try {
            module.attachSurface(stream);
            ShadowLooper.idleMainLooper();
            assertEquals("nothing is built while the session before stops", sessions,
                    ShadowConfigurableCameraDevice.getSessions().size());

            ShadowRetiringCameraCaptureSession.releaseAborts();
            FakeCamera2.idleMainLooper();

            assertEquals("one session, the newest", sessions + 1,
                    ShadowConfigurableCameraDevice.getSessions().size());
            assertTrue(lastSession().surfaces.contains(stream.surface));
        } finally {
            module.detachSurface(stream, () -> {});
            FakeCamera2.idleMainLooper();
            stream.release();
        }
    }

    /**
     * A picture asked for on the line after a swap waits for the session being built rather than
     * going to the one stopping, and is taken once it is configured.
     */
    @Test
    public void aPictureTakenDuringASwapGoesToTheNextSession() {
        open();
        ShadowRetiringCameraCaptureSession.holdAborts();
        File file = new File(context.getCacheDir(), "retirement.jpg");

        swap();
        ShadowLooper.idleMainLooper();
        module.takePicture(file);
        ShadowLooper.idleMainLooper();
        assertTrue("asked of the session stopping", stills().isEmpty());

        ShadowRetiringCameraCaptureSession.releaseAborts();
        FakeCamera2.idleMainLooper();

        assertEquals("asked of the next session", 1, stills().size());
        assertFalse(failed.get());
    }

    /**
     * Closing the camera while a session stops builds nothing after it, and the view's texture
     * waits for that session to stop drawing into it.
     */
    @Test
    public void closingDuringASwapLetsTheTextureGoOnceTheSessionHasClosed() {
        open();
        int sessions = ShadowConfigurableCameraDevice.getSessions().size();
        ShadowRetiringCameraCaptureSession.holdAborts();

        swap();
        ShadowLooper.idleMainLooper();
        module.close();
        module.runOnceClosed(() -> ShadowRetiringCameraCaptureSession.record("texture"));
        ShadowLooper.idleMainLooper();
        assertFalse("the texture went while the camera still drew into it",
                eventsSinceSwap().contains("texture on main"));

        ShadowRetiringCameraCaptureSession.releaseAborts();
        FakeCamera2.idleMainLooper();

        List<String> events = eventsSinceSwap();
        assertTrue(events + " closes the session before the texture goes",
                events.indexOf("close off main") >= 0
                        && events.indexOf("close off main") < events.indexOf("texture on main"));
        assertEquals("nothing was built for a closed camera", sessions,
                ShadowConfigurableCameraDevice.getSessions().size());
    }

    /**
     * Closing the camera stops and closes its camera session on the closing thread, as a swap
     * does: on a phone, stopping a camera that had only just started held the main thread for
     * about a tenth of a second (#669).
     */
    @Test
    public void closingStopsTheSessionOffTheMainThread() {
        open();

        ShadowRetiringCameraCaptureSession.record(CLOSE);
        module.close();
        FakeCamera2.idleMainLooper();

        List<String> events = eventsSince(CLOSE);
        assertEquals(CLOSED_OFF_MAIN, events.subList(0, Math.min(2, events.size())));
    }

    /**
     * A LEGACY camera's session is aborted as well as stopped as the camera closes, still on the
     * closing thread, so the shim draws nothing more into surfaces about to go.
     */
    @Test
    public void aClosingLegacyCameraAbortsItsSessionOffTheMainThread() throws Exception {
        givenBackCameraLevel(CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY);
        open();

        ShadowRetiringCameraCaptureSession.record(CLOSE);
        module.close();
        FakeCamera2.idleMainLooper();

        List<String> events = eventsSince(CLOSE);
        assertEquals(STOPPED_OFF_MAIN, events.subList(0, Math.min(3, events.size())));
    }

    /**
     * A session the garbage collector finalizes adds no step: the platform's finalizer closes it,
     * on the collector's thread, whenever the collector reaches it.
     */
    @Test
    public void aSessionTheCollectorFinalizesAddsNoStep() {
        open();
        CameraCaptureSession session = ShadowCallbackCameraCaptureSession.getLastSession();
        assertNotNull(session);

        ShadowRetiringCameraCaptureSession.record(FINALIZED);
        ReflectionHelpers.callInstanceMethod(session, "finalize");

        assertEquals(Collections.emptyList(), eventsSince(FINALIZED));
    }

    /**
     * Closed, the camera's sessions let go of their readers, and the view of its texture, only
     * once its camera session has closed: until then the camera may still draw into them.
     */
    @Test
    public void closingLetsTheSurfacesGoOnceTheSessionHasClosed() {
        open();
        assertTrue("the session has readers", ShadowInjectableImageReader.openReaderCount() > 0);
        ShadowRetiringCameraCaptureSession.holdStops();

        ShadowRetiringCameraCaptureSession.record(CLOSE);
        module.close();
        module.runOnceClosed(() -> ShadowRetiringCameraCaptureSession.record("texture"));
        ShadowLooper.idleMainLooper();
        assertFalse("the texture went while the camera still drew into it",
                eventsSince(CLOSE).contains("texture on main"));
        assertTrue("the readers closed while the camera still drew into them",
                ShadowInjectableImageReader.openReaderCount() > 0);

        ShadowRetiringCameraCaptureSession.releaseStops();
        FakeCamera2.idleMainLooper();

        List<String> events = eventsSince(CLOSE);
        assertEquals(CLOSED_OFF_MAIN, events.subList(0, Math.min(2, events.size())));
        assertEquals("texture on main", events.get(2));
        assertEquals(ShadowInjectableImageReader.describeOpenReaders(), 0,
                ShadowInjectableImageReader.openReaderCount());
    }

    /**
     * A closed camera's readers never outlive it for good: when its session's stop never returns,
     * they go once the wait for it gives up, as a swap's do.
     */
    @Test
    public void aClosedCameraLetsItsReadersGoEvenIfItsStopHangs() {
        open();
        ShadowRetiringCameraCaptureSession.holdStops();

        module.close();
        ShadowLooper.idleMainLooper();
        assertTrue("the readers wait for the stop",
                ShadowInjectableImageReader.openReaderCount() > 0);

        ShadowLooper.shadowMainLooper().idleFor(
                Duration.ofMillis(Camera2Module.RETIRE_TIMEOUT_MILLIS));
        assertEquals(ShadowInjectableImageReader.describeOpenReaders(), 0,
                ShadowInjectableImageReader.openReaderCount());
        assertTrue(warned("did not stop within"));
    }

    /**
     * A HAL whose abort never returns doesn't leave the camera without a session: after the
     * wait gives up the next is built, with a warning, and the stopping session's late finish
     * changes nothing.
     */
    @Test
    public void aHungAbortGoesOnAfterTheTimeout() {
        open();
        int sessions = ShadowConfigurableCameraDevice.getSessions().size();
        ShadowRetiringCameraCaptureSession.holdAborts();

        swap();
        ShadowLooper.idleMainLooper();
        ShadowLooper.shadowMainLooper().idleFor(
                Duration.ofMillis(Camera2Module.RETIRE_TIMEOUT_MILLIS - 1));
        assertEquals("built before the wait gave up", sessions,
                ShadowConfigurableCameraDevice.getSessions().size());

        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(1));
        DeviceCloser.awaitConfigurationForTesting();
        ShadowLooper.idleMainLooper();
        assertEquals("built once it gave up", sessions + 1,
                ShadowConfigurableCameraDevice.getSessions().size());
        assertTrue(warned("did not stop within"));
        int repeating = ShadowCallbackCameraCaptureSession.getRepeatingRequests().size();

        ShadowRetiringCameraCaptureSession.releaseAborts();
        FakeCamera2.idleMainLooper();

        assertEquals("the late finish built nothing more", sessions + 1,
                ShadowConfigurableCameraDevice.getSessions().size());
        assertEquals("nor restarted the session built", repeating,
                ShadowCallbackCameraCaptureSession.getRepeatingRequests().size());
    }

    private void open() {
        module.open();
        FakeCamera2.idleMainLooper();
        assertNotNull("the session started",
                ShadowCallbackCameraCaptureSession.getLastRepeatingRequest());
    }

    /**
     * Runs a session the camera may still draw into once its abort has returned, as a high-speed
     * one, which records "released" as it is let go of.
     */
    private void startSessionDrawnIntoAfterAbort() {
        PictureSession heldPastAbort = new PictureSession(module) {
            @Override
            public boolean isDrawnIntoAfterAbort() {
                return true;
            }

            @Override
            public void close() {
                ShadowRetiringCameraCaptureSession.record("released");
                super.close();
            }
        };
        ReflectionHelpers.callInstanceMethod(module, "setSession",
                ReflectionHelpers.ClassParameter.from(Camera2Module.Session.class, heldPastAbort));
        FakeCamera2.idleMainLooper();
    }

    /** Asks for a session in place of the one running, marking where it starts. */
    private void swap() {
        ShadowRetiringCameraCaptureSession.record(SWAP);
        module.setQuality(CameraView.Quality.MEDIUM);
    }

    /** Has the back camera report a hardware level other than the fake camera's FULL. */
    private void givenBackCameraLevel(int level) throws CameraAccessException {
        CameraManager manager = context.getSystemService(CameraManager.class);
        ShadowCameraCharacteristics characteristics =
                Shadow.extract(manager.getCameraCharacteristics(FakeCamera2.BACK_ID));
        characteristics.set(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL, level);
    }

    /** The session's steps since the last {@link #SWAP}, oldest first. */
    private static List<String> eventsSinceSwap() {
        return eventsSince(SWAP);
    }

    /** The session's steps since {@code mark} was last kept, oldest first. */
    private static List<String> eventsSince(String mark) {
        List<String> events = ShadowRetiringCameraCaptureSession.getEvents();
        int marked = events.lastIndexOf(mark + " on main");
        assertTrue(mark + " was marked", marked >= 0);
        return new ArrayList<>(events.subList(marked + 1, events.size()));
    }

    /** The session the camera was asked for last. */
    private static ShadowConfigurableCameraDevice.Session lastSession() {
        List<ShadowConfigurableCameraDevice.Session> sessions =
                ShadowConfigurableCameraDevice.getSessions();
        return sessions.get(sessions.size() - 1);
    }

    /** Every still asked for, told from metering triggers by its JPEG quality. */
    private static List<CaptureRequest> stills() {
        List<CaptureRequest> stills = new ArrayList<>();
        for (CaptureRequest request : ShadowCallbackCameraCaptureSession.getCaptures()) {
            if (request.get(CaptureRequest.JPEG_QUALITY) != null) {
                stills.add(request);
            }
        }
        return stills;
    }

    /** Whether the module warned with a message containing {@code text}. */
    private static boolean warned(String text) {
        for (ShadowLog.LogItem item : ShadowLog.getLogsForTag(ICameraModule.TAG)) {
            if (item.type == Log.WARN && item.msg.contains(text)) {
                return true;
            }
        }
        return false;
    }

    /** A stream that hands the camera one surface, however often it is asked. */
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

    /** Draws nothing, and keeps when it was stopped beside the session's steps. */
    private static final class StopRecordingRenderer implements FrameRenderer {
        @Override
        public boolean onDrawFrame(@NonNull GlFrame frame) {
            return false;
        }

        @Override
        public void onRendererStopped() {
            ShadowRetiringCameraCaptureSession.record("effect stopped");
        }
    }
}
