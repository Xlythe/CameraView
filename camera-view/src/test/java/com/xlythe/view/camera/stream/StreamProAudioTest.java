package com.xlythe.view.camera.stream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.PcmProcessor;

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
 * A stream's pro audio, through the recorder: the input and direction go to the microphone as
 * it opens, and the sound goes through the app's gain, mute and the rest after the voice, read by
 * read, so a change reaches what is sent at once.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class StreamProAudioTest {
    private static final long TIMEOUT_SECONDS = 10;

    /** Wideband speech, the stream default. */
    private static final int SAMPLE_RATE = 16000;

    /** 20ms of 16kHz mono, a typical AudioRecord chunk. */
    private static final int CHUNK_BYTES = 640;

    /** The options carry the sound the camera is set to give, and the older ones none. */
    @Test
    public void theOptionsCarryTheSound() {
        AudioRecorder.Options plain = new AudioRecorder.Options(null, false, false, false, null,
                CameraView.VOICE_NONE, 1f);
        assertNull(plain.getInput());
        assertEquals(CameraView.MICROPHONE_DIRECTION_CAMERA, plain.getMicrophoneDirection());
        assertNull(plain.getProcessor());
        assertNull(AudioRecorder.Options.DEFAULT.getProcessor());

        Object input = new Object();
        PcmProcessor processor = new Halving();
        AudioRecorder.Options asked = new AudioRecorder.Options(null, false, false, false, null,
                CameraView.VOICE_NONE, 1f, input, CameraView.MICROPHONE_DIRECTION_TOWARDS_USER,
                processor);
        assertSame(input, asked.getInput());
        assertEquals(CameraView.MICROPHONE_DIRECTION_TOWARDS_USER,
                asked.getMicrophoneDirection());
        assertSame(processor, asked.getProcessor());
    }

    /**
     * The processor goes on the source after the voice, so a compressed stream carries it too;
     * alone, it still takes the source off the microphone, and with neither the source is the
     * microphone itself.
     */
    @Test
    public void theProcessorGoesOnTheSourceAfterTheVoice() {
        Signal source = new Signal(new byte[CHUNK_BYTES]);
        assertSame(source, AudioRecorder.VoicedSource.of(source, CameraView.VOICE_NONE, 1f, null));
        Halving processor = new Halving();
        AudioRecorder.VoicedSource alone = (AudioRecorder.VoicedSource)
                AudioRecorder.VoicedSource.of(source, CameraView.VOICE_NONE, 1f, processor);
        assertSame(processor, alone.getProcessor());
        assertEquals(0, alone.getEffects().length);
        assertEquals("configured for the source", SAMPLE_RATE + "x1", processor.configured);
        AudioRecorder.VoicedSource both = (AudioRecorder.VoicedSource)
                AudioRecorder.VoicedSource.of(source, CameraView.VOICE_ECHO, 1f, processor);
        assertEquals(1, both.getEffects().length);
        assertSame(processor, both.getProcessor());
    }

    /** What is sent is the microphone's sound through the voice, then the processor. */
    @Test
    public void theSoundSentIsVoicedThenProcessed() throws Exception {
        byte[] spoken = VoiceEffectsTest.tone(1000, SAMPLE_RATE, 1, 0.5);
        byte[] sent = send(spoken, CameraView.VOICE_ROBOT, new Halving());

        byte[] expected = spoken.clone();
        VoiceEffects.Effect robot = new VoiceEffects.Robot();
        robot.prepare(SAMPLE_RATE, 1);
        robot.processPcm16(expected, 0, expected.length);
        for (int i = 0; i < expected.length; i += 2) {
            short value = (short) (((expected[i] & 0xFF) | (expected[i + 1] << 8)) / 2);
            expected[i] = (byte) value;
            expected[i + 1] = (byte) (value >> 8);
        }
        assertArrayEquals(expected, sent);
    }

    /**
     * A processor that is told to mute partway through a stream silences what follows at once,
     * as the app's mute reaches a running stream, and leaves what went before as it was.
     */
    @Test
    public void aMuteReachesARunningStreamAtOnce() throws Exception {
        byte[] spoken = VoiceEffectsTest.tone(440, SAMPLE_RATE, 1, 0.5);
        Muting processor = new Muting(spoken.length / 2 / 2);
        byte[] sent = send(spoken, CameraView.VOICE_NONE, processor);

        int half = spoken.length / 2;
        assertArrayEquals("before the mute, as it was", Arrays.copyOfRange(spoken, 0, half),
                Arrays.copyOfRange(sent, 0, half));
        for (int i = half; i < sent.length; i++) {
            assertEquals("silent after it, at byte " + i, 0, sent[i]);
        }
    }

    /**
     * Records a signal as the microphone's to a lossless sink and returns the PCM sent, checking
     * the options reached the microphone as it opened.
     */
    private static byte[] send(byte[] spoken, int voice, @NonNull PcmProcessor processor)
            throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Signal source = new Signal(spoken);
        AtomicReference<AudioRecorder.Options> asked = new AtomicReference<>();
        AudioRecorder recorder = new AudioRecorder(out, SAMPLE_RATE, 1,
                new AudioRecorder.Options(null, false, false, false, null, voice, 1f, null,
                        CameraView.MICROPHONE_DIRECTION_AWAY_FROM_USER, processor),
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
        assertEquals(CameraView.MICROPHONE_DIRECTION_AWAY_FROM_USER,
                asked.get().getMicrophoneDirection());
        byte[] stream = out.toByteArray();
        return Arrays.copyOfRange(stream, AudioStreamHeader.LENGTH, stream.length);
    }

    /** Halves every sample, and notes what it was configured for. */
    private static final class Halving implements PcmProcessor {
        /** The rate and channels it was configured for, or null. */
        volatile String configured;

        @Override
        public void configure(int sampleRate, int channelCount) {
            configured = sampleRate + "x" + channelCount;
        }

        @Override
        public void process(@NonNull short[] samples, int offset, int count) {
            for (int i = offset; i < offset + count; i++) {
                samples[i] /= 2;
            }
        }
    }

    /** Silences every sample from a count on, as a mute set partway through a stream does. */
    private static final class Muting implements PcmProcessor {
        /** The sample the mute starts at. */
        private final long mFrom;
        /** How many samples it has seen. */
        private long mSeen;

        Muting(long from) {
            mFrom = from;
        }

        @Override
        public void configure(int sampleRate, int channelCount) {}

        @Override
        public void process(@NonNull short[] samples, int offset, int count) {
            for (int i = offset; i < offset + count; i++, mSeen++) {
                if (mSeen >= mFrom) {
                    samples[i] = 0;
                }
            }
        }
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
