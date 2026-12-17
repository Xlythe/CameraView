package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.media.CamcorderProfile;
import android.media.EncoderProfiles;
import android.media.MediaCodecInfo;
import android.media.MediaRecorder;
import android.util.Range;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.camera.camera2.interop.Camera2CameraInfo;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.CameraState;
import androidx.camera.core.DynamicRange;
import androidx.camera.core.Preview;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.video.Quality;
import androidx.camera.video.Recorder;
import androidx.camera.video.VideoCapabilities;
import androidx.lifecycle.LiveData;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAnnouncingCameraManager;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowCamcorderProfile;
import org.robolectric.shadows.ShadowMediaRecorder;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A CameraX recording whose size the other camera can't record (#659). CameraX's Recorder carries
 * a recording on to the other camera by starting its encoder again at that camera's size, which
 * the file's one video track can't take, so such a recording is drawn into an encoder of ours
 * from the preview's stream, at its own size, and the other camera's frames scaled into it. Every
 * other recording stays the Recorder's.
 *
 * <p>The fake cameras record alike, so the front one is made to list fewer qualities, as a phone
 * whose front camera records at most HD would.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi",
        shadows = {ShadowAnnouncingCameraManager.class, ShadowListingCamcorderProfile.class,
                ShadowCallbackCameraCaptureSession.class, ShadowConfigurableCameraDevice.class,
                ShadowInjectableImageReader.class, ShadowFrameSurfaceTexture.class,
                ShadowAvailableTextureView.class})
public class CameraXOwnRecordingTest {
    /** The qualities the front camera is made to lack. */
    private static final List<Quality> ABOVE_HD = Arrays.asList(Quality.UHD, Quality.FHD);

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    /** The host the view is attached to. */
    private FakeCameraXHost host;
    /** The view under test. */
    private CameraView view;
    /** The view's CameraX module. */
    private CameraXModule module;

