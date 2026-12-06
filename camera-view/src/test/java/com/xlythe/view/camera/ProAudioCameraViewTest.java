package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.util.SparseArray;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.AudioDeviceInfoBuilder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The pro audio settings on CameraView: inputs, gain, mute, wind reduction, the app's processor
 * and their state.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class ProAudioCameraViewTest {
    private Activity activity;

    @Before
    public void setUp() {
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        Shadows.shadowOf((AudioManager) activity.getSystemService(Context.AUDIO_SERVICE))
                .setInputDevices(Arrays.asList(
                        input(AudioDeviceInfo.TYPE_BUILTIN_MIC),
                        input(AudioDeviceInfo.TYPE_TELEPHONY),
                        input(AudioDeviceInfo.TYPE_USB_DEVICE),
                        input(AudioDeviceInfo.TYPE_REMOTE_SUBMIX),
                        input(AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
                        input(AudioDeviceInfo.TYPE_FM_TUNER)));
    }

    /** Nothing is asked of the sound until the app asks. */
    @Test
    public void theDefaultsAskNothing() {
        CameraView camera = new CameraView(activity);
        assertEquals(0f, camera.getAudioGain(), 0f);
        assertFalse(camera.isAudioMuted());
        assertFalse(camera.isWindNoiseReductionEnabled());
        assertTrue(camera.isWindNoiseReductionSupported());
        assertNull(camera.getAudioInput());
        assertFalse(camera.getProAudio().needsProcessing());
    }

    /** The inputs are those that hear the world: no call, tuner or the device's own output. */
    @Test
    public void theInputsHearTheWorld() {
        CameraView camera = new CameraView(activity);
        List<AudioDeviceInfo> inputs = camera.getAudioInputs();
        List<Integer> types = new ArrayList<>();
        for (AudioDeviceInfo input : inputs) {
            types.add(input.getType());
        }
        // Robolectric's devices keep only some input types; those it keeps are filtered here.
        assertTrue(types.toString(), types.contains(AudioDeviceInfo.TYPE_USB_DEVICE));
        assertTrue(types.toString(), types.contains(AudioDeviceInfo.TYPE_BLUETOOTH_SCO));
        assertFalse(types.toString(), types.contains(AudioDeviceInfo.TYPE_TELEPHONY));
        assertFalse(types.toString(), types.contains(AudioDeviceInfo.TYPE_REMOTE_SUBMIX));
        assertFalse(types.toString(), types.contains(AudioDeviceInfo.TYPE_FM_TUNER));
        assertFalse(AudioInputs.hearsTheWorld(AudioDeviceInfo.TYPE_TELEPHONY));
        assertFalse(AudioInputs.hearsTheWorld(AudioDeviceInfo.TYPE_REMOTE_SUBMIX));
        assertFalse(AudioInputs.hearsTheWorld(AudioDeviceInfo.TYPE_FM_TUNER));
        assertFalse(AudioInputs.hearsTheWorld(AudioDeviceInfo.TYPE_TV_TUNER));
        assertTrue(AudioInputs.hearsTheWorld(AudioDeviceInfo.TYPE_BUILTIN_MIC));
        assertTrue(AudioInputs.hearsTheWorld(AudioDeviceInfo.TYPE_WIRED_HEADSET));

        AudioDeviceInfo usb = inputs.get(types.indexOf(AudioDeviceInfo.TYPE_USB_DEVICE));
        camera.setAudioInput(usb);
        assertSame(usb, camera.getAudioInput());
        assertTrue(camera.getProAudio().hasInput());
        camera.setAudioInput(null);
        assertNull(camera.getAudioInput());
    }

    /** The gain is held to -60 to 30 dB. */
    @Test
    public void theGainIsHeldToItsRange() {
        CameraView camera = new CameraView(activity);
        camera.setAudioGain(45f);
        assertEquals(30f, camera.getAudioGain(), 0f);
        camera.setAudioGain(-90f);
        assertEquals(-60f, camera.getAudioGain(), 0f);
    }

    /** Gain, mute, wind reduction and the input survive a configuration change. */
    @Test
    public void theSettingsSurviveARestore() {
        CameraView camera = new CameraView(activity);
        camera.setId(1);
        AudioDeviceInfo usb = camera.getAudioInputs().get(0);
        camera.setAudioGain(-12f);
        camera.setAudioMuted(true);
        camera.setWindNoiseReductionEnabled(true);
        camera.setAudioInput(usb);

        SparseArray<Parcelable> state = new SparseArray<>();
        camera.saveHierarchyState(state);
        CameraView restored = new CameraView(activity);
        restored.setId(1);
        restored.restoreHierarchyState(state);

        assertEquals(-12f, restored.getAudioGain(), 0f);
        assertTrue(restored.isAudioMuted());
        assertTrue(restored.isWindNoiseReductionEnabled());
        assertEquals(usb.getId(), restored.getAudioInput().getId());
    }

    /** A level listener alone asks for processing, and taking it away asks for none. */
    @Test
    public void aLevelListenerAsksForProcessing() {
        CameraView camera = new CameraView(activity);
        camera.setOnAudioLevelListener((peak, rms) -> { });
        assertTrue(camera.getProAudio().needsProcessing());
        camera.setOnAudioLevelListener(null);
        assertFalse(camera.getProAudio().needsProcessing());
    }

    /**
     * Sound recorded apart from the picture has no pause to keep the two in step, so a recording
     * whose sound is processed doesn't pause, and one asking nothing of its sound does again.
     */
    @Test
    public void processedSoundRefusesAPause() {
        CameraView camera = new CameraView(activity);
        assertTrue(camera.isRecordingPauseSupported());

        camera.setAudioGain(6f);
        assertFalse(camera.isRecordingPauseSupported());

        camera.setAudioGain(0f);
        camera.setOnAudioLevelListener((peak, rms) -> { });
        assertFalse(camera.isRecordingPauseSupported());

        camera.setOnAudioLevelListener(null);
        assertTrue(camera.isRecordingPauseSupported());

        camera.setVoice(CameraView.VOICE_ROBOT);
        assertFalse(camera.isRecordingPauseSupported());
        camera.setVoice(CameraView.VOICE_NONE);
        camera.setPitch(1.5f);
        assertFalse(camera.isRecordingPauseSupported());
        camera.setPitch(1f);
        assertTrue(camera.isRecordingPauseSupported());
    }

    /**
     * The microphone direction is the camera's until the app chooses another, which is kept,
     * survives a restore, and is refused when it is none of the three.
     */
    @Test
    public void theMicrophoneDirectionIsKept() {
        CameraView camera = new CameraView(activity);
        assertEquals(CameraView.MICROPHONE_DIRECTION_CAMERA, camera.getMicrophoneDirection());
        assertTrue(camera.isMicrophoneDirectionSupported());
        camera.setMicrophoneDirection(CameraView.MICROPHONE_DIRECTION_TOWARDS_USER);
        assertEquals(CameraView.MICROPHONE_DIRECTION_TOWARDS_USER,
                camera.getMicrophoneDirection());
        try {
            camera.setMicrophoneDirection(7);
            fail("taken");
        } catch (IllegalArgumentException expected) {
            // No such direction.
        }

        camera.setId(42);
        SparseArray<Parcelable> state = new SparseArray<>();
        camera.saveHierarchyState(state);
        CameraView restored = new CameraView(activity);
        restored.setId(42);
        restored.restoreHierarchyState(state);
        assertEquals(CameraView.MICROPHONE_DIRECTION_TOWARDS_USER,
                restored.getMicrophoneDirection());
    }

    @Test
    @Config(sdk = 28)
    public void belowAndroid10NoDirectionIsSupported() {
        assertFalse(new CameraView(activity).isMicrophoneDirectionSupported());
    }

    /**
     * A stream reads its camera's input, direction, gain, mute, wind reduction and level
     * listener: the same settings recordings read, which reach it as they change.
     */
    @Test
    public void aStreamReadsItsCamerasSound() {
        Shadows.shadowOf(activity.getApplication()).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        CameraView camera = new CameraView(activity);
        VideoStream stream = camera.stream(new VideoStream.Params.Builder()
                .setVideoEnabled(false).build());
        try {
            assertSame(camera.getProAudio(), stream.getProAudio());
        } finally {
            stream.close();
        }
    }

    /**
     * A stream from a camera with both a microphone direction and the app's processor takes
     * both: the direction through its camera's sound settings, and the processor as it starts.
     */
    @Test
    public void aStreamTakesBothTheDirectionAndTheProcessor() {
        Shadows.shadowOf(activity.getApplication()).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        CameraView camera = new CameraView(activity);
        camera.setMicrophoneDirection(CameraView.MICROPHONE_DIRECTION_AWAY_FROM_USER);
        AudioProcessor app = (samples, offset, count) -> { };
        camera.setAudioProcessor(app);
        VideoStream stream = camera.stream(new VideoStream.Params.Builder()
                .setVideoEnabled(false).build());
        try {
            assertSame(app, stream.getAudioProcessor());
            assertEquals(CameraView.MICROPHONE_DIRECTION_AWAY_FROM_USER,
                    stream.getProAudio().getDirection());
            assertTrue(stream.getProAudio().hasDirection());
        } finally {
            stream.close();
        }
    }

    /**
     * The app's processor is set and read back, puts recordings on the path that reads the
     * microphone, which refuses a pause as any processed sound does, and comes after the voice.
     */
    @Test
    public void anAudioProcessorRunsAfterTheVoice() {
        CameraView camera = new CameraView(activity);
        assertNull(camera.getAudioProcessor());
        AudioProcessor app = (samples, offset, count) -> { };
        camera.setAudioProcessor(app);
        assertSame(app, camera.getAudioProcessor());
        assertTrue(camera.getProAudio().needsProcessing());
        assertFalse(camera.isRecordingPauseSupported());

        camera.setVoice(CameraView.VOICE_ROBOT);
        ProAudio.Chain chain = camera.getProAudio().newChain(
                new Handler(Looper.getMainLooper()));
        assertSame(app, chain.getAppProcessor());

        camera.setVoice(CameraView.VOICE_NONE);
        camera.setAudioProcessor(null);
        assertNull(camera.getAudioProcessor());
        assertFalse(camera.getProAudio().needsProcessing());
        assertTrue(camera.isRecordingPauseSupported());
    }

    /**
     * A stream takes the processor its camera is set to as it starts, as a recording does; one
     * already running keeps what it started with.
     */
    @Test
    public void aStreamTakesItsCamerasProcessorAsItStarts() {
        Shadows.shadowOf(activity.getApplication()).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        CameraView camera = new CameraView(activity);
        VideoStream.Params audioOnly = new VideoStream.Params.Builder()
                .setVideoEnabled(false).build();
        AudioProcessor app = (samples, offset, count) -> { };
        camera.setAudioProcessor(app);

        VideoStream processed = camera.stream(audioOnly);
        camera.setAudioProcessor(null);
        VideoStream plain = camera.stream(audioOnly);
        try {
            assertSame(app, processed.getAudioProcessor());
            assertNull(plain.getAudioProcessor());
        } finally {
            processed.close();
            plain.close();
        }
    }

    private static AudioDeviceInfo input(int type) {
        return AudioDeviceInfoBuilder.newBuilder().setType(type).build();
    }
}
