package com.xlythe.view.camera.legacy;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;

import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResult;
import com.xlythe.view.camera.CaptureResultsAccess;
import com.xlythe.view.camera.gl.FrameRenderThread;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.shadow.ShadowUnavailableEgl;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCamcorderProfile;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * A lens switch asked of a view on the old camera API during a recording. From API 21, where GL
 * runs, the camera writes into a renderer that draws the recording into MediaRecorder's surface,
 * so a switch points the next camera at the same renderer and the recording carries on into the
 * same file. Where GL will not run, the camera hands its frames to the recorder itself, and the
 * switch waits for the recording to be reported.
 *
 * <p>What the next camera's frames look like in the file needs a GPU and is measured on a device,
 * in {@code LensSwitchRecordingDeviceTest}.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowListingCamcorderProfile.class,
        LegacyFrameEffectTest.ShadowTexturedCamera.class})
public class LegacyLensSwitchRecordingTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The view under test, on the old camera API. */
    private CameraView cameraView;
    /** The view's backend. */
    private LegacyCameraModule module;
    /** Every report the recording under test has had, oldest first. */
    private final List<CaptureResult> results = new ArrayList<>();
    /** The file the recording under test writes. */
    private File file;
    /** The camera releases a test holds back, or null where it lets them run. */
    private List<Runnable> heldReleases;

    @Before
    public void setUp() {
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
        addCamera(1, Camera.CameraInfo.CAMERA_FACING_FRONT);
        open();
    }

    @After
    public void tearDown() {
        // A release left held would keep every later open waiting.
        if (heldReleases != null) {
            letGo(heldReleases);
        }
        LegacyCameraCloser.setReleaser(Runnable::run);
        cameraView.close();
        idle();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
    }

    /** The old API says it can carry a recording through a switch, before and during one. */
    @Test
    public void theOldApiSaysItCanSwitchWhileRecording() throws Exception {
        assertTrue(cameraView.isLensSwitchWhileRecordingSupported());
        record();
        assertTrue(cameraView.isLensSwitchWhileRecordingSupported());
    }

    /**
     * A back recording is drawn from the front camera into the same recorder after a toggle, by
     * the same renderer, mirrored as the front preview is; and reported once, when it stops.
     */
    @Test
    public void aToggleCarriesTheRecordingToTheFrontCamera() throws Exception {
        record();
        MediaRecorder recorder = recorder();
        LegacyEffect effect = module.getEffect();
        assertNotNull(effect);

        cameraView.toggleCamera();
        idle();

        assertEquals(CameraView.LensFacing.FRONT, cameraView.getLensFacing());
        assertTrue("the recording runs on", cameraView.isRecording());
        assertSame("the same recorder writes the same file", recorder, recorder());
        assertSame("the same renderer draws it", effect, module.getEffect());
        assertSame("the front camera writes into the renderer",
                rendererOf(effect).getInputSurfaceTexture(), previewTexture());
        assertTrue("the file holds a mirrored stretch", module.isFrontVideoMirrored());
        assertTrue(results.isEmpty());

        stop();
        assertOneReport();
    }

    /**
     * The camera a recording is carried on to is held at the steady rate a recording starts at,
     * as the camera it started on was, and gets its own preview range back when the recording
     * ends. The ranges are a Galaxy S25 Ultra's.
     */
    @Test
    public void theNextCameraHoldsTheRecordingsFrameRate() throws Exception {
        listS25FrameRates(ReflectionHelpers.getField(module, "mCamera"));
        Camera front = Camera.open(1);
        try {
            listS25FrameRates(front);
        } finally {
            front.release();
        }
        record();
        assertArrayEquals(new int[] {30000, 30000}, previewFpsRange());

        cameraView.toggleCamera();
        idle();

        assertEquals(CameraView.LensFacing.FRONT, cameraView.getLensFacing());
        assertArrayEquals("the front camera holds the recording's rate",
                new int[] {30000, 30000}, previewFpsRange());
        stop();
        assertArrayEquals("the front camera's own range", new int[] {15000, 30000},
                previewFpsRange());
    }

    /** A front recording is carried on to the back camera the same way. */
    @Test
    public void aFrontRecordingIsCarriedToTheBackCamera() throws Exception {
        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        idle();
        record();
        MediaRecorder recorder = recorder();

        cameraView.toggleCamera();
        idle();

        assertEquals(CameraView.LensFacing.BACK, cameraView.getLensFacing());
        assertTrue(cameraView.isRecording());
        assertSame(recorder, recorder());
        stop();
        assertOneReport();
    }

    /** A lens set during a recording carries it on too. */
    @Test
    public void aLensSetCarriesTheRecording() throws Exception {
        record();
        MediaRecorder recorder = recorder();

        cameraView.setLensFacing(CameraView.LensFacing.FRONT);
        idle();

        assertEquals(CameraView.LensFacing.FRONT, cameraView.getLensFacing());
        assertSame(recorder, recorder());
        stop();
        assertOneReport();
    }

    /**
     * A time-lapse is carried to the front camera like any recording drawn through GL: the same
     * renderer draws the front camera into the same recorder, on the same schedule, so its clock
     * carries on rather than starting again.
     */
    @Test
    public void aTimeLapseIsCarriedOnItsSchedule() throws Exception {
        cameraView.setTimeLapseSpeed(8);
        record();
        assertTrue(cameraView.isLensSwitchWhileRecordingSupported());
        MediaRecorder recorder = recorder();
        Object timeLapse = ReflectionHelpers.getField(module, "mRecordingTimeLapse");
        assertNotNull("the renderer keeps the time-lapse's frames", timeLapse);
        LegacyEffect effect = module.getEffect();
        assertNotNull(effect);

        cameraView.toggleCamera();
        idle();

        assertEquals(CameraView.LensFacing.FRONT, cameraView.getLensFacing());
        assertTrue("the time-lapse runs on", cameraView.isRecording());
        assertSame("the same recorder writes the same file", recorder, recorder());
        assertSame("on the same schedule", timeLapse,
                ReflectionHelpers.getField(module, "mRecordingTimeLapse"));
        assertSame("the same renderer draws it", effect, module.getEffect());
        assertSame("the front camera writes into the renderer",
                rendererOf(effect).getInputSurfaceTexture(), previewTexture());
        stop();
        assertOneReport();
    }

    /** Closing the camera after a switch ends the carried recording there, with one report. */
    @Test
    public void closingAfterASwitchReportsTheRecording() throws Exception {
        record();
        cameraView.toggleCamera();
        idle();

        cameraView.close();
        idle();
        CaptureResultsAccess.idleUntil(LegacyLensSwitchRecordingTest::idle,
                () -> !results.isEmpty());
        CaptureResultsAccess.awaitReports();
        idle();

        assertFalse(cameraView.isRecording());
        assertOneReport();
    }

    /**
     * Where GL will not run the camera hands its frames to the recorder, which cannot be given
     * another camera, so the old API says so and a toggle waits for the recording.
     */
    @Test
    @Config(shadows = {ShadowUnavailableEgl.class})
    public void withoutGlAToggleWaitsForTheRecording() throws Exception {
        assertFalse(cameraView.isLensSwitchWhileRecordingSupported());
        record();
        assertFalse(cameraView.isLensSwitchWhileRecordingSupported());

        cameraView.toggleCamera();
        idle();
        assertTrue("the recording runs on", cameraView.isRecording());
        assertEquals(CameraView.LensFacing.BACK, cameraView.getLensFacing());

        stop();
        assertOneReport();
        CaptureResultsAccess.idleUntil(LegacyLensSwitchRecordingTest::idle,
                () -> cameraView.getLensFacing() == CameraView.LensFacing.FRONT);
    }

    /** A device with one camera has nothing to switch to. */
    @Test
    public void aLoneCameraHasNothingToSwitchTo() {
        cameraView.close();
        idle();
        ShadowCamera.clearCameraInfo();
        addCamera(0, Camera.CameraInfo.CAMERA_FACING_BACK);
        open();

        assertFalse(cameraView.isLensSwitchWhileRecordingSupported());
    }

    /**
     * A recording asked for while a switch waits for the camera closed before it is held for the
     * next camera, with no recorder yet (#696). A second switch in that time waits for it, as one
     * asked during a recording that can't be carried does: the recording starts on the camera it
     * was asked of, and the switch follows once it stops.
     */
    @Test
    public void aSwitchWhileARecordingWaitsForTheCameraWaitsForTheRecording() throws Exception {
        List<Runnable> releases = holdReleases();
        cameraView.toggleCamera();
        idle();
        assertNull("the front camera waits for the back one's release", camera());
        file = folder.newFile("held.mp4");
        cameraView.startRecording(file, results::add);
        idle();
        assertTrue("held, it counts as recording", cameraView.isRecording());

        cameraView.toggleCamera();
        idle();
        letGo(releases);

        assertEquals(CameraView.LensFacing.FRONT, cameraView.getLensFacing());
        assertNotNull("the recording starts on the front camera", recorder());
        assertTrue(results.isEmpty());
        stop();
        assertOneReport();
        letGo(releases);
        assertEquals("the switch follows the recording", CameraView.LensFacing.BACK,
                cameraView.getLensFacing());
        assertNotNull(camera());
    }

    /**
     * At the backend, a switch while a recording waits for the camera has no recorder to carry
     * on, so the held recording is cancelled as a close cancels it, and the next camera opens
     * without one.
     */
    @Test
    public void theBackendCancelsAHeldRecordingOnASwitch() throws Exception {
        List<Runnable> releases = holdReleases();
        cameraView.toggleCamera();
        idle();
        file = folder.newFile("held.mp4");
        cameraView.startRecording(file, results::add);
        idle();
        assertTrue("held, it counts as recording", module.isRecording());

        module.toggleCamera();
        idle();
        CaptureResultsAccess.idleUntil(LegacyLensSwitchRecordingTest::idle,
                () -> !results.isEmpty());

        assertEquals("one report: " + results, 1, results.size());
        assertTrue("cancelled, not " + results.get(0),
                results.get(0) instanceof CaptureResult.Failure
                        && ((CaptureResult.Failure) results.get(0)).getError()
                        instanceof CameraError.Cancelled);
        assertFalse(module.isRecording());
        letGo(releases);
        assertNotNull("the back camera opens again", camera());
        assertNull("without a recording", recorder());
    }

    /**
     * A picture asked for while a carried recording waits for the next camera is held, and once
     * that camera writes into the renderer, it is drawn from the recording, as one asked during
     * the recording is.
     */
    @Test
    public void aPictureAskedForAsARecordingIsCarriedIsDrawnFromIt() throws Exception {
        record();
        MediaRecorder recorder = recorder();
        List<Runnable> releases = holdReleases();
        cameraView.toggleCamera();
        idle();
        assertNull("the front camera waits for the back one's release", camera());
        List<CaptureResult> picture = new ArrayList<>();

        cameraView.takePicture(folder.newFile("during.jpg"), picture::add);
        idle();
        assertTrue("nothing is reported while the camera reopens: " + picture,
                picture.isEmpty());

        letGo(releases);
        assertNotNull("the front camera opened", camera());
        assertSame("the recording is carried on", recorder, recorder());
        assertTrue("the picture is drawn from the recording",
                ReflectionHelpers.<Boolean>getField(module, "mTakingPicture"));
        assertTrue("and has not failed: " + picture, picture.isEmpty());
    }

    /** Holds every camera release until {@link #letGo} runs it, as a slow phone takes its time. */
    private List<Runnable> holdReleases() {
        heldReleases = new ArrayList<>();
        LegacyCameraCloser.setReleaser(heldReleases::add);
        return heldReleases;
    }

    /** Runs the releases held so far, and what waited for them, until none are left. */
    private static void letGo(List<Runnable> releases) {
        while (!releases.isEmpty()) {
            List<Runnable> now = new ArrayList<>(releases);
            releases.clear();
            for (Runnable release : now) {
                release.run();
            }
            idle();
        }
    }

    /** The open camera, or null while none is. */
    private Camera camera() {
        return ReflectionHelpers.getField(module, "mCamera");
    }

    /** Opens a view on the old camera API, and waits for it. */
    private void open() {
        Application context = RuntimeEnvironment.getApplication();
        shadowOf(context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        cameraView = new CameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        assertEquals(CameraView.Backend.LEGACY, cameraView.getBackend());
        module = ReflectionHelpers.getField(cameraView, "mCameraModule");
        cameraView.open();
        idle();
        assertTrue(cameraView.isOpen());
    }

    private void record() throws Exception {
        file = folder.newFile("a.mp4");
        cameraView.startRecording(file, results::add);
        idle();
        assertTrue("the recording should have started", cameraView.isRecording());
    }

    /**
     * Stops the recording and waits for its report. Its motion track is written on a thread of
     * its own, and the report comes back to the main thread after, by way of the reporting thread.
     */
    private void stop() throws Exception {
        cameraView.stopRecording();
        idle();
        assertFalse(cameraView.isRecording());
        CaptureResultsAccess.idleUntil(LegacyLensSwitchRecordingTest::idle,
                () -> !results.isEmpty());
        CaptureResultsAccess.awaitReports();
        idle();
    }

    /** The recording was reported once, as written to its file. */
    private void assertOneReport() {
        assertEquals("one report: " + results, 1, results.size());
        CaptureResult result = results.get(0);
        assertTrue("written, not " + result, result instanceof CaptureResult.Success);
        assertEquals(file, ((CaptureResult.Success) result).getFile());
    }

    private MediaRecorder recorder() {
        return ReflectionHelpers.getField(module, "mVideoRecorder");
    }

    /** Has a camera list a Galaxy S25 Ultra's frame rate ranges, at its preview range. */
    private static void listS25FrameRates(Camera camera) {
        Camera.Parameters parameters = camera.getParameters();
        parameters.set("preview-fps-range-values",
                "(15000,15000),(24000,24000),(15000,30000),(30000,30000)");
        parameters.set("preview-fps-range", "15000,30000");
        camera.setParameters(parameters);
    }

    /** The open camera's preview frame rate range. */
    private int[] previewFpsRange() {
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        int[] range = new int[2];
        camera.getParameters().getPreviewFpsRange(range);
        return range;
    }

    private static FrameRenderThread rendererOf(LegacyEffect effect) {
        return ReflectionHelpers.getField(effect, "mRenderer");
    }

    /** The texture the open camera writes its preview into. */
    private SurfaceTexture previewTexture() {
        Camera camera = ReflectionHelpers.getField(module, "mCamera");
        assertNotNull("the camera is open", camera);
        LegacyFrameEffectTest.ShadowTexturedCamera shadow = Shadow.extract(camera);
        return shadow.getPreviewTexture();
    }

    private static void addCamera(int id, int facing) {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = facing;
        info.orientation = facing == Camera.CameraInfo.CAMERA_FACING_FRONT ? 270 : 90;
        info.canDisableShutterSound = true;
        ShadowCamera.addCameraInfo(id, info);
        for (int quality : new int[] {CamcorderProfile.QUALITY_LOW,
                CamcorderProfile.QUALITY_HIGH, CamcorderProfile.QUALITY_720P}) {
            ShadowCamcorderProfile.addProfile(id, quality,
                    ShadowCamcorderProfile.createProfile(30, quality,
                            MediaRecorder.OutputFormat.MPEG_4,
                            MediaRecorder.VideoEncoder.H264, 8_000_000, 30, 1280, 720,
                            MediaRecorder.AudioEncoder.AAC, 96_000, 44_100, 1));
        }
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }
}
