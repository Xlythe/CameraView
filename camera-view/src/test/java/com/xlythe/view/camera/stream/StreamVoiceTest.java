package com.xlythe.view.camera.stream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A stream's voice and the app's processor, through the recorder: the microphone's sound goes
 * through the voice, then the processor, as it is read, before it is sent or encoded, and with
 * neither it is sent exactly as it was.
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
        assertEquals(CameraView.VOICE_NONE,
                new AudioRecorder.Options(null, false, false, false, null).getVoice());
        assertEquals(1f, new AudioRecorder.Options(null, false, false, false, null).getPitch(), 0);
        AudioRecorder.Options asked = new AudioRecorder.Options(null, false, false, false,
                null, CameraView.VOICE_PHONE, 1.5f);
        assertEquals(CameraView.VOICE_PHONE, asked.getVoice());
        assertEquals(1.5f, asked.getPitch(), 0);
        assertEquals(CameraView.VOICE_NONE, AudioRecorder.Options.DEFAULT.getVoice());
        assertEquals(1f, AudioRecorder.Options.DEFAULT.getPitch(), 0);
        assertNull(asked.getProcessor());
        assertNull(AudioRecorder.Options.DEFAULT.getProcessor());
        AudioProcessor app = (samples, offset, count) -> { };
        assertSame(app, options(CameraView.VOICE_NONE, 1f, app).getProcessor());
    }

    /** With a voice, what is sent is the microphone's sound through that voice, read by read. */
    @Test
    public void aRobotVoiceIsSent() throws Exception {
        byte[] spoken = VoiceEffectsTest.tone(1000, SAMPLE_RATE, 1, 0.5);
        byte[] sent = send(spoken, CameraView.VOICE_ROBOT, 1f);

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
        assertArrayEquals(spoken, send(spoken, CameraView.VOICE_NONE, 1f));
    }

    /**
     * With a pitch and a voice, what is sent is the microphone's sound pitched, then through the
     * voice, read by read, as a video export orders them.
     */
    @Test
    public void aPitchedVoiceIsSent() throws Exception {
        byte[] spoken = VoiceEffectsTest.tone(440, SAMPLE_RATE, 1, 0.5);
        byte[] sent = send(spoken, CameraView.VOICE_PHONE, 2f);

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
        assertSame(source, AudioRecorder.ProcessedSource.of(source,
                options(CameraView.VOICE_NONE, 1f, null)));
        AudioRecorder.PcmSource voiced = AudioRecorder.ProcessedSource.of(source,
                options(CameraView.VOICE_ECHO, 1f, null));
        assertTrue(voiced instanceof AudioRecorder.ProcessedSource);
        assertEquals(SAMPLE_RATE, voiced.getSampleRate());
        assertEquals(1, voiced.getChannelCount());
        assertEquals(CHUNK_BYTES, voiced.getBufferSize());
        voiced.close();
        assertEquals(0, source.closed.getCount());
        assertNull(AudioRecorder.ProcessedSource.of(null,
                options(CameraView.VOICE_ECHO, 1.5f, null)));
    }

    /**
     * The voice, its pitch and all, goes ahead of the app's processor, and either goes on alone;
     * the app's alone also takes the source off the microphone.
     */
    @Test
    public void theVoiceGoesAheadOfTheAppsProcessor() {
        Signal source = new Signal(new byte[CHUNK_BYTES]);
        AudioProcessor app = (samples, offset, count) -> { };
        AudioRecorder.ProcessedSource both = (AudioRecorder.ProcessedSource)
                AudioRecorder.ProcessedSource.of(source,
                        options(CameraView.VOICE_ROBOT, 0.75f, app));
        AudioProcessor[] processors = both.getProcessors();
        both.close();
        assertEquals(2, processors.length);
        assertEquals(CameraView.VOICE_ROBOT, ((RecordingVoice) processors[0]).getVoice());
        assertEquals(0.75f, ((RecordingVoice) processors[0]).getPitch(), 0);
        assertSame(app, ((AppAudioProcessor) processors[1]).getProcessor());

        AudioRecorder.ProcessedSource appOnly = (AudioRecorder.ProcessedSource)
                AudioRecorder.ProcessedSource.of(source, options(CameraView.VOICE_NONE, 1f, app));
        processors = appOnly.getProcessors();
        appOnly.close();
        assertEquals(1, processors.length);
        assertSame(app, ((AppAudioProcessor) processors[0]).getProcessor());
    }

    /**
     * The app's processor changes what is sent, after the voice: started once with the stream's
     * rate and channels before the first buffer, handed every buffer whole, and stopped once
     * after the last, all on the recorder's own thread.
     */
    @Test
    public void theAppsProcessorChangesWhatIsSentAfterTheVoice() throws Exception {
        byte[] spoken = VoiceEffectsTest.tone(1000, SAMPLE_RATE, 1, 0.5);
        Halving app = new Halving();
        byte[] sent = send(spoken, CameraView.VOICE_ROBOT, 1f, app);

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
        assertEquals("[start 16000 1, stop]", app.events.toString());
        assertEquals(spoken.length / 2, app.samples.get());
        assertEquals(1, app.threads.size());
        assertNotSame(Thread.currentThread(), app.threads.iterator().next());
    }

    /**
     * Records a signal as the microphone's to a lossless sink, as a receiver that never said what
     * it plays is sent it: the version 1 header, then PCM. Returns the PCM.
     */
    private static byte[] send(byte[] spoken, int voice, float pitch) throws Exception {
        return send(spoken, voice, pitch, null);
    }

    /** Records a signal as {@link #send(byte[], int, float)} does, through an app's processor. */
    private static byte[] send(byte[] spoken, int voice, float pitch,
            @Nullable AudioProcessor processor) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Signal source = new Signal(spoken);
        AtomicReference<AudioRecorder.Options> asked = new AtomicReference<>();
        AudioRecorder recorder = new AudioRecorder(out, SAMPLE_RATE, 1,
                options(voice, pitch, processor),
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
        assertSame(processor, asked.get().getProcessor());
        byte[] stream = out.toByteArray();
        return Arrays.copyOfRange(stream, AudioStreamHeader.LENGTH, stream.length);
    }

    /** Options with a voice, a pitch and an app's processor, and nothing else asked. */
    private static AudioRecorder.Options options(int voice, float pitch,
            @Nullable AudioProcessor processor) {
        return new AudioRecorder.Options(null, false, false, false, null, voice, pitch, processor);
    }

    /** An app's processor that halves every sample, and notes what it was told and where. */
    private static final class Halving implements AudioProcessor {
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final AtomicLong samples = new AtomicLong();
        final Set<Thread> threads = Collections.synchronizedSet(new HashSet<>());

        @Override
        public void onAudioStarted(int sampleRate, int channelCount) {
            threads.add(Thread.currentThread());
            events.add("start " + sampleRate + " " + channelCount);
        }

        @Override
        public void onProcessAudio(@NonNull short[] samples, int offset, int count) {
            threads.add(Thread.currentThread());
            for (int i = offset; i < offset + count; i++) {
                samples[i] /= 2;
            }
            this.samples.addAndGet(count);
        }

        @Override
        public void onAudioStopped() {
            threads.add(Thread.currentThread());
            events.add("stop");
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
