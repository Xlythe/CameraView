package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.graphics.ImageFormat;
import android.media.Image;
import android.os.Build;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.camera.camera2.compat.quirk.DeviceQuirks;
import androidx.camera.camera2.compat.quirk.DeviceQuirksLoader;
import androidx.camera.camera2.compat.quirk.ExtraSupportedSurfaceCombinationsQuirk;
import androidx.camera.core.CameraState;
import androidx.camera.core.impl.QuirkSettingsHolder;
import androidx.camera.core.impl.Quirks;
import androidx.camera.core.processing.FakeSurfaceProcessors;
import androidx.lifecycle.LiveData;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FrameStream;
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
import org.robolectric.shadows.ShadowBuild;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Frames asked for from a CameraX view during a recording. Where the recording can be carried
 * through a bind of its camera, and the camera holds the frames beside it without CameraX sharing
 * a stream between the preview and the recording, which it can't start under a running one, the
 * camera is bound again under the recording with the frames beside it, as a lens switch binds the
 * other camera under one, so the frames come while it runs (#745). CameraX holds them so only on
 * the devices it adds that combination for, as the Galaxy S25; elsewhere only shared, so there
 * the frames wait for the recording to end. The still gives way to them, as no camera promises
 * it beside them as well.
 *
 * <p>The fake camera feeds no encoder, so the Recorder never says the recording started, and
 * can end it on its own threads at any moment after: each test sets what the Start event leaves
 * behind itself, and reads what a bind did within the call that made it, before the main looper
 * runs again, as CameraXLensSwitchRecordingTest does.</p>
 *
 * <p>CameraX shares a stream through a GL copy that Robolectric can't run: a processor that draws
 * nothing stands in for it, and one that refuses stands in for a bind under the recording that
 * would share. Whether a bind shared is read from the use cases CameraX bound.</p>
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

    @Before
    public void setUp() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        FakeSurfaceProcessors.install();
        // A provider left by an earlier test class describes that test's cameras and display.
        FakeCameraXHost.shutDownCameraX();
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
    }

    /** Opens the view on the device Build describes. */
    private void open() {
        host = new FakeCameraXHost();
        view = host.getCameraView();
        assertEquals(CameraView.Backend.CAMERA_X, view.getBackend());
        module = ReflectionHelpers.getField(view, "mCameraModule");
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
        // Nor on this test's device, which CameraX keeps the quirks of until they're loaded again.
        ShadowBuild.reset();
        loadDeviceQuirks();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /**
     * Frames asked for once the recording has started are analyzed beside it: the camera is
     * bound again with the same recording's VideoCapture and the analysis, sharing no stream,
     * and the recording carries on. Before #745 the analysis waited for the recording to end.
     */
    @Test
    public void framesAskedForDuringARecordingAreBoundBesideIt() throws Exception {
        openOnAGalaxyS25();
        Object recording = startRecording();
        Object capture = ReflectionHelpers.getField(module, "mVideoCapture");

        module.attachSurface(frames);

        String state = "state " + ReflectionHelpers.getField(module, "mState");
        assertFalse("no stream is shared: " + state, sharesAStream());
        assertTrue("the recording carries on: " + state, view.isRecording());
        assertSame(state, recording, ReflectionHelpers.getField(module, "mVideoRecording"));
        assertSame("the same VideoCapture is kept: " + state,
                capture, ReflectionHelpers.getField(module, "mVideoCapture"));
        List<?> bound = ReflectionHelpers.getField(module, "mBoundUseCases");
        assertTrue("the VideoCapture is bound: " + state, bound.contains(capture));
        StreamAnalysis analysis = ReflectionHelpers.getField(module, "mStreamAnalysis");
        assertNotNull("the frames are analyzed: " + state, analysis);
        assertSame(frames, analysis.stream);
        assertTrue("beside the recording: " + state, bound.contains(analysis.useCase));
        assertNull("the still gives way to them: " + state,
                ReflectionHelpers.getField(module, "mImageCapture"));
        assertFalse(view.isSnapshotWhileRecordingSupported());
    }

    /**
     * Frames asked for before the Recorder says the recording started wait for it to, since
     * CameraX carries only a recording it has started through a bind, and are bound beside it
     * once it has.
     */
    @Test
    public void framesAskedForAsTheRecordingStartsAreBoundOnceItHas() throws Exception {
        openOnAGalaxyS25();
        view.startRecording(folder.newFile("a.mp4"));
        assertTrue("the recording starts", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mVideoRecording") != null));
        Object recording = ReflectionHelpers.getField(module, "mVideoRecording");
        Object capture = ReflectionHelpers.getField(module, "mVideoCapture");

        module.attachSurface(frames);
        assertNull("nothing is bound before the recording has started",
                ReflectionHelpers.getField(module, "mStreamAnalysis"));

        // What the Start event does: mark the recording started, then bind what waited for it.
        ReflectionHelpers.setField(module, "mVideoStarted", true);
        ReflectionHelpers.callInstanceMethod(module, "bindStreamsUnderRecording");

        String state = "state " + ReflectionHelpers.getField(module, "mState");
        assertTrue("the recording carries on: " + state, view.isRecording());
        assertSame(state, recording, ReflectionHelpers.getField(module, "mVideoRecording"));
        assertSame(state, capture, ReflectionHelpers.getField(module, "mVideoCapture"));
        StreamAnalysis analysis = ReflectionHelpers.getField(module, "mStreamAnalysis");
        assertNotNull("the frames are analyzed: " + state, analysis);
        assertTrue("beside the recording: " + state, ReflectionHelpers
                .<List<?>>getField(module, "mBoundUseCases").contains(analysis.useCase));
    }

    /**
     * A time-lapse is drawn through GL, which pins its bind, so frames asked for during one wait
     * for it to end, and are bound once it has.
     */
    @Test
    public void framesAskedForDuringATimeLapseWaitForItToEnd() throws Exception {
        openOnAGalaxyS25();
        view.setTimeLapseSpeed(8);
        Object recording = startRecording();

        module.attachSurface(frames);

        assertTrue("the time-lapse runs on", view.isRecording());
        assertSame(recording, ReflectionHelpers.getField(module, "mVideoRecording"));
        assertNull("nothing is bound under it",
                ReflectionHelpers.getField(module, "mStreamAnalysis"));

        view.stopRecording();
        assertTrue("the time-lapse is reported", FakeCameraXHost.await(() -> !view.isRecording()));
        assertTrue("the frames are bound after it", FakeCameraXHost.await(() -> {
            StreamAnalysis analysis = ReflectionHelpers.getField(module, "mStreamAnalysis");
            return analysis != null && analysis.stream == frames;
        }));
    }

    /**
     * On a device CameraX adds no such combination for, it holds a preview, a recording and
     * analysis only by sharing a stream, which a bind under the recording can't start: it would fail partway and leave the recording
     * no more frames. So frames asked for during a recording there leave it untouched, still and
     * all, and are bound once it ends.
     */
    @Test
    public void framesACameraHoldsOnlyBySharingAStreamWaitForTheRecordingToEnd()
            throws Exception {
        open();
        Object recording = startRecording();
        Object capture = ReflectionHelpers.getField(module, "mVideoCapture");
        Object still = ReflectionHelpers.getField(module, "mImageCapture");
        assertNotNull(still);
        // A bind that shared a stream would be refused, and end the recording.
        FakeSurfaceProcessors.refuse();

        module.attachSurface(frames);

        String state = "state " + ReflectionHelpers.getField(module, "mState");
        assertTrue("the recording carries on: " + state, view.isRecording());
        assertSame(state, recording, ReflectionHelpers.getField(module, "mVideoRecording"));
        assertSame(state, capture, ReflectionHelpers.getField(module, "mVideoCapture"));
        assertSame("the still stays: " + state, still,
                ReflectionHelpers.getField(module, "mImageCapture"));
        assertNull("nothing is bound under it: " + state,
                ReflectionHelpers.getField(module, "mStreamAnalysis"));

        FakeSurfaceProcessors.install();
        view.stopRecording();
        assertTrue("the recording is reported", FakeCameraXHost.await(() -> !view.isRecording()));
        assertTrue("the frames are bound after it", FakeCameraXHost.await(() -> {
            StreamAnalysis analysis = ReflectionHelpers.getField(module, "mStreamAnalysis");
            return analysis != null && analysis.stream == frames;
        }));
    }

    /**
     * The devices frames are bound beside a recording on are the ones CameraX adds a preview, a
     * recording and frames to analyze for, read from CameraX itself, so a CameraX that changes
     * them fails here rather than refusing a bind under a recording, which ends it.
     */
    @Test
    public void theDevicesFramesAreBoundBesideARecordingOnAreCameraXs() throws Exception {
        assertEquals(cameraXModels("SUPPORT_EXTRA_LEVEL_3_CONFIGURATIONS_GOOGLE_MODELS"),
                CameraXModule.THREE_STREAM_GOOGLE_MODELS);
        assertEquals(cameraXModels("SUPPORT_EXTRA_LEVEL_3_CONFIGURATIONS_SAMSUNG_MODELS"),
                new HashSet<>(Arrays.asList(CameraXModule.THREE_STREAM_SAMSUNG_MODELS)));
        String[][] devices = {
                {"Google", "google", "Pixel 9 Pro Fold", "true"},
                {"Google", "google", "Pixel 10", "false"},
                {"samsung", "samsung", "SM-S938B", "true"},
                {"samsung", "samsung", "SC-52F", "true"},
                {"samsung", "samsung", "SM-S911B", "false"},
                {"Xiaomi", "Xiaomi", "SM-S938B", "false"},
                {"robolectric", "robolectric", "robolectric", "false"}};
        for (String[] device : devices) {
            ShadowBuild.setManufacturer(device[0]);
            ShadowBuild.setBrand(device[1]);
            ShadowBuild.setModel(device[2]);
            String name = device[0] + " " + device[2];
            boolean cameraX = !new ExtraSupportedSurfaceCombinationsQuirk()
                    .getExtraSupportedSurfaceCombinations("0").isEmpty();
            assertEquals(name, Boolean.parseBoolean(device[3]), cameraX);
            assertEquals(name, cameraX, CameraXModule.holdsThreeStreamsUnshared(
                    Build.MANUFACTURER, Build.BRAND, Build.MODEL));
        }
    }

    /** Opens the view on a Galaxy S25 Ultra, which CameraX adds the three streams for. */
    private void openOnAGalaxyS25() {
        ShadowBuild.setManufacturer("samsung");
        ShadowBuild.setBrand("samsung");
        ShadowBuild.setModel("SM-S938B");
        loadDeviceQuirks();
        open();
    }

    /** Loads CameraX's device quirks again, for the device Build describes now. */
    private static void loadDeviceQuirks() {
        DeviceQuirks.setAll(new Quirks(
                DeviceQuirksLoader.INSTANCE.loadQuirks(QuirkSettingsHolder.instance().get())));
    }

    /** One of the lists of models CameraX's ExtraSupportedSurfaceCombinationsQuirk holds. */
    @SuppressWarnings("unchecked")
    private static Set<String> cameraXModels(@NonNull String field) throws Exception {
        Field models = ExtraSupportedSurfaceCombinationsQuirk.class.getDeclaredField(field);
        models.setAccessible(true);
        return new HashSet<>((Set<String>) models.get(null));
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

    /** Frames for analysis, as a frame stream asks for them, which CameraX hands over. */
    private static final class Frames implements FrameStream.FrameSurfaceProvider {
        @Override
        public Surface getSurface(int width, int height, int orientation, boolean flipped) {
            throw new AssertionError("a stream fed by analysis is never asked for its surface");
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
}
