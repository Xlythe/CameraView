package com.xlythe.view.camera.stream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.AppAudioProcessor;
import com.xlythe.view.camera.AudioProcessor;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.RecordingVoice;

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
 * it opens, and the sound goes through the app's gain, mute and the rest after the voice and the
 * app's processor, read by read, so a change reaches what is sent at once.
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
        assertNull(plain.getProAudio());
        assertNull(AudioRecorder.Options.DEFAULT.getProAudio());

        Object input = new Object();
        AudioProcessor app = new Halving();
        AudioProcessor proAudio = new Halving();
        AudioRecorder.Options asked = new AudioRecorder.Options(null, false, false, false, null,
                CameraView.VOICE_NONE, 1f, input, CameraView.MICROPHONE_DIRECTION_TOWARDS_USER,
                app, proAudio);
        assertSame(input, asked.getInput());
        assertEquals(CameraView.MICROPHONE_DIRECTION_TOWARDS_USER,
                asked.getMicrophoneDirection());
        assertSame(app, asked.getProcessor());
        assertSame(proAudio, asked.getProAudio());
    }

    /**
     * The gain, mute and the rest go on the source after the voice and the app's processor, so a
     * compressed stream carries them too; alone, they still take the source off the microphone,
     * and with nothing at all the source is the microphone itself.
     */
    @Test
    public void theProAudioGoesOnTheSourceAfterTheVoiceAndTheApp() {
        Signal source = new Signal(new byte[CHUNK_BYTES]);
        assertSame(source, AudioRecorder.ProcessedSource.of(source,
                options(CameraView.VOICE_NONE, null, null)));
        Halving proAudio = new Halving();
        AudioRecorder.ProcessedSource alone = (AudioRecorder.ProcessedSource)
                AudioRecorder.ProcessedSource.of(source,
                        options(CameraView.VOICE_NONE, null, proAudio));
        AudioProcessor[] processors = alone.getProcessors();
        alone.close();
        assertEquals(1, processors.length);
        assertSame(proAudio, processors[0]);
        assertEquals("started for the source", SAMPLE_RATE + "x1", proAudio.started);

        Halving app = new Halving();
        AudioRecorder.ProcessedSource all = (AudioRecorder.ProcessedSource)
                AudioRecorder.ProcessedSource.of(source,
                        options(CameraView.VOICE_ECHO, app, proAudio));
        processors = all.getProcessors();
        all.close();
        assertEquals(3, processors.length);
        assertTrue(processors[0] instanceof RecordingVoice);
        assertSame(app, ((AppAudioProcessor) processors[1]).getProcessor());
        assertSame(proAudio, processors[2]);
    }

    /** What is sent is the microphone's sound through the voice, then the gain and the rest. */
    @Test
    public void theSoundSentIsVoicedThenProcessed() throws Exception {
        byte[] spoken = VoiceEffectsTest.tone(1000, SAMPLE_RATE, 1, 0.5);
        byte[] sent = send(spoken, CameraView.VOICE_ROBOT, null, new Halving());

        byte[] expected = spoken.clone();
        VoiceEffects.Effect robot = new VoiceEffects.Robot();
        robot.prepare(SAMPLE_RATE, 1);
        robot.processPcm16(expected, 0, expected.length);
        halve(expected);
        assertArrayEquals(expected, sent);
    }

    /**
     * A stream with both a microphone direction and the app's audio processor has both: the
     * direction reaches the microphone as it opens, and the sound goes through the app's
     * processor and then the stream's mute, in that order.
     */
    @Test
    public void aStreamWithADirectionAndAnAudioProcessorHasBoth() throws Exception {
        byte[] spoken = VoiceEffectsTest.tone(440, SAMPLE_RATE, 1, 0.5);
        Halving app = new Halving();
        Muting mute = new Muting(spoken.length / 2 / 2);
        byte[] sent = send(spoken, CameraView.VOICE_NONE, app, mute);

        assertEquals("the app's processor started for the stream", SAMPLE_RATE + "x1",
                app.started);
        byte[] expected = spoken.clone();
        halve(expected);
        int half = spoken.length / 2;
        assertArrayEquals("halved by the app before the mute",
                Arrays.copyOfRange(expected, 0, half), Arrays.copyOfRange(sent, 0, half));
        for (int i = half; i < sent.length; i++) {
            assertEquals("silent after it, at byte " + i, 0, sent[i]);
        }
    }

    /**
     * A processor that is told to mute partway through a stream silences what follows at once,
     * as the app's mute reaches a running stream, and leaves what went before as it was.
     */
    @Test
    public void aMuteReachesARunningStreamAtOnce() throws Exception {
        byte[] spoken = VoiceEffectsTest.tone(440, SAMPLE_RATE, 1, 0.5);
        Muting processor = new Muting(spoken.length / 2 / 2);
        byte[] sent = send(spoken, CameraView.VOICE_NONE, null, processor);

        int half = spoken.length / 2;
        assertArrayEquals("before the mute, as it was", Arrays.copyOfRange(spoken, 0, half),
                Arrays.copyOfRange(sent, 0, half));
        for (int i = half; i < sent.length; i++) {
            assertEquals("silent after it, at byte " + i, 0, sent[i]);
        }
    }

    /** Options with a voice, the app's processor and the stream's gain and the rest. */
    private static AudioRecorder.Options options(int voice, @Nullable AudioProcessor app,
            @Nullable AudioProcessor proAudio) {
        return new AudioRecorder.Options(null, false, false, false, null, voice, 1f, null,
                CameraView.MICROPHONE_DIRECTION_CAMERA, app, proAudio);
    }

    /** Halves 16-bit little-endian PCM in place, as {@link Halving} does. */
    private static void halve(byte[] pcm) {
        for (int i = 0; i < pcm.length; i += 2) {
            short value = (short) (((pcm[i] & 0xFF) | (pcm[i + 1] << 8)) / 2);
            pcm[i] = (byte) value;
            pcm[i + 1] = (byte) (value >> 8);
        }
    }

    /**
     * Records a signal as the microphone's to a lossless sink, pointed away from the user, and
     * returns the PCM sent, checking the direction reached the microphone as it opened.
     */
    private static byte[] send(byte[] spoken, int voice, @Nullable AudioProcessor app,
            @NonNull AudioProcessor proAudio) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Signal source = new Signal(spoken);
        AtomicReference<AudioRecorder.Options> asked = new AtomicReference<>();
        AudioRecorder recorder = new AudioRecorder(out, SAMPLE_RATE, 1,
                new AudioRecorder.Options(null, false, false, false, null, voice, 1f, null,
                        CameraView.MICROPHONE_DIRECTION_AWAY_FROM_USER, app, proAudio),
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

    /** Halves every sample, and notes what it was started for. */
    private static final class Halving implements AudioProcessor {
        /** The rate and channels it was started for, or null. */
        volatile String started;

        @Override
        public void onAudioStarted(int sampleRate, int channelCount) {
            started = sampleRate + "x" + channelCount;
        }

        @Override
        public void onProcessAudio(@NonNull short[] samples, int offset, int count) {
            for (int i = offset; i < offset + count; i++) {
                samples[i] /= 2;
            }
        }
    }

    /** Silences every sample from a count on, as a mute set partway through a stream does. */
    private static final class Muting implements AudioProcessor {
        /** The sample the mute starts at. */
        private final long mFrom;
        /** How many samples it has seen. */
        private long mSeen;

        Muting(long from) {
            mFrom = from;
        }

        @Override
        public void onProcessAudio(@NonNull short[] samples, int offset, int count) {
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
