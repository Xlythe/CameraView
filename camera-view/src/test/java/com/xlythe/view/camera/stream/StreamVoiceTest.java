package com.xlythe.view.camera.stream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.VideoStream;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A stream's voice, through the recorder: the microphone's sound goes through the effect as it is
 * read, before it is sent or encoded, and with no voice it is sent exactly as it was.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class StreamVoiceTest {
    private static final long TIMEOUT_SECONDS = 10;

    /** Wideband speech, the stream default. */
    private static final int SAMPLE_RATE = 16000;

    /** 20ms of 16kHz mono, a typical AudioRecord chunk. */
    private static final int CHUNK_BYTES = 640;

    /** The options the stream's builder makes carry its voice, and the old ones none. */
    @Test
    public void theOptionsCarryTheVoice() {
        assertEquals(VideoStream.VOICE_NONE,
                new AudioRecorder.Options(null, false, false, false, null).getVoice());
        assertEquals(1f, new AudioRecorder.Options(null, false, false, false, null).getPitch(), 0);
        AudioRecorder.Options asked = new AudioRecorder.Options(null, false, false, false,
                null, VideoStream.VOICE_PHONE, 1.5f);
        assertEquals(VideoStream.VOICE_PHONE, asked.getVoice());
        assertEquals(1.5f, asked.getPitch(), 0);
        assertEquals(VideoStream.VOICE_NONE, AudioRecorder.Options.DEFAULT.getVoice());
        assertEquals(1f, AudioRecorder.Options.DEFAULT.getPitch(), 0);
    }

    /** With a voice, what is sent is the microphone's sound through that voice, read by read. */
    @Test
    public void aRobotVoiceIsSent() throws Exception {
        byte[] spoken = VoiceEffectsTest.tone(1000, SAMPLE_RATE, 1, 0.5);
        byte[] sent = send(spoken, VideoStream.VOICE_ROBOT, 1f);

        byte[] expected = spoken.clone();
        VoiceEffects.Effect robot = new VoiceEffects.Robot();
        robot.prepare(SAMPLE_RATE, 1);
        robot.processPcm16(expected, 0, expected.length);
        assertArrayEquals(expected, sent);
        assertTrue(VoiceEffectsTest.level(sent, 1000, SAMPLE_RATE, 1, 0)
                < VoiceEffectsTest.level(spoken, 1000, SAMPLE_RATE, 1, 0) * 0.02);
    }

    /** Without a voice, the microphone's sound is sent exactly as it was. */
    @Test
    public void noVoiceSendsTheSoundAsItWas() throws Exception {
        byte[] spoken = VoiceEffectsTest.tone(440, SAMPLE_RATE, 1, 0.5);
        assertArrayEquals(spoken, send(spoken, VideoStream.VOICE_NONE, 1f));
    }

    /**
     * With a pitch and a voice, what is sent is the microphone's sound pitched, then through the
     * voice, read by read, as a video export orders them.
     */
    @Test
    public void aPitchedVoiceIsSent() throws Exception {
        byte[] spoken = VoiceEffectsTest.tone(440, SAMPLE_RATE, 1, 0.5);
        byte[] sent = send(spoken, VideoStream.VOICE_PHONE, 2f);

        byte[] expected = spoken.clone();
        VoiceEffects.Effect pitch = VoiceEffects.pitch(2f);
        pitch.prepare(SAMPLE_RATE, 1);
        pitch.processPcm16(expected, 0, expected.length);
        VoiceEffects.Effect phone = new VoiceEffects.Phone();
        phone.prepare(SAMPLE_RATE, 1);
        phone.processPcm16(expected, 0, expected.length);
        assertArrayEquals(expected, sent);
        double before = VoiceEffectsTest.level(spoken, 440, SAMPLE_RATE, 1, SAMPLE_RATE / 10);
        assertTrue(VoiceEffectsTest.level(sent, 880, SAMPLE_RATE, 1, SAMPLE_RATE / 10)
                > before * 0.8);
    }

    /**
     * The voice goes on the source the recorder reads, ahead of the encoder, so a compressed
     * stream carries it too; with no voice, the source is the microphone itself.
     */
    @Test
    public void theVoiceGoesOnTheSourceAheadOfTheEncoder() {
        Signal source = new Signal(new byte[CHUNK_BYTES]);
        assertSame(source, AudioRecorder.VoicedSource.of(source, VideoStream.VOICE_NONE, 1f));
        AudioRecorder.PcmSource voiced =
                AudioRecorder.VoicedSource.of(source, VideoStream.VOICE_ECHO, 1f);
        assertTrue(voiced instanceof AudioRecorder.VoicedSource);
        assertEquals(SAMPLE_RATE, voiced.getSampleRate());
        assertEquals(1, voiced.getChannelCount());
        assertEquals(CHUNK_BYTES, voiced.getBufferSize());
        voiced.close();
        assertEquals(0, source.closed.getCount());
        assertEquals(null, AudioRecorder.VoicedSource.of(null, VideoStream.VOICE_ECHO, 1.5f));
    }

    /** The pitch goes ahead of the voice, and either goes on alone. */
    @Test
    public void thePitchGoesAheadOfTheVoice() {
        Signal source = new Signal(new byte[CHUNK_BYTES]);
        VoiceEffects.Effect[] both = ((AudioRecorder.VoicedSource) AudioRecorder.VoicedSource.of(
                source, VideoStream.VOICE_ROBOT, 0.75f)).getEffects();
        assertEquals(2, both.length);
        assertEquals(0.75f, ((VoiceEffects.Pitch) both[0]).getPitch(), 0);
        assertTrue(both[1] instanceof VoiceEffects.Robot);
        VoiceEffects.Effect[] pitchOnly = ((AudioRecorder.VoicedSource)
                AudioRecorder.VoicedSource.of(source, VideoStream.VOICE_NONE, 2f)).getEffects();
        assertEquals(1, pitchOnly.length);
        assertTrue(pitchOnly[0] instanceof VoiceEffects.Pitch);
    }

    /**
     * Records a signal as the microphone's to a lossless sink, as a receiver that never said what
     * it plays is sent it: the version 1 header, then PCM. Returns the PCM.
     */
    private static byte[] send(byte[] spoken, int voice, float pitch) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Signal source = new Signal(spoken);
        AtomicReference<AudioRecorder.Options> asked = new AtomicReference<>();
        AudioRecorder recorder = new AudioRecorder(out, SAMPLE_RATE, 1,
                new AudioRecorder.Options(null, false, false, false, null, voice, pitch),
                (rate, channels, options) -> {
                    asked.set(options);
                    return source;
                });
        recorder.start();
        assertTrue("the source was never drained",
                source.drained.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        recorder.stop();
        assertTrue("the microphone has to be released",
                source.closed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(voice, asked.get().getVoice());
        assertEquals(pitch, asked.get().getPitch(), 0);
        byte[] stream = out.toByteArray();
        return Arrays.copyOfRange(stream, AudioStreamHeader.LENGTH, stream.length);
    }

    /** A microphone that says a fixed signal in chunks, then nothing. */
    private static final class Signal implements AudioRecorder.PcmSource {
        final byte[] signal;
        final CountDownLatch drained = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        int offset;

        Signal(byte[] signal) {
            this.signal = signal;
        }

        @Override
        public int getSampleRate() {
            return SAMPLE_RATE;
        }

        @Override
        public int getChannelCount() {
            return 1;
        }

        @Override
        public int getBufferSize() {
            return CHUNK_BYTES;
        }

        @Override
        public int read(@NonNull byte[] buffer, int off, int length) {
            if (offset >= signal.length) {
                drained.countDown();
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return 0;
            }
            int count = Math.min(Math.min(length, CHUNK_BYTES), signal.length - offset);
            System.arraycopy(signal, offset, buffer, off, count);
            offset += count;
            return count;
        }

        @Override
        public void close() {
            closed.countDown();
        }
    }
}
