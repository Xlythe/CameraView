package com.xlythe.view.camera.stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.PcmProcessor;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A stream's mute through this device's real codecs, set while the stream runs: a known signal
 * stands in for the microphone, the stream is muted two seconds in, as the app's mute reaches a
 * running stream, and what the player played is loud before and silent after, without the
 * stream stopping or starting over.
 */
@RunWith(AndroidJUnit4.class)
public class StreamProAudioDeviceTest {
    private static final String TAG = "StreamProAudio";

    /** Wideband speech, the stream default. */
    private static final int SAMPLE_RATE = 16000;

    /** How much signal is streamed. */
    private static final double SECONDS = 4;

    /** When the stream is muted, in milliseconds after its first sound. */
    private static final long MUTE_AFTER_MILLIS = 2_000;

    @Test
    public void aRunningStreamIsMutedAsAac() throws Exception {
        assertMutedWhileRunning(AudioCodec.AAC);
    }

    @Test
    public void aRunningStreamIsMutedUncompressed() throws Exception {
        assertMutedWhileRunning(AudioCodec.PCM);
    }

    /**
     * Streams the signal through a processor that mutes it partway, as the camera's mute does,
     * and checks the played sound's level either side of the mute.
     */
    private static void assertMutedWhileRunning(int codec) throws Exception {
        byte[] capabilities = {'X', 'C', 'A', 'P', 1, 1, (byte) codec};
        byte[] signal = TestSignal.generate(SAMPLE_RATE, SECONDS);
        TestSignal.Source source = new TestSignal.Source(signal, SAMPLE_RATE);
        PipedInputStream pipe = new PipedInputStream(128 * 1024);
        OutputStream out = new PipedOutputStream(pipe);
        Mute mute = new Mute();
        AudioRecorder recorder = new AudioRecorder(out, SAMPLE_RATE, 1,
                new AudioRecorder.Options(capabilities, false, false, false, null,
                        CameraView.VOICE_NONE, 1f, null, CameraView.MICROPHONE_DIRECTION_CAMERA,
                        mute),
                (rate, channels, options) -> source);
        TestSignal.Capture capture = new TestSignal.Capture();
        AudioPlayer player = new AudioPlayer(pipe, capture);
        CountDownLatch ended = new CountDownLatch(1);
        player.setStreamEndListener(ended::countDown);
        player.start();
        recorder.start();
        Thread.sleep(MUTE_AFTER_MILLIS);
        mute.muted = true;
        long deadline = System.currentTimeMillis() + (long) (SECONDS * 1000) + 10_000;
        while (!source.finished && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue("the signal was never said", source.finished);
        Thread.sleep(500);
        assertTrue("the stream ran on through the mute", recorder.isRecording());
        recorder.stop();
        assertTrue("the player never finished", ended.await(10, TimeUnit.SECONDS));
        assertEquals(codec, player.getCodec());

        double[] played = TestSignal.samples(capture.bytes(), Math.max(1, capture.channelCount));
        int rate = capture.sampleRate;
        assertTrue("nothing was played", played.length > 0 && rate > 0);
        // Half a second either side of the mute is left out for the codec's delay and the time
        // the flag took to be read.
        double before = rms(played, rate / 2, (int) (rate * (MUTE_AFTER_MILLIS - 500) / 1000));
        double after = rms(played, (int) (rate * (MUTE_AFTER_MILLIS + 500) / 1000),
                (int) (rate * (SECONDS - 0.5)));
        String result = String.format(Locale.US, "sdk=%d codec=%d: %.1f RMS before the mute,"
                + " %.1f after, of %d samples at %d Hz", Build.VERSION.SDK_INT, codec, before,
                after, played.length, rate);
        Log.i(TAG, result);
        assertTrue(result, before > 1000);
        assertTrue(result, after < before / 100);
    }

    /** The RMS of samples from one index to another, clipped to what there is. */
    private static double rms(@NonNull double[] samples, int from, int to) {
        to = Math.min(to, samples.length);
        double squares = 0;
        for (int i = from; i < to; i++) {
            squares += samples[i] * samples[i];
        }
        return to <= from ? 0 : Math.sqrt(squares / (to - from));
    }

    /** Silences the sound while muted, read as each buffer is processed, as the camera's does. */
    private static final class Mute implements PcmProcessor {
        /** Whether the sound is silenced. */
        volatile boolean muted;

        @Override
        public void configure(int sampleRate, int channelCount) {}

        @Override
        public void process(@NonNull short[] samples, int offset, int count) {
            if (muted) {
                for (int i = offset; i < offset + count; i++) {
                    samples[i] = 0;
                }
            }
        }
    }
}
