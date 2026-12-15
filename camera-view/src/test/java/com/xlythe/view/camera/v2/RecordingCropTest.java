package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.util.Size;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowUnavailableEgl;
import com.xlythe.view.camera.v2.VideoSession.RecordingPath;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.MediaCodecInfoBuilder;
import org.robolectric.shadows.ShadowMediaCodecList;

import java.io.File;
import java.lang.reflect.Field;

/**
 * A Camera2 recording through a view whose shape the camera has no size for is cut to the view's
 * shape, as CameraX's view port cuts it: drawn by a renderer at a size the camera does not list.
 *
 * <p>The back camera writes 1920x1080, 1280x720 and 640x480, turned a quarter to stand upright, so
 * a phone-shaped view 1080x1920 needs no cut, a 20:9 view does, and so does a landscape view on a
 * TV while the device is upright. What the encoder is drawn is checked in {@code GlMathTest} and
 * on a device, in {@code PresentationDeviceTest}.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowCallbackCameraCaptureSession.class,
        ShadowConfigurableCameraDevice.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class RecordingCropTest {
    /** The view recorded through, laid out at the shape a test gives it. */
    private FakeCamera2.TestCameraView cameraView;
    /** The backend under test. */
    private Camera2Module module;
    /** Where a recording goes. */
    private File output;

    @Before
    public void setUp() {
        ShadowMediaCodecList.reset();
        ShadowConfigurableCameraDevice.reset();
        FakeCamera2.addBackAndFrontCameras(RuntimeEnvironment.getApplication());
        output = new File(RuntimeEnvironment.getApplication().getCacheDir(), "crop-test.mp4");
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
        ShadowMediaCodecList.reset();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    /** A cut needs a renderer, since the camera writes only the sizes it lists. */
    @Test
    public void aCutRecordingIsDrawnByARenderer() {
        assertEquals(RecordingPath.RECORDING_RENDERER,
                VideoSession.recordingPath(false, false, true, false, true, false));
        assertEquals("without GL it stays whole, on the camera", RecordingPath.CAMERA,
                VideoSession.recordingPath(false, false, false, false, true, false));
        assertEquals(RecordingPath.EFFECT,
                VideoSession.recordingPath(true, false, true, false, true, false));
    }

    /** A full-screen 20:9 view records 9:20 upright: 1920x864 as the camera's frame lies. */
    @Test
    public void aRecordingThroughATallViewIsCutToItsShape() throws Exception {
        record(1080, 2400);

        assertEquals(RecordingPath.RECORDING_RENDERER, session().getRecordingPath());
        assertEquals(new Size(1920, 864), recordedSize());
        assertEquals(new Size(1920, 864), recorderSize());
    }

    /**
     * A landscape view with the device upright, as on a TV, records the middle of the upright
     * frame: 608x1080 as the frame lies, shown 1080x608.
     */
    @Test
    public void aRecordingThroughALandscapeViewWhileUprightIsCutToIt() throws Exception {
        record(1280, 720);

        assertEquals(RecordingPath.RECORDING_RENDERER, session().getRecordingPath());
        assertEquals(new Size(608, 1080), recordedSize());
        assertEquals(new Size(608, 1080), recorderSize());
    }

    /** A front recording, already drawn to be mirrored, is cut too. */
    @Test
    public void aFrontRecordingIsCutToo() throws Exception {
        cameraView = FakeCamera2.laidOutCameraView(RuntimeEnvironment.getApplication(), 1080, 2400);
        module = new Camera2Module(cameraView);
        module.setLensFacing(CameraView.LensFacing.FRONT);
        startRecording();

        assertEquals(RecordingPath.RECORDING_RENDERER, session().getRecordingPath());
        assertEquals(new Size(1920, 864), recorderSize());
    }

    /**
     * A preview stream wider than the view sees less of the sensor than a 16:9 recording stream,
     * so the recording is cut to what the preview shows, not only to the view's shape. A
     * 1080x2340 view shows 3900x1800 of the 4000x3000 sensor through a 2400x1080 preview: that is
     * 1872x864 of the 1920x1080 recording stream, where the view's shape alone keeps 1920x886.
     */
    @Test
    public void aRecordingShowsWhatAWiderPreviewStreamShows() throws Exception {
        givenAScreenShapedSize();

        record(1080, 2340);

        assertEquals(new Size(2400, 1080), previewSize());
        assertEquals(FakeCamera2.SIZE_1080P, cameraSize());
        assertEquals(RecordingPath.RECORDING_RENDERER, session().getRecordingPath());
        assertEquals(new Size(1872, 864), recordedSize());
        assertEquals(new Size(1872, 864), recorderSize());
    }

    /** The same for the front camera, whose recording is drawn mirrored. */
    @Test
    public void aFrontRecordingShowsWhatAWiderPreviewStreamShows() throws Exception {
        givenAScreenShapedSize();
        cameraView = FakeCamera2.laidOutCameraView(RuntimeEnvironment.getApplication(), 1080, 2340);
        module = new Camera2Module(cameraView);
        module.setLensFacing(CameraView.LensFacing.FRONT);
        startRecording();

        assertEquals(new Size(2400, 1080), previewSize());
        assertEquals(new Size(1872, 864), recorderSize());
    }

    /**
     * An effect draws the recording from the preview stream, so it keeps the part of that stream
     * the view shows: 2340 of its 2400 columns and all its rows, which has the recording's shape.
     */
    @Test
    public void anEffectDrawsThePartOfThePreviewStreamTheViewShows() throws Exception {
        givenAScreenShapedSize();
        record(1080, 2340);
        VideoSession session = session();
        setRecordingPath(session, RecordingPath.EFFECT);

        float[] crop = session.recordingCrop(recordedSize(), cameraSize());

        assertEquals(2340f / 2400, crop[0], 1e-4f);
        assertEquals(1f, crop[5], 1e-4f);
    }

    /** A view the shape of the camera's frame needs no cut, so the file is the whole frame. */
    @Test
    public void aRecordingThroughAViewOfTheFramesShapeIsWhole() throws Exception {
        record(1080, 1920);

        assertEquals(RecordingPath.RECORDING_RENDERER, session().getRecordingPath());
        assertEquals(new Size(1920, 1080), recordedSize());
        assertEquals(new Size(1920, 1080), recorderSize());
    }

    /** Matching off, the recording is the camera's whole frame. */
    @Test
    public void withMatchingOffTheRecordingIsWhole() throws Exception {
        cameraView = FakeCamera2.laidOutCameraView(RuntimeEnvironment.getApplication(), 1080, 2400);
        module = new Camera2Module(cameraView);
        module.setMatchPreviewAspectRatio(false);
        startRecording();

        assertEquals(RecordingPath.RECORDING_RENDERER, session().getRecordingPath());
        assertEquals(cameraSize(), recorderSize());
    }

    /**
     * A ratio asked for wins over the view's shape, matching on or not, so the recording is the
     * camera's whole frame at that ratio.
     */
    @Test
    public void aRatioAskedForKeepsTheRecordingWhole() throws Exception {
        cameraView = FakeCamera2.laidOutCameraView(RuntimeEnvironment.getApplication(), 1080, 2400);
        module = new Camera2Module(cameraView);
        module.setAspectRatio(CameraView.AspectRatio.RATIO_16_9);
        startRecording();

        assertEquals(RecordingPath.RECORDING_RENDERER, session().getRecordingPath());
        assertEquals(cameraSize(), recorderSize());
    }

    /** Where GL will not run, the recording goes ahead on the camera, whole. */
    @Test
    @Config(shadows = {ShadowUnavailableEgl.class})
    public void whereGlWillNotRunTheRecordingIsWhole() throws Exception {
        record(1080, 2400);

        assertTrue(module.isRecording());
        assertEquals(RecordingPath.CAMERA, session().getRecordingPath());
        assertEquals(cameraSize(), recorderSize());
    }

    /** Each side of the cut is rounded down to a multiple the encoder takes. */
    @Test
    public void eachSideIsRoundedDownToWhatTheEncoderTakes() throws Exception {
        givenAnAvcEncoderAligned(16);

        record(1280, 720);

        assertEquals(new Size(608, 1072), recorderSize());
    }

    /** Where no encoder says, each side is even, which every encoder takes. */
    @Test
    public void withNoEncoderListedEachSideIsEven() {
        assertEquals(new Size(2, 2),
                VideoSession.VideoSurface.encoderAlignment(MediaFormat.MIMETYPE_VIDEO_AVC));
    }

    /** The encoder for the recorder's type of video says what it takes. */
    @Test
    public void theEncodersOwnAlignmentIsRead() {
        givenAnAvcEncoderAligned(16);

        assertEquals(new Size(16, 16),
                VideoSession.VideoSurface.encoderAlignment(MediaFormat.MIMETYPE_VIDEO_AVC));
        assertEquals("another type's encoder says nothing of it", new Size(2, 2),
                VideoSession.VideoSurface.encoderAlignment(MediaFormat.MIMETYPE_VIDEO_HEVC));
        assertEquals(MediaFormat.MIMETYPE_VIDEO_AVC,
                VideoSession.VideoSurface.videoMimeType(MediaRecorder.VideoEncoder.H264));
        assertEquals(MediaFormat.MIMETYPE_VIDEO_HEVC,
                VideoSession.VideoSurface.videoMimeType(MediaRecorder.VideoEncoder.HEVC));
    }

    private void record(int width, int height) {
        cameraView = FakeCamera2.laidOutCameraView(RuntimeEnvironment.getApplication(), width,
                height);
        module = new Camera2Module(cameraView);
        startRecording();
    }

    private void startRecording() {
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertTrue("the recording should have started", module.isRecording());
    }

    /** An AVC encoder whose frames' sides are multiples of {@code alignment}. */
    private static void givenAnAvcEncoderAligned(int alignment) {
        MediaFormat format = new MediaFormat();
        format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_AVC);
        format.setString("alignment", alignment + "x" + alignment);
        MediaCodecInfo.CodecProfileLevel baseline = new MediaCodecInfo.CodecProfileLevel();
        baseline.profile = MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline;
        baseline.level = MediaCodecInfo.CodecProfileLevel.AVCLevel51;
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
                .setName("test.avc.encoder")
                .setIsEncoder(true)
                .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(format)
                        .setIsEncoder(true)
                        .setProfileLevels(new MediaCodecInfo.CodecProfileLevel[] {baseline})
                        .setColorFormats(new int[] {
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface})
                        .build())
                .build());
    }

    /**
     * Has both cameras list a 2400x1080 size too, as a phone with a 20:9 screen does, and confirm
     * it as a preview larger than the one every camera guarantees.
     */
    private static void givenAScreenShapedSize() throws Exception {
        ShadowConfigurableCameraDevice.setSessionConfigurationSupported(true);
        for (String id : new String[] {FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID}) {
            FakeCamera2.addOutputSize(RuntimeEnvironment.getApplication(), id,
                    new Size(2400, 1080));
        }
    }

    /** The size the camera writes the preview at. */
    private Size previewSize() throws ReflectiveOperationException {
        return session().getPreviewSurface().mSize;
    }

    /** Has the session draw the recording as an effect would, from the preview stream. */
    private static void setRecordingPath(VideoSession session, RecordingPath path)
            throws ReflectiveOperationException {
        Field field = VideoSession.class.getDeclaredField("mPath");
        field.setAccessible(true);
        field.set(session, path);
    }

    /** The session the module is recording through. */
    private VideoSession session() throws ReflectiveOperationException {
        Object session = field(Camera2Module.class, module, "mActiveSession");
        assertTrue("expected a VideoSession, not " + session, session instanceof VideoSession);
        return (VideoSession) session;
    }

    private VideoSession.VideoSurface videoSurface() throws ReflectiveOperationException {
        return (VideoSession.VideoSurface) field(VideoSession.class, session(), "mVideoSurface");
    }

    /** The size the camera writes the recording's frames at. */
    private Size cameraSize() throws ReflectiveOperationException {
        VideoSession.VideoSurface surface = videoSurface();
        return new Size(surface.getWidth(), surface.getHeight());
    }

    /** The size the session says the recorder writes. */
    private Size recordedSize() throws ReflectiveOperationException {
        return videoSurface().getRecordedSize();
    }

    /** The size the recorder was told to write. */
    private Size recorderSize() throws ReflectiveOperationException {
        MediaRecorder recorder = (MediaRecorder) field(VideoSession.VideoSurface.class,
                videoSurface(), "mMediaRecorder");
        return new Size(Shadows.shadowOf(recorder).getVideoWidth(),
                Shadows.shadowOf(recorder).getVideoHeight());
    }

    private static Object field(Class<?> owner, Object instance, String name)
            throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }
}
