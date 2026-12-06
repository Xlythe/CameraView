package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.Manifest;
import android.app.Activity;
import android.os.Parcelable;
import android.util.SparseArray;

import com.xlythe.view.camera.stream.VoiceEffects;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

/**
 * A recording's voice: the processor that changes it as the microphone is read, pitch first and
 * then the voice, fresh for each recording; and the CameraView settings that put it on the
 * recording path, refuse what isn't a voice or a pitch, and survive a restore.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class RecordingVoiceTest {
    private static final int RATE = 48_000;

    @Test
    public void theVoiceAsSpokenNeedsNoProcessor() {
        assertNull(RecordingVoice.of(CameraView.VOICE_NONE, 1f));
        assertEquals(CameraView.VOICE_PHONE, RecordingVoice.of(CameraView.VOICE_PHONE, 1f)
                .getVoice());
        assertEquals(0.5f, RecordingVoice.of(CameraView.VOICE_NONE, 0.5f).getPitch(), 0);
    }

    /** The samples go through the pitch, then the voice, exactly as the effects give them. */
    @Test
    public void thePitchThenTheVoiceChangeTheSamples() {
        short[] spoken = tone(440, 2);
        RecordingVoice processor = RecordingVoice.of(CameraView.VOICE_ROBOT, 1.5f);
        processor.onAudioStarted(RATE, 2);
        short[] recorded = spoken.clone();
        for (int offset = 0; offset < recorded.length; offset += 1920) {
            processor.onProcessAudio(recorded, offset, Math.min(1920, recorded.length - offset));
        }

        short[] expected = spoken.clone();
        VoiceEffects.Effect pitch = VoiceEffects.pitch(1.5f);
        pitch.prepare(RATE, 2);
        pitch.processPcm16(expected, 0, expected.length);
        VoiceEffects.Effect robot = VoiceEffects.of(CameraView.VOICE_ROBOT);
        robot.prepare(RATE, 2);
        robot.processPcm16(expected, 0, expected.length);
        assertArrayEquals(expected, recorded);
    }

    /** Each recording configures it afresh, so an echo never carries into the next one. */
    @Test
    public void eachRecordingStartsAfresh() {
        RecordingVoice processor = RecordingVoice.of(CameraView.VOICE_ECHO, 1f);
        short[] first = tone(300, 1);
        processor.onAudioStarted(RATE, 1);
        processor.onProcessAudio(first, 0, first.length);
        short[] second = tone(300, 1);
        processor.onAudioStarted(RATE, 1);
        processor.onProcessAudio(second, 0, second.length);
        assertArrayEquals(first, second);
    }

    /** Samples changed as shorts sound exactly as they do changed as bytes, as a stream has them. */
    @Test
    public void shortsAndBytesAreChangedAlike() {
        short[] samples = tone(500, 1);
        byte[] bytes = new byte[samples.length * 2];
        for (int i = 0; i < samples.length; i++) {
            bytes[2 * i] = (byte) samples[i];
            bytes[2 * i + 1] = (byte) (samples[i] >> 8);
        }
        VoiceEffects.Effect asShorts = VoiceEffects.pitch(0.8f);
        asShorts.prepare(RATE, 1);
        asShorts.processPcm16(samples, 0, samples.length);
        VoiceEffects.Effect asBytes = VoiceEffects.pitch(0.8f);
        asBytes.prepare(RATE, 1);
        asBytes.processPcm16(bytes, 0, bytes.length);
        for (int i = 0; i < samples.length; i++) {
            assertEquals((short) ((bytes[2 * i] & 0xFF) | (bytes[2 * i + 1] << 8)), samples[i]);
        }
    }

    /** A voice or a pitch puts recordings on the path that reads the microphone; neither takes it off. */
    @Test
    public void aVoiceOrAPitchAsksForTheRecordingPath() {
        CameraView camera = new CameraView(Robolectric.buildActivity(Activity.class).setup().get());
        assertEquals(CameraView.VOICE_NONE, camera.getVoice());
        assertEquals(1f, camera.getPitch(), 0);
        assertFalse(camera.getProAudio().needsProcessing());

        camera.setVoice(CameraView.VOICE_ROBOT);
        assertTrue(camera.getProAudio().needsProcessing());
        camera.setPitch(2f);
        assertEquals(CameraView.VOICE_ROBOT, camera.getVoice());
        assertEquals(2f, camera.getPitch(), 0);

        camera.setVoice(CameraView.VOICE_NONE);
        assertTrue("the pitch still asks for it", camera.getProAudio().needsProcessing());
        camera.setPitch(1f);
        assertFalse(camera.getProAudio().needsProcessing());
    }

    @Test
    public void whatIsNoVoiceOrPitchIsRefused() {
        CameraView camera = new CameraView(Robolectric.buildActivity(Activity.class).setup().get());
        for (Runnable refused : new Runnable[] {
                () -> camera.setVoice(9),
                () -> camera.setPitch(2.5f),
                () -> camera.setPitch(Float.NaN)}) {
            try {
                refused.run();
                fail("taken");
            } catch (IllegalArgumentException expected) {
                // Neither a voice nor a pitch an octave either way.
            }
        }
        assertFalse(camera.getProAudio().needsProcessing());
    }

    /**
     * A stream takes the voice and pitch its camera is set to as it starts, as a recording does:
     * they're set once, for the one microphone. A stream already running keeps what it started
     * with.
     */
    @Test
    public void aStreamTakesItsCamerasVoiceAsItStarts() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        Shadows.shadowOf(activity.getApplication()).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        CameraView camera = new CameraView(activity);
        VideoStream.Params audioOnly = new VideoStream.Params.Builder()
                .setVideoEnabled(false).build();
        camera.setVoice(CameraView.VOICE_ROBOT);
        camera.setPitch(1.5f);

        VideoStream robot = camera.stream(audioOnly);
        camera.setVoice(CameraView.VOICE_NONE);
        camera.setPitch(1f);
        VideoStream plain = camera.stream(audioOnly);
        try {
            assertEquals(CameraView.VOICE_ROBOT, robot.getVoice());
            assertEquals(1.5f, robot.getPitch(), 0);
            assertEquals(CameraView.VOICE_NONE, plain.getVoice());
            assertEquals(1f, plain.getPitch(), 0);
        } finally {
            robot.close();
            plain.close();
        }
    }

    @Test
    public void theVoiceSurvivesARestore() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        CameraView camera = new CameraView(activity);
        camera.setId(42);
        camera.setVoice(CameraView.VOICE_PHONE);
        camera.setPitch(0.75f);
        SparseArray<Parcelable> state = new SparseArray<>();
        camera.saveHierarchyState(state);

        CameraView restored = new CameraView(activity);
        restored.setId(42);
        restored.restoreHierarchyState(state);

        assertEquals(CameraView.VOICE_PHONE, restored.getVoice());
        assertEquals(0.75f, restored.getPitch(), 0);
        assertTrue(restored.getProAudio().needsProcessing());
    }

    /** A second of a tone at half scale, in each of some channels. */
    private static short[] tone(double frequency, int channels) {
        short[] samples = new short[RATE * channels];
        for (int frame = 0; frame < RATE; frame++) {
            short value = (short) Math.round(0.5 * 32767
                    * Math.sin(2 * Math.PI * frequency * frame / RATE));
            for (int channel = 0; channel < channels; channel++) {
                samples[frame * channels + channel] = value;
            }
        }
        return samples;
    }
}
