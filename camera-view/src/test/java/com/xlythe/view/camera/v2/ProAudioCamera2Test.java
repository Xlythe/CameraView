package com.xlythe.view.camera.v2;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Activity;
import android.media.CamcorderProfile;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.media.MicrophoneDirection;
import android.view.ViewGroup;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowConfigurableCameraDevice;
import com.xlythe.view.camera.shadow.ShadowGeotaggingMediaRecorder;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAudioRecord;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.MediaCodecInfoBuilder;
import org.robolectric.shadows.ShadowMediaCodec;
import org.robolectric.shadows.ShadowMediaCodecList;
import org.robolectric.shadows.ShadowMediaRecorder;

import java.io.File;
import java.nio.ByteBuffer;
import java.time.Duration;

/**
 * Which path a Camera2 recording's sound takes: MediaRecorder's own, exactly as before, unless
 * the app asks for a gain, mute, wind reduction or a level meter, which MediaRecorder can't do;
 * then MediaRecorder records the picture alone and the sound is recorded apart.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37, shadows = {
        ShadowConfigurableCameraDevice.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowGeotaggingMediaRecorder.class},
        qualifiers = "w360dp-h800dp-xxxhdpi")
public class ProAudioCamera2Test {
    private Activity activity;
    private FakeCamera2.TestCameraView cameraView;
    private Camera2Module module;
    private File output;

    @Before
    public void setUp() {
        ShadowConfigurableCameraDevice.reset();
        ShadowCallbackCameraCaptureSession.reset();
        ShadowGeotaggingMediaRecorder.forgetLocation();
        ShadowMediaCodec.clearCodecs();
        ShadowMediaCodecList.reset();
        ShadowAudioRecord.clearSource();
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        Shadows.shadowOf(activity.getApplication()).grantPermissions(Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(activity);
        cameraView = new FakeCamera2.TestCameraView(activity);
        activity.setContentView(cameraView, new ViewGroup.LayoutParams(1080, 1920));
        cameraView.layout(0, 0, 1080, 1920);
        module = new Camera2Module(cameraView);
        output = new File(activity.getCacheDir(), "pro-audio.mp4");
        ShadowMediaCodec.addEncoder(MediaFormat.MIMETYPE_AUDIO_AAC,
                new ShadowMediaCodec.CodecConfig(64 * 1024, 64 * 1024,
                        (ByteBuffer in, ByteBuffer out) -> out.put(in)));
    }

    @After
    public void tearDown() {
        module.close();
        FakeCamera2.idleMainLooper();
        cameraView.release();
        ShadowMediaCodec.clearCodecs();
        if (output.exists() && !output.delete()) {
            output.deleteOnExit();
        }
    }

    /** With nothing asked of the sound, MediaRecorder records it, as it always has. */
    @Test
    public void byDefaultMediaRecorderRecordsTheSound() {
        module.open();
        settle();

        module.startRecording(output);
        settle();

        assertFalse(module.recordsOwnSound());
        ShadowMediaRecorder recorder = lastRecorder();
        assertEquals(MediaRecorder.AudioSource.CAMCORDER, recorder.getAudioSource());
        assertEquals(profile().audioCodec, recorder.getAudioEncoder());
        module.stopRecording();
        settle();
    }

    /**
     * A gain sends the sound apart from the picture: MediaRecorder records the picture alone,
     * with the profile's format, encoder, rate and size.
     */
    @Test
    public void aGainRecordsTheSoundApart() {
        cameraView.setAudioGain(-6f);
        module.open();
        settle();

        module.startRecording(output);
        settle();

        assertTrue(module.recordsOwnSound());
        ShadowMediaRecorder recorder = lastRecorder();
        assertNotEquals("no sound source", MediaRecorder.AudioSource.CAMCORDER,
                recorder.getAudioSource());
        assertEquals("no sound encoder", 0, recorder.getAudioEncoder());
        CamcorderProfile profile = profile();
        assertEquals(profile.fileFormat, recorder.getOutputFormat());
        assertEquals(profile.videoCodec, recorder.getVideoEncoder());
        assertEquals(profile.videoFrameRate, recorder.getVideoFrameRate());

        module.stopRecording();
        settle();
        assertFalse("the sound path ends with the recording", module.recordsOwnSound());
    }

    /**
     * A codec chosen for the picture keeps the sound apart: the recorder takes the codec and no
     * sound, beside the library's own sound path.
     */
    @Test
    public void aChosenCodecStillRecordsTheSoundApart() {
        addHevcEncoder();
        module.setVideoCodec(CameraView.VideoCodec.HEVC);
        cameraView.setAudioGain(-6f);
        module.open();
        settle();

        module.startRecording(output);
        settle();

        assertTrue(module.recordsOwnSound());
        ShadowMediaRecorder recorder = lastRecorder();
        assertEquals(MediaRecorder.VideoEncoder.HEVC, recorder.getVideoEncoder());
        assertEquals("no sound encoder", 0, recorder.getAudioEncoder());
        assertNotEquals("no sound source", MediaRecorder.AudioSource.CAMCORDER,
                recorder.getAudioSource());
        module.stopRecording();
        settle();
    }

    /** A voice or a pitch sends it apart too, so the voice can be changed as it is read. */
    @Test
    public void aVoiceRecordsTheSoundApart() {
        cameraView.setVoice(CameraView.VOICE_ROBOT);
        module.open();
        settle();

        module.startRecording(output);
        settle();

        assertTrue(module.recordsOwnSound());
        assertEquals("no sound encoder", 0, lastRecorder().getAudioEncoder());
        module.stopRecording();
        settle();

        cameraView.setVoice(CameraView.VOICE_NONE);
        cameraView.setPitch(0.75f);
        module.startRecording(output);
        settle();
        assertTrue("a pitch alone sends it apart", module.recordsOwnSound());
        module.stopRecording();
        settle();

        cameraView.setPitch(1f);
        module.startRecording(output);
        settle();
        assertFalse("the voice as spoken is MediaRecorder's again", module.recordsOwnSound());
        assertEquals(MediaRecorder.AudioSource.CAMCORDER, lastRecorder().getAudioSource());
        module.stopRecording();
        settle();
    }

    /**
     * The app's own processor sends it apart too, as a voice does, and with it gone the sound is
     * MediaRecorder's again.
     */
    @Test
    public void anAppsProcessorRecordsTheSoundApart() {
        cameraView.setAudioProcessor((samples, offset, count) -> { });
        module.open();
        settle();

        module.startRecording(output);
        settle();
        assertTrue(module.recordsOwnSound());
        assertEquals("no sound encoder", 0, lastRecorder().getAudioEncoder());
        module.stopRecording();
        settle();

        cameraView.setAudioProcessor(null);
        module.startRecording(output);
        settle();
        assertFalse(module.recordsOwnSound());
        assertEquals(MediaRecorder.AudioSource.CAMCORDER, lastRecorder().getAudioSource());
        module.stopRecording();
        settle();
    }

    /** Mute, wind reduction and a level meter each send it apart too. */
    @Test
    public void muteWindAndLevelsRecordTheSoundApart() {
        module.open();
        settle();
        cameraView.setAudioMuted(true);
        module.startRecording(output);
        settle();
        assertTrue(module.recordsOwnSound());
        module.stopRecording();
        settle();

        cameraView.setAudioMuted(false);
        cameraView.setWindNoiseReductionEnabled(true);
        module.startRecording(output);
        settle();
        assertTrue(module.recordsOwnSound());
        module.stopRecording();
        settle();

        cameraView.setWindNoiseReductionEnabled(false);
        cameraView.setOnAudioLevelListener((peak, rms) -> { });
        module.startRecording(output);
        settle();
        assertTrue(module.recordsOwnSound());
        module.stopRecording();
        settle();

        cameraView.setOnAudioLevelListener(null);
        module.startRecording(output);
        settle();
        assertFalse("back to MediaRecorder's own sound", module.recordsOwnSound());
        assertEquals(MediaRecorder.AudioSource.CAMCORDER, lastRecorder().getAudioSource());
        module.stopRecording();
        settle();
    }

    /**
     * Whether the sound goes apart is known before a recording starts, so a pause can be refused
     * up front, and holds while it runs. A time-lapse records no sound, so none apart.
     */
    @Test
    public void theSoundGoingApartIsKnownBeforeTheRecording() {
        module.open();
        settle();
        assertFalse(module.recordsSoundApart());

        cameraView.setAudioGain(-6f);
        assertTrue("the next recording's sound goes apart", module.recordsSoundApart());
        module.startRecording(output);
        settle();
        assertTrue(module.recordsSoundApart());
        module.stopRecording();
        settle();

        module.setTimeLapseSpeed(10);
        assertFalse("a time-lapse has no sound", module.recordsSoundApart());
        module.startRecording(output);
        settle();
        assertFalse(module.recordsOwnSound());
        module.stopRecording();
        settle();
    }

    /** A recording that fails lets the sound it was recording apart go. */
    @Test
    public void aFailedRecordingLetsTheSoundGo() {
        cameraView.setAudioGain(3f);
        module.open();
        settle();
        module.startRecording(output);
        settle();
        assertTrue(module.recordsOwnSound());

        module.onVideoFailed();

        assertFalse(module.recordsOwnSound());
        module.stopRecording();
        settle();
    }

    /** Lists an HEVC encoder, so HEVC can be chosen. */
    private static void addHevcEncoder() {
        MediaFormat format = new MediaFormat();
        format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC);
        format.setString("bitrate-range", "1000-100000000");
        MediaCodecInfo.CodecProfileLevel level = new MediaCodecInfo.CodecProfileLevel();
        level.profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain;
        level.level = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51;
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
                .setName("test.hevc.encoder")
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

    private static CamcorderProfile profile() {
        return CamcorderProfile.get(0, CamcorderProfile.QUALITY_1080P);
    }

    /**
     * A microphone direction is MediaRecorder's own from Android 10, so the sound stays with
     * it, pointed that way; the camera's own direction asks it nothing, as before.
     */
    @Test
    public void aDirectionPointsMediaRecordersMicrophone() {
        cameraView.setMicrophoneDirection(CameraView.MICROPHONE_DIRECTION_TOWARDS_USER);
        module.open();
        settle();

        module.startRecording(output);
        settle();
        assertFalse(module.recordsOwnSound());
        assertEquals(MediaRecorder.AudioSource.CAMCORDER, lastRecorder().getAudioSource());
        assertEquals(MicrophoneDirection.MIC_DIRECTION_TOWARDS_USER, lastDirection());
        module.stopRecording();
        settle();

        cameraView.setMicrophoneDirection(CameraView.MICROPHONE_DIRECTION_AWAY_FROM_USER);
        module.startRecording(output);
        settle();
        assertEquals(MicrophoneDirection.MIC_DIRECTION_AWAY_FROM_USER, lastDirection());
        module.stopRecording();
        settle();

        cameraView.setMicrophoneDirection(CameraView.MICROPHONE_DIRECTION_CAMERA);
        module.startRecording(output);
        settle();
        assertEquals("asked nothing", -1, lastDirection());
        module.stopRecording();
        settle();
    }

    /** Below Android 10 no direction can be asked, so the recording is made as before. */
    @Test
    @Config(sdk = 28)
    public void belowAndroid10ADirectionChangesNothing() {
        cameraView.setMicrophoneDirection(CameraView.MICROPHONE_DIRECTION_TOWARDS_USER);
        module.open();
        settle();

        module.startRecording(output);
        settle();
        assertFalse(module.recordsOwnSound());
        assertEquals(MediaRecorder.AudioSource.CAMCORDER, lastRecorder().getAudioSource());
        assertEquals(-1, lastDirection());
        module.stopRecording();
        settle();
    }

    /** The direction the last recorder was asked for, or -1 for none. */
    private static int lastDirection() {
        return ((ShadowGeotaggingMediaRecorder) Shadow.extract(
                ShadowGeotaggingMediaRecorder.getLastRecorder())).getMicrophoneDirection();
    }

    private ShadowMediaRecorder lastRecorder() {
        MediaRecorder recorder = ShadowGeotaggingMediaRecorder.getLastRecorder();
        assertNotNull("no recorder was made", recorder);
        return Shadows.shadowOf(recorder);
    }

    private static void settle() {
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofSeconds(1));
        FakeCamera2.idleMainLooper();
    }
}
