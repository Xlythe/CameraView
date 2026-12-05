package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.util.Range;

import com.xlythe.view.camera.CameraSoundsTest;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowGeotaggingMediaRecorder;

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
import org.robolectric.shadows.ShadowMediaRecorder;

import java.io.File;
import java.util.Arrays;

/**
 * A recording's frame rate, codec and bit rate on Camera2: the recorder is set up with them, the
 * camera is held to the frame rate while it records, and what the camera or device can't do is
 * recorded as before.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowGeotaggingMediaRecorder.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class VideoFormatCamera2Test {
    /** The profile the fake camera records 1080p with: H.264 at 30 frames and 17 Mbps. */
    private static final int PROFILE_FRAME_RATE = 30;

    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    private File output;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        ShadowMediaCodecList.reset();
        FakeCamera2.addBackAndFrontCameras(context);
        @SuppressWarnings("unchecked")
        Range<Integer>[] ranges = new Range[] {new Range<>(15, 30), new Range<>(30, 30),
                new Range<>(24, 24), new Range<>(60, 60)};
        FakeCamera2.setCharacteristic(context, FakeCamera2.BACK_ID,
                CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, ranges);
        cameraView = FakeCamera2.laidOutCameraView(context, 1080, 1920);
        module = new Camera2Module(cameraView);
        output = new File(context.getCacheDir(), "video-format-test.mp4");
        CameraSoundsTest.resetSounds();
        ShadowCallbackCameraCaptureSession.reset();
    }

    @After
    public void tearDown() {
        module.close();
        cameraView.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        ShadowMediaCodecList.reset();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    @Test
    public void theSteadyRatesAreTheFixedRangesTheCameraLists() {
        module.open();
        FakeCamera2.idleMainLooper();
        assertEquals(Arrays.asList(24, 30, 60), module.getSupportedVideoFrameRates());
    }

    /** A rate the camera holds is the file's, and every recording request holds the camera to it. */
    @Test
    public void aSteadyRateReachesTheRecorderAndTheCamera() {
        module.setVideoFrameRate(24);
        record();

        assertEquals(24, recorder().getVideoFrameRate());
        assertEquals(new Range<>(24, 24), ShadowCallbackCameraCaptureSession
                .getLastRepeatingRequest().get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE));
        // Its own bit rate is the profile's for the size, scaled to the frame rate.
        assertEquals(scaledProfileBitRate() * 24 / PROFILE_FRAME_RATE,
                recorder().getVideoEncodingBitRate(), 1);
    }

    /** A rate the camera doesn't hold is recorded at its own, as before there was a choice. */
    @Test
    public void aRateTheCameraDoesNotHoldIsLeftToTheCamera() {
        module.setVideoFrameRate(50);
        record();

        assertEquals(PROFILE_FRAME_RATE, recorder().getVideoFrameRate());
        assertNull(ShadowCallbackCameraCaptureSession.getLastRepeatingRequest()
                .get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE));
    }

    /** With nothing asked for, the recorder is set up as before. */
    @Test
    public void nothingAskedForRecordsAsBefore() {
        record();

        assertEquals(PROFILE_FRAME_RATE, recorder().getVideoFrameRate());
        assertEquals(MediaRecorder.VideoEncoder.H264, recorder().getVideoEncoder());
        assertEquals(scaledProfileBitRate(), recorder().getVideoEncodingBitRate());
        assertNull(ShadowCallbackCameraCaptureSession.getLastRepeatingRequest()
                .get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE));
    }

    /** A codec this device encodes is the recording's, with everything else the profile's. */
    @Test
    public void aCodecWithAnEncoderIsTheRecordings() {
        addEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC, "1000-100000000");
        assertTrue(module.getSupportedVideoCodecs().contains(CameraView.VideoCodec.HEVC));
        module.setVideoCodec(CameraView.VideoCodec.HEVC);
        record();

        assertEquals(MediaRecorder.VideoEncoder.HEVC, recorder().getVideoEncoder());
        assertEquals(PROFILE_FRAME_RATE, recorder().getVideoFrameRate());
        assertEquals(MediaRecorder.AudioEncoder.AAC, recorder().getAudioEncoder());
        assertEquals(MediaRecorder.OutputFormat.MPEG_4, recorder().getOutputFormat());
    }

    /**
     * A time-lapse takes the codec asked for, as any recording does, and keeps its own frame rate,
     * which its capture rate is worked out from, rather than a steady rate asked for.
     */
    @Test
    public void aTimeLapseTakesTheCodecAndKeepsItsFrameRate() {
        addEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC, "1000-100000000");
        module.setVideoCodec(CameraView.VideoCodec.HEVC);
        module.setVideoFrameRate(24);
        module.setTimeLapseSpeed(10);
        record();

        assertEquals(MediaRecorder.VideoEncoder.HEVC, recorder().getVideoEncoder());
        assertEquals(PROFILE_FRAME_RATE, recorder().getVideoFrameRate());
    }

    /** A codec this device has no encoder for is recorded with the camera's own. */
    @Test
    public void aCodecWithNoEncoderIsLeftToTheCamera() {
        assertFalse(module.getSupportedVideoCodecs().contains(CameraView.VideoCodec.HEVC));
        module.setVideoCodec(CameraView.VideoCodec.HEVC);
        record();

        assertEquals(MediaRecorder.VideoEncoder.H264, recorder().getVideoEncoder());
    }

    /** A bit rate asked for is the recording's, held to what the encoder takes. */
    @Test
    public void aBitRateIsTheRecordingsWithinTheEncodersRange() {
        module.setVideoBitRate(9_000_000);
        record();
        assertEquals(9_000_000, recorder().getVideoEncodingBitRate());
    }

    @Test
    public void aBitRatePastTheEncodersIsHeldToIt() {
        addEncoder(MediaFormat.MIMETYPE_VIDEO_AVC, "1000-12000000");
        module.setVideoBitRate(80_000_000);
        record();
        assertEquals(12_000_000, recorder().getVideoEncodingBitRate());
    }

    /** The choices are kept across a lens switch, as the other recording settings are. */
    @Test
    public void theChoicesAreKeptAcrossALensSwitch() {
        module.setVideoFrameRate(24);
        module.setVideoCodec(CameraView.VideoCodec.H264);
        module.setVideoBitRate(5_000_000);
        module.setTimecodeEnabled(true);
        module.open();
        FakeCamera2.idleMainLooper();
        module.toggleCamera();
        FakeCamera2.idleMainLooper();

        assertEquals(24, module.getVideoFrameRate());
        assertEquals(CameraView.VideoCodec.H264, module.getVideoCodec());
        assertEquals(5_000_000, module.getVideoBitRate());
        assertTrue(module.isTimecodeEnabled());
    }

    private void record() {
        module.open();
        FakeCamera2.idleMainLooper();
        module.startRecording(output);
        FakeCamera2.idleMainLooper();
        assertTrue(module.isRecording());
    }

    /** The fake 1080p profile's bit rate, scaled to the size the recording was given. */
    private int scaledProfileBitRate() {
        ShadowMediaRecorder recorder = recorder();
        return VideoSession.VideoSurface.scaleBitRate(17_000_000, 1920, 1080, recorder.getVideoWidth(),
                recorder.getVideoHeight());
    }

    private static ShadowMediaRecorder recorder() {
        MediaRecorder recorder = ShadowGeotaggingMediaRecorder.getLastRecorder();
        assertNotNull("no recorder was made", recorder);
        return Shadows.shadowOf(recorder);
    }

    private static void addEncoder(String mime, String bitRates) {
        MediaFormat format = new MediaFormat();
        format.setString(MediaFormat.KEY_MIME, mime);
        format.setString("bitrate-range", bitRates);
        MediaCodecInfo.CodecProfileLevel level = new MediaCodecInfo.CodecProfileLevel();
        if (MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime)) {
            level.profile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh;
            level.level = MediaCodecInfo.CodecProfileLevel.AVCLevel51;
        } else {
            level.profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain;
            level.level = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51;
        }
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
                .setName("test." + mime.substring(6) + ".encoder")
                .setIsEncoder(true)
                .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(format)
                        .setIsEncoder(true)
                        .setProfileLevels(new MediaCodecInfo.CodecProfileLevel[] {level})
                        .setColorFormats(new int[] {
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface})
                        .build())
                .build());
    }
}