    @Before
    public void setUp() {
        // Robolectric runs no resetter for a shadow named in a test's own @Config.
        ShadowCallbackCameraCaptureSession.reset();
        ShadowConfigurableCameraDevice.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        CameraXModule.sOwnRecordingForced = false;
        // A provider left by an earlier test class describes that test's cameras and display.
        FakeCameraXHost.shutDownCameraX();
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
        host = new FakeCameraXHost();
        view = host.getCameraView();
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
            view.close();
            FakeCameraXHost.idle();
            host.release();
        }
        // So no later test, in this class or another, binds against cameras from this one.
        FakeCameraXHost.shutDownCameraX();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        CameraInfoAnswers.resetForTesting();
        CameraXModule.sOwnRecordingForced = false;
    }

    /**
     * Where the front camera records the quality smaller, the switch is offered, the recording is
     * drawn into an encoder of ours at the back camera's size while the preview streams at that
     * size, and a toggle carries the same recording on to the front camera.
     */
    @Test
    public void aSizeTheOtherCameraLacksIsRecordedByUs() throws Exception {
        givenAFrontCameraThatRecordsLess();
        view.setQuality(CameraView.Quality.MAX);
        FakeCameraXHost.idle();
        Size back = module.getVideoSize(CameraView.Quality.MAX);
        assertNotNull(back);
        assertTrue("the switch is offered", view.isLensSwitchWhileRecordingSupported());

        view.startRecording(folder.newFile("a.mp4"));
        assertTrue("the recording starts", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mOwnRecording") != null));
        assertTrue(view.isRecording());
        assertNull("CameraX's Recorder doesn't record it",
                ReflectionHelpers.getField(module, "mVideoRecording"));
        assertNull(ReflectionHelpers.getField(module, "mVideoCapture"));
        Object recording = ReflectionHelpers.getField(module, "mOwnRecording");
        assertNull("every frame, at the camera's pace",
                ReflectionHelpers.getField(recording, "mTimeLapse"));
        assertEquals("the preview streams at the recording's size",
                back, ReflectionHelpers.getField(module, "mOwnRecordingSize"));
        assertEquals(back, boundSizeOf(module));
        assertTrue("held to the file's rate",
                (int) ReflectionHelpers.getField(module, "mOwnRecordingFrameRate") > 0);
        assertNotNull("an effect on the preview draws it",
                ReflectionHelpers.getField(module, "mFramesSource"));
        startOursWithAFrame();
        assertTrue(view.isLensSwitchWhileRecordingSupported());
        Object backCamera = ReflectionHelpers.getField(module, "mActiveCamera");

        view.toggleCamera();

        String state = "state " + ReflectionHelpers.getField(module, "mState");
        assertEquals(state, CameraView.LensFacing.FRONT, view.getLensFacing());
        assertTrue("the recording carries on: " + state, view.isRecording());
        assertSame("the same recording: " + state,
                recording, ReflectionHelpers.getField(module, "mOwnRecording"));
        assertNotSame(backCamera, ReflectionHelpers.getField(module, "mActiveCamera"));

        view.stopRecording();
        assertTrue("the recording ends", FakeCameraXHost.await(() -> !view.isRecording()));
        assertNull("the preview goes back to its own size",
                ReflectionHelpers.getField(module, "mOwnRecordingSize"));
    }

    /** Cameras that record alike leave the recording to CameraX's Recorder, as before. */
    @Test
    public void camerasThatRecordAlikeKeepTheRecorder() throws Exception {
        view.startRecording(folder.newFile("a.mp4"));
        assertTrue("the recording starts", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mVideoRecording") != null));
        assertNull(ReflectionHelpers.getField(module, "mOwnRecording"));
        assertNull(ReflectionHelpers.getField(module, "mOwnRecordingSize"));
    }

    /** The test hook draws a recording of ours where the cameras record alike, for a phone. */
    @Test
    public void theHookDrawsOursWhereCamerasRecordAlike() throws Exception {
        CameraXModule.sOwnRecordingForced = true;

        view.startRecording(folder.newFile("a.mp4"));

        assertTrue("ours", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mOwnRecording") != null));
        assertNull(ReflectionHelpers.getField(module, "mVideoRecording"));
        view.stopRecording();
        assertTrue(FakeCameraXHost.await(() -> !view.isRecording()));
    }

    /**
     * A recording of ours starts its recorder once the camera's frames reach it through the bind
     * that brings them, as Camera2 starts its recorder once its session streams. Started with
     * that bind, the recorder took sound for half a second before the first frame came, and the
     * movie opened on sound alone (#822, Galaxy S25 Ultra).
     */
    @Test
    public void ourRecorderStartsWhenTheCamerasFramesReachIt() throws Exception {
        CameraXModule.sOwnRecordingForced = true;

        view.startRecording(folder.newFile("a.mp4"));
        assertTrue("ours", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mOwnRecording") != null));
        FakeCameraXHost.idle();
        Object recording = ReflectionHelpers.getField(module, "mOwnRecording");
        MediaRecorder recorder = ReflectionHelpers.getField(recording, "mRecorder");
        assertTrue("the recording is under way", view.isRecording());
        assertEquals("but its recorder waits for a frame", ShadowMediaRecorder.STATE_PREPARED,
                shadowOf(recorder).getState());
        assertFalse(ReflectionHelpers.<Boolean>getField(module, "mVideoStarted"));

        startOursWithAFrame();

        assertEquals("it starts once one arrives", ShadowMediaRecorder.STATE_RECORDING,
                shadowOf(recorder).getState());
        assertSame(recording, ReflectionHelpers.getField(module, "mOwnRecording"));
        view.stopRecording();
        assertTrue(FakeCameraXHost.await(() -> !view.isRecording()));
    }

    /**
     * A recording our host draws is told whether CameraX gave the host the camera's frames, as
     * it does where it shares no stream (#525), and nothing is learned from that.
     */
    @Test
    public void ourHostKnowsItsFramesAreTheCameras() throws Exception {
        FrameEffect host = startRoutedRecording("a.mp4");

        assertTrue("CameraX says where the frames come from",
                FakeCameraXHost.await(() -> host.isInputFromCamera() != null));
        assertEquals("the camera's own frames", Boolean.TRUE, host.isInputFromCamera());
        stop();
        startRoutedRecording("b.mp4");
        assertNull("the next one is the Recorder's too",
                ReflectionHelpers.getField(module, "mOwnRecording"));
        stop();
    }

    /**
     * Where CameraX shares one stream between the preview and a recording our host draws, that
     * recording is drawn twice, so the next one like it is drawn into an encoder of ours from the
     * preview's stream, once, at its own size (#525).
     */
    @Test
    public void aRecordingFoundSharingAStreamIsDrawnOnceNextTime() throws Exception {
        FrameEffect host = startRoutedRecording("a.mp4");
        Size size = module.getVideoSize(view.getQuality());

        tellTheHostItsFramesAreShared(host, true);
        stop();
        view.startRecording(folder.newFile("b.mp4"));

        assertTrue("ours", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mOwnRecording") != null));
        assertNull(ReflectionHelpers.getField(module, "mVideoRecording"));
        assertEquals("at the recording's size",
                size, ReflectionHelpers.getField(module, "mOwnRecordingSize"));
        assertEquals(size, boundSizeOf(module));
        stop();
    }

    /** A camera later found not to share is forgotten, and records through the Recorder again. */
    @Test
    public void aStreamFoundNoLongerSharedIsForgotten() throws Exception {
        FrameEffect host = startRoutedRecording("a.mp4");
        tellTheHostItsFramesAreShared(host, true);
        tellTheHostItsFramesAreShared(host, false);
        stop();

        startRoutedRecording("b.mp4");
        assertNull(ReflectionHelpers.getField(module, "mOwnRecording"));
        stop();
    }

    /** What is learned is per quality: another quality records through the Recorder. */
    @Test
    public void whatIsLearnedIsForOneQuality() throws Exception {
        FrameEffect host = startRoutedRecording("a.mp4");
        tellTheHostItsFramesAreShared(host, true);
        stop();
        view.setQuality(view.getQuality() == CameraView.Quality.LOW
                ? CameraView.Quality.MAX : CameraView.Quality.LOW);
        FakeCameraXHost.idle();

        startRoutedRecording("b.mp4");
        assertNull(ReflectionHelpers.getField(module, "mOwnRecording"));
        stop();
    }

    /** Starts a recording through CameraX's Recorder that our host draws, and returns the host. */
    private FrameEffect startRoutedRecording(@NonNull String name) throws Exception {
        view.startRecording(folder.newFile(name));
        assertTrue("the recording starts", FakeCameraXHost.await(
                () -> ReflectionHelpers.getField(module, "mVideoRecording") != null));
        // The fake camera's frames never reach the encoder, so CameraX never says it started.
        ReflectionHelpers.setField(module, "mVideoStarted", true);
        FrameEffect host = ReflectionHelpers.getField(module, "mRecordingHost");
        assertNotNull("drawn by our host", host);
        return host;
    }

    /**
     * Has the camera's frame reach the recording of ours under way, which starts its recorder,
     * and waits for the module to hear it started.
     */
    private void startOursWithAFrame() {
        FrameEffect source = ReflectionHelpers.getField(module, "mFramesSource");
        ShadowFrameSurfaceTexture.deliverFrame(source.getRenderThread().getInputSurfaceTexture());
        assertTrue("the recorder starts", FakeCameraXHost.await(
                () -> ReflectionHelpers.<Boolean>getField(module, "mVideoStarted")));
    }

    /** Stops the recording, and waits for it to end. */
    private void stop() {
        view.stopRecording();
        assertTrue("the recording ends", FakeCameraXHost.await(() -> !view.isRecording()));
    }

    /**
     * Has the host's input say whether CameraX's sharing node drew it, as a phone that shares
     * would, and has the module look, as it does when the recording starts.
     */
    private void tellTheHostItsFramesAreShared(@NonNull FrameEffect host, boolean shared) {
        Object processor = ReflectionHelpers.getField(host, "mProcessor");
        ReflectionHelpers.setField(processor, "mInputFromCamera", !shared);
        ReflectionHelpers.callInstanceMethod(module, "noteStreamSharing");
    }

    /**
     * A recording of ours records the sound CameraX's Recorder would: the first AAC-LC profile's
     * where the camera lists one, else mono at 44.1 kHz and 71.6 kb/s, as the Recorder falls
     * back to (CameraX 1.7.0).
     */
    @Test
    @Config(sdk = 37)
    public void ourSoundIsTheRecordersSound() {
        assertEquals("1ch/44100Hz/71662bps",
                CameraXModule.recorderSound(Collections.emptyList(), true).toString());
        List<EncoderProfiles.AudioProfile> listed = Collections.singletonList(
                audioProfile(MediaRecorder.AudioEncoder.AAC, 128_000));
        if (listed.get(0).getProfile() == MediaCodecInfo.CodecProfileLevel.AACObjectLC) {
            assertEquals("the AAC-LC one", "2ch/48000Hz/128000bps",
                    CameraXModule.recorderSound(listed, true).toString());
        } else {
            // As on a Galaxy S25 Ultra, whose AAC profile isn't marked LC.
            assertEquals("no AAC-LC one, so the fallback", "1ch/44100Hz/71662bps",
                    CameraXModule.recorderSound(listed, true).toString());
        }
        assertEquals("the first, where AAC isn't asked for", "2ch/48000Hz/128000bps",
                CameraXModule.recorderSound(listed, false).toString());
    }

    /** A stereo 48 kHz AAC sound profile, as a camera lists one. */
    private static EncoderProfiles.AudioProfile audioProfile(int codec, int bitRate) {
        return ReflectionHelpers.callConstructor(EncoderProfiles.AudioProfile.class,
                ReflectionHelpers.ClassParameter.from(int.class, codec),
                ReflectionHelpers.ClassParameter.from(int.class, 2),
                ReflectionHelpers.ClassParameter.from(int.class, 48_000),
                ReflectionHelpers.ClassParameter.from(int.class, bitRate),
                ReflectionHelpers.ClassParameter.from(int.class,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC));
    }

    /** A recording of ours is encoded at the profile's rate, scaled to its size. */
    @Test
    public void theBitRateIsTheProfilesForTheSize() {
        CamcorderProfile profile = ShadowCamcorderProfile.createProfile(30,
                CamcorderProfile.QUALITY_1080P, MediaRecorder.OutputFormat.MPEG_4,
                MediaRecorder.VideoEncoder.H264, 12_000_000, 30, 1920, 1080,
                MediaRecorder.AudioEncoder.AAC, 96_000, 44_100, 1);
        Size full = new Size(profile.videoFrameWidth, profile.videoFrameHeight);
        assertEquals(profile.videoBitRate, CameraXModule.realTimeBitRate(
                profile, full, CameraView.VideoCodec.AUTO, 0));
        Size half = new Size(profile.videoFrameWidth / 2, profile.videoFrameHeight);
        assertEquals(Math.round(profile.videoBitRate / 2.0), CameraXModule.realTimeBitRate(
                profile, half, CameraView.VideoCodec.AUTO, 0), 1);
        assertEquals("one asked for wins", 4_000_000, CameraXModule.realTimeBitRate(
                profile, full, CameraView.VideoCodec.H264, 4_000_000));
    }

    /**
     * The preview a recording of ours is drawn from is held to the file's rate: fixed where the
     * camera holds it, else the steadiest range reaching it.
     */
    @Test
    public void thePreviewIsHeldToTheRecordingsRate() {
        Set<Range<Integer>> fixed = new HashSet<>(Arrays.asList(
                new Range<>(15, 30), new Range<>(30, 30), new Range<>(24, 24)));
        assertEquals(new Range<>(30, 30), CameraXModule.heldFrameRate(fixed, 30));
        Set<Range<Integer>> variable = new HashSet<>(Arrays.asList(
                new Range<>(7, 30), new Range<>(15, 30), new Range<>(60, 60)));
        assertEquals(new Range<>(15, 30), CameraXModule.heldFrameRate(variable, 30));
        assertNull("none reaches it", CameraXModule.heldFrameRate(variable, 24));
        assertNull("no rate asked", CameraXModule.heldFrameRate(fixed, 0));
    }

    /** The front camera's recording capabilities lose every quality above HD. */
    private void givenAFrontCameraThatRecordsLess() {
        CameraInfoAnswers.setAskerForTesting(CameraXOwnRecordingTest::ask);
        Size front = frontSizeFor(CameraView.Quality.MAX);
        Size back = module.getVideoSize(CameraView.Quality.MAX);
        assertNotNull("the front camera records something", front);
        assertNotEquals("the cameras record different sizes", back, front);
    }

    /** The size the front camera would record a quality at. */
    private Size frontSizeFor(@NonNull CameraView.Quality quality) {
        view.toggleCamera();
        FakeCameraXHost.idle();
        Size size = module.getVideoSize(quality);
        view.toggleCamera();
        FakeCameraXHost.idle();
        assertTrue(FakeCameraXHost.awaitBind(module));
        assertEquals(CameraView.LensFacing.BACK, view.getLensFacing());
        return size;
    }

    /** The bound size the preview's selector asks for. */
    private static Size boundSizeOf(@NonNull CameraXModule module) {
        ResolutionSelector selector =
                ReflectionHelpers.callInstanceMethod(module, "createResolutionSelector");
        assertNotNull(selector.getResolutionStrategy());
        return selector.getResolutionStrategy().getBoundSize();
    }

    /** CameraX's answers, with the front camera's recording capabilities cut down. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private static Object ask(@NonNull CameraInfo info,
            @NonNull CameraInfoAnswers.Question question) {
        switch (question) {
            case CAMERA2:
                return Camera2CameraInfo.from(info);
            case ZOOM_STATE:
                return info.getZoomState();
            case PREVIEW_CAPABILITIES:
                return Preview.getPreviewCapabilities(info);
            case VIDEO_CAPABILITIES:
                VideoCapabilities real = Recorder.getVideoCapabilities(info);
                boolean front = FakeCamera2.FRONT_ID.equals(
                        Camera2CameraInfo.from(info).getCameraId());
                return front ? new UpToHd(real) : real;
            default:
                throw new IllegalArgumentException("Unknown question " + question);
        }
    }

    /** A camera's recording capabilities, without the qualities above HD. */
    private static final class UpToHd implements VideoCapabilities {
        /** CameraX's own. */
        private final VideoCapabilities mReal;

        UpToHd(@NonNull VideoCapabilities real) {
            mReal = real;
        }

        @NonNull
        @Override
        public Set<DynamicRange> getSupportedDynamicRanges() {
            return mReal.getSupportedDynamicRanges();
        }

        @NonNull
        @Override
        public List<Quality> getSupportedQualities(@NonNull DynamicRange range) {
            List<Quality> qualities = new ArrayList<>(mReal.getSupportedQualities(range));
            qualities.removeAll(ABOVE_HD);
            return qualities;
        }

        @Override
        public boolean isQualitySupported(@NonNull Quality quality, @NonNull DynamicRange range) {
            return !ABOVE_HD.contains(quality) && mReal.isQualitySupported(quality, range);
        }
    }
}
