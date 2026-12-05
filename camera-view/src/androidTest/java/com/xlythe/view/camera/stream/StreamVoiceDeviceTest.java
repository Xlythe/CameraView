package com.xlythe.view.camera.stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.os.Build;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.xlythe.view.camera.VideoStream;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A stream's voice through this device's real codecs: a known signal stands in for the
 * microphone, each voice is streamed through the recorder, the wire format and the player, and
 * what would have played is compared with the signal put through the same voice here. It also
 * has to match that better than the signal as it was, or the voice never reached the wire. A
 * pitch is checked the same way, alone and ahead of a voice.
 *
 * <p>The played sound is kept in the test app's files, beside the signal, for spectrograms.</p>
 */
@RunWith(AndroidJUnit4.class)
public class StreamVoiceDeviceTest {
    private static final String TAG = "StreamVoiceDeviceTest";

    /** Wideband speech, the stream default. */
    private static final int SAMPLE_RATE = 16000;

    /** How much signal is streamed. */
    private static final double SECONDS = 4;

    /** The longest codec delay looked for, plus slack for the player's start. */
    private static final int MAX_LAG_SAMPLES = SAMPLE_RATE / 2;

    /** Two seconds of signal are compared. */
    private static final int WINDOW = 2 * SAMPLE_RATE;

    @Test
    public void aRobotIsSentUncompressed() throws Exception {
        assertVoiceArrives(VideoStream.VOICE_ROBOT, 1f, AudioCodec.PCM, 0.99);
    }

    @Test
    public void aPitchIsSentUncompressed() throws Exception {
        assertVoiceArrives(VideoStream.VOICE_NONE, 1.5f, AudioCodec.PCM, 0.99);
    }

    @Test
    public void eachPitchIsSentAsAac() throws Exception {
        for (float pitch : new float[] {VideoStream.MIN_PITCH, 0.8f, 1.5f, VideoStream.MAX_PITCH}) {
            assertVoiceArrives(VideoStream.VOICE_NONE, pitch, AudioCodec.AAC, 0.9);
        }
    }

    @Test
    public void aPitchGoesAheadOfAVoiceAsAac() throws Exception {
        assertVoiceArrives(VideoStream.VOICE_ECHO, 2f, AudioCodec.AAC, 0.9);
    }

    @Test
    public void eachVoiceIsSentAsAac() throws Exception {
        for (int voice : new int[] {VideoStream.VOICE_ROBOT, VideoStream.VOICE_ECHO,
                VideoStream.VOICE_PHONE}) {
            assertVoiceArrives(voice, 1f, AudioCodec.AAC, 0.9);
        }
    }

    @Test
    public void eachVoiceIsSentAsOpus() throws Exception {
        assumeTrue("Opus is encoded from API 29", Build.VERSION.SDK_INT >= 29);
        for (int voice : new int[] {VideoStream.VOICE_ROBOT, VideoStream.VOICE_ECHO,
                VideoStream.VOICE_PHONE}) {
            // Opus codes each band's energy rather than its waveform: see StreamAudioDeviceTest.
            assertVoiceArrives(voice, 1f, AudioCodec.OPUS, 0.8);
        }
    }

    /**
     * Streams the signal with a voice and a pitch, through a pipe, to a player on this device,
     * for a receiver that only lists one format, and checks what played is the signal through
     * that pitch and voice and not the signal as it was.
     */
    private static void assertVoiceArrives(int voice, float pitch, int codec, double close)
            throws Exception {
        byte[] capabilities = {'X', 'C', 'A', 'P', 1, 1, (byte) codec};
        byte[] signal = TestSignal.generate(SAMPLE_RATE, SECONDS);
        TestSignal.Source source = new TestSignal.Source(signal, SAMPLE_RATE);
        PipedInputStream pipe = new PipedInputStream(128 * 1024);
        OutputStream out = new PipedOutputStream(pipe);
        AudioRecorder recorder = new AudioRecorder(out, SAMPLE_RATE, 1,
                new AudioRecorder.Options(capabilities, false, false, false, null, voice, pitch),
                (rate, channels, options) -> source);
        TestSignal.Capture capture = new TestSignal.Capture();
        AudioPlayer player = new AudioPlayer(pipe, capture);
        CountDownLatch ended = new CountDownLatch(1);
        player.setStreamEndListener(ended::countDown);
        player.start();
        recorder.start();
        long deadline = System.currentTimeMillis() + (long) (SECONDS * 1000) + 10_000;
        while (!source.finished && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue("the signal was never said", source.finished);
        // The codec's own delay, so the end of the signal is through before the stream closes.
        Thread.sleep(500);
        recorder.stop();
        assertTrue("the player never finished", ended.await(10, TimeUnit.SECONDS));
        assertEquals(codec, player.getCodec());

        byte[] voiced = signal.clone();
        for (VoiceEffects.Effect effect : new VoiceEffects.Effect[] {
                VoiceEffects.pitch(pitch), VoiceEffects.of(voice)}) {
            if (effect != null) {
                effect.prepare(SAMPLE_RATE, 1);
                effect.processPcm16(voiced, 0, voiced.length);
            }
        }
        byte[] played = capture.bytes();
        assertTrue("nothing was played", played.length > 0 && capture.sampleRate > 0);
        double[] output = TestSignal.samples(played, Math.max(1, capture.channelCount));
        TestSignal.Match withVoice = TestSignal.compare(TestSignal.samples(voiced, 1),
                SAMPLE_RATE, output, capture.sampleRate, MAX_LAG_SAMPLES, WINDOW);
        TestSignal.Match asSaid = TestSignal.compare(TestSignal.samples(signal, 1),
                SAMPLE_RATE, output, capture.sampleRate, MAX_LAG_SAMPLES, WINDOW);
        String result = String.format(Locale.US, "sdk=%d voice=%d pitch=%.2f codec=%d: against"
                        + " the voice %s, against the signal as said %s", Build.VERSION.SDK_INT,
                voice, pitch, codec, withVoice, asSaid);
        Log.i(TAG, result);
        String prefix = "sdk" + Build.VERSION.SDK_INT + "-voice" + voice + "-pitch"
                + Math.round(pitch * 100) + "-codec" + codec;
        TestSignal.save(prefix + "-sent-" + SAMPLE_RATE + "hz.pcm", voiced);
        TestSignal.save(prefix + "-played-" + capture.sampleRate + "hz-" + capture.channelCount
                + "ch.pcm", played);
        assertTrue(result, withVoice.correlation > close);
        // A phone line keeps most of a voice, so it is told from the voice as said by less.
        assertTrue(result, asSaid.correlation < withVoice.correlation - 0.02);
    }
}
