package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResultsAccess;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.v2.VideoSession.RecordingPath;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.util.List;
import java.util.Set;

/**
 * A recording a renderer draws takes its frames from a SurfaceTexture, which a camera tunes as
 * one more preview unless the session names the stream a recording's. The Galaxy S25 Ultra set
 * it up as a preview stream and recorded it brighter than the stream it writes into the
 * recorder; named VIDEO_RECORD, it set it up as a recording stream and recorded it as it
 * records its own. Every SDR recording takes this path where GL runs: back, front and cut to
 * the view's shape.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class,
        ShadowConfigurableCameraDevice.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class RecordingStreamUseCaseTest {
    /** The view recorded through. */
    private FakeCamera2.TestCameraView cameraView;
    /** The backend under test. */
    private Camera2Module module;
    /** Where a recording goes. */
    private File output;

    @Before
    public void setUp() {
        ShadowConfigurableCameraDevice.reset();
        FakeCamera2.addBackAndFrontCameras(RuntimeEnvironment.getApplication());
        output = new File(RuntimeEnvironment.getApplication().getCacheDir(),
                "use-case-test.mp4");
    }

    @After
    public void tearDown() {
        if (module != null) {
            module.close();
            FakeCamera2.idleMainLooper();
        }
        if (cameraView != null) {
            cameraView.release();
        }
        ShadowConfigurableCameraDevice.reset();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    /** A front recording, drawn to be mirrored, names its renderer's input a recording's. */
    @Test
    @Config(minSdk = 33)
    public void aFrontRecordingsInputIsNamedARecordingsStream() throws Exception {
        givenCamerasThatListARecordingsStream();
        openFront();
        startRecording();

        assertEquals(RecordingPath.RECORDING_RENDERER, session().getRecordingPath());
        assertNamedARecordingsStreamAlone(recordingInput());
    }

    /** So does a back recording cut to the shape of the view it is recorded through. */
    @Test
    @Config(minSdk = 33)
    public void aCutRecordingsInputIsNamedToo() throws Exception {
        givenCamerasThatListARecordingsStream();
        open(1080, 2400);
        startRecording();

        assertEquals(RecordingPath.RECORDING_RENDERER, session().getRecordingPath());
        assertNamedARecordingsStreamAlone(recordingInput());
    }

    /** So does a whole 16:9 back recording, which a renderer draws so a lens switch keeps it. */
    @Test
    @Config(minSdk = 33)
    public void aWholeBackRecordingsInputIsNamedToo() throws Exception {
        givenCamerasThatListARecordingsStream();
        cameraView = FakeCamera2.laidOutCameraView(RuntimeEnvironment.getApplication(), 1080,
                2400);
        module = new Camera2Module(cameraView);
        module.setAspectRatio(CameraView.AspectRatio.RATIO_16_9);
        module.open();
        FakeCamera2.idleMainLooper();
        startRecording();

        assertEquals(RecordingPath.RECORDING_RENDERER, session().getRecordingPath());
        assertNamedARecordingsStreamAlone(recordingInput());
    }

    /**
     * A camera that does not list the use case, as none can before API 33, gets the session it
     * always did, built from its surfaces.
     */
    @Test
    public void aCameraThatDoesNotListItIsLeftToTuneTheStream() throws Exception {
        openFront();
        startRecording();

        assertEquals(RecordingPath.RECORDING_RENDERER, session().getRecordingPath());
        assertTrue("built from its surfaces, naming nothing",
                ShadowConfigurableCameraDevice.getCreatedConfigurations().isEmpty());
        assertTrue(lastSessionSurfaces().contains(recordingInput()));
    }

    /**
     * A camera that lists the use case but will not configure the session that names it records
     * without it, and is not asked again.
     */
    @Test
    @Config(minSdk = 33)
    public void aCameraThatRefusesItRecordsWithoutIt() throws Exception {
        givenCamerasThatListARecordingsStream();
        openFront();
        ShadowConfigurableCameraDevice.failNextSession(new CameraAccessException(
                CameraAccessException.CAMERA_ERROR, "This camera will not take it"));
        module.startRecording(output);
        CaptureResultsAccess.idleUntil(FakeCamera2::idleMainLooper,
                () -> refused().contains(FakeCamera2.FRONT_ID)
                        && recordsInto(recordingInputOrNull()));

        assertTrue("the camera is remembered as refusing it",
                refused().contains(FakeCamera2.FRONT_ID));
        assertTrue("the recording goes ahead", module.isRecording());
        assertEquals(RecordingPath.RECORDING_RENDERER, session().getRecordingPath());
        assertTrue("its session names nothing",
                ShadowConfigurableCameraDevice.getCreatedConfigurations().isEmpty());

        module.stopRecording();
        FakeCamera2.idleMainLooper();
        startRecording();
        assertTrue("nor does the next recording's",
                ShadowConfigurableCameraDevice.getCreatedConfigurations().isEmpty());
    }

    /** Has both cameras list a recording's stream among the use cases they tune for. */
    private static void givenCamerasThatListARecordingsStream() {
        for (String id : new String[] {FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID}) {
            FakeCamera2.setCharacteristic(RuntimeEnvironment.getApplication(), id,
                    CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES, new long[] {
                            CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_DEFAULT,
                            CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW,
                            CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_STILL_CAPTURE,
                            CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD});
        }
    }

    /**
     * Checks the last session built names {@code input} a recording's stream, and leaves every
     * other output to the camera.
     */
    private static void assertNamedARecordingsStreamAlone(@NonNull Surface input) {
        List<SessionConfiguration> created =
                ShadowConfigurableCameraDevice.getCreatedConfigurations();
        assertFalse("the session is built from a configuration", created.isEmpty());
        boolean found = false;
        for (OutputConfiguration output : created.get(created.size() - 1)
                .getOutputConfigurations()) {
            if (output.getSurface() == input) {
                found = true;
                assertEquals("the renderer's input is a recording's stream",
                        CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD,
                        output.getStreamUseCase());
            } else {
                assertEquals("the other outputs are left to the camera",
                        CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_DEFAULT,
                        output.getStreamUseCase());
            }
        }
        assertTrue("the renderer's input is an output of the session", found);
    }

    private void openFront() {
        open(1080, 1920);
        module.setLensFacing(CameraView.LensFacing.FRONT);
        FakeCamera2.idleMainLooper();
    }

    private void open(int width, int height) {
        cameraView = FakeCamera2.laidOutCameraView(RuntimeEnvironment.getApplication(), width,
                height);
        module = new Camera2Module(cameraView);
        module.open();
        FakeCamera2.idleMainLooper();
    }

    private void startRecording() throws Exception {
        module.startRecording(output);
        CaptureResultsAccess.idleUntil(FakeCamera2::idleMainLooper,
                () -> module.isRecording() && recordsInto(recordingInputOrNull()));
        assertTrue("the recording should have started", module.isRecording());
    }

    /** Whether the last session built writes into {@code input}. */
    private static boolean recordsInto(@Nullable Surface input) {
        return input != null && lastSessionSurfaces().contains(input);
    }

    @NonNull
    private static List<Surface> lastSessionSurfaces() {
        List<ShadowConfigurableCameraDevice.Session> sessions =
                ShadowConfigurableCameraDevice.getSessions();
        assertFalse("a session was built", sessions.isEmpty());
        return sessions.get(sessions.size() - 1).surfaces;
    }

    /** The cameras remembered as refusing a session that names its streams. */
    @NonNull
    private Set<String> refused() {
        return ReflectionHelpers.getField(module, "mStreamUseCasesRefused");
    }

    /** The session the module is recording through. */
    @NonNull
    private VideoSession session() {
        Object session = ReflectionHelpers.getField(module, "mActiveSession");
        assertTrue("expected a VideoSession, not " + session, session instanceof VideoSession);
        return (VideoSession) session;
    }

    /** The surface the camera writes a drawn recording's frames into. */
    @NonNull
    private Surface recordingInput() {
        Surface input = recordingInputOrNull();
        assertNotNull("a renderer takes the recording's frames", input);
        return input;
    }

    @Nullable
    private Surface recordingInputOrNull() {
        Object session = ReflectionHelpers.getField(module, "mActiveSession");
        return session instanceof VideoSession
                ? ReflectionHelpers.getField(session, "mRecordingInput") : null;
    }
}
