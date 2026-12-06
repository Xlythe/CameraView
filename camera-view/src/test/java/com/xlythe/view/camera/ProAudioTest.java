package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The processors a recording's sound goes through when the app asks for more than the camera
 * does: gain, mute, wind reduction and the level meter, measured on synthetic tones.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class ProAudioTest {
    private static final int RATE = 48_000;

    /** Nothing asked for leaves every recorder recording its sound as it always has. */
    @Test
    public void nothingAskedNeedsNoProcessing() {
        ProAudio audio = new ProAudio();
        assertFalse(audio.needsProcessing());
        audio.setGainDb(0f);
        audio.setMuted(false);
        audio.setWindReductionEnabled(false);
        assertFalse(audio.needsProcessing());
        assertFalse(audio.hasInput());

        audio.setGainDb(-6f);
        assertTrue(audio.needsProcessing());
        audio.setGainDb(0f);
        audio.setMuted(true);
        assertTrue(audio.needsProcessing());
        audio.setMuted(false);
        audio.setWindReductionEnabled(true);
        assertTrue(audio.needsProcessing());
        audio.setWindReductionEnabled(false);
        audio.setLevelListener((peak, rms) -> { });
        assertTrue(audio.needsProcessing());
        audio.setLevelListener(null);
        AudioProcessor voice = new Silence();
        audio.addProcessor(voice);
        assertTrue("a processor of the library's own needs the path too", audio.needsProcessing());
        audio.removeProcessor(voice);
        assertFalse(audio.needsProcessing());
    }

    /** The gain is held to its range, and NaN is no gain. */
    @Test
    public void theGainIsHeldToItsRange() {
        ProAudio audio = new ProAudio();
        audio.setGainDb(100f);
        assertEquals(ProAudio.MAX_GAIN_DB, audio.getGainDb(), 0f);
        audio.setGainDb(-100f);
        assertEquals(ProAudio.MIN_GAIN_DB, audio.getGainDb(), 0f);
        audio.setGainDb(Float.NaN);
        assertEquals(0f, audio.getGainDb(), 0f);
    }

    /** -6 dB halves a tone, and +6 dB doubles it, clipping what passes full scale. */
    @Test
    public void gainScalesAndClips() {
        ProAudio audio = new ProAudio();
        audio.setGainDb(-6.0206f);
        short[] samples = {10000, -10000, 32767, 0};
        process(audio, samples, 1);
        assertEquals(5000, samples[0], 1);
        assertEquals(-5000, samples[1], 1);
        assertEquals(16384, samples[2], 1);
        assertEquals(0, samples[3]);

        audio.setGainDb(6.0206f);
        short[] loud = {20000, -20000, 1000};
        process(audio, loud, 1);
        assertEquals(Short.MAX_VALUE, loud[0]);
        assertEquals(Short.MIN_VALUE, loud[1]);
        assertEquals(2000, loud[2], 1);
    }

    /** Mute silences every sample, whatever the gain. */
    @Test
    public void muteSilences() {
        ProAudio audio = new ProAudio();
        audio.setGainDb(12f);
        audio.setMuted(true);
        short[] samples = sine(1000, 0.5, RATE / 10, 2);
        process(audio, samples, 2);
        for (short sample : samples) {
            assertEquals(0, sample);
        }
    }

    /**
     * A full-scale sine reads 0 dBFS peak and -3 dBFS RMS; at -6 dB, -6 and -9; muted, negative
     * infinity. Twenty readings a second.
     */
    @Test
    public void theMeterReadsPeakAndRms() {
        ProAudio audio = new ProAudio();
        List<float[]> readings = new ArrayList<>();
        audio.setLevelListener((peak, rms) -> readings.add(new float[] {peak, rms}));
        ProAudio.Chain chain = audio.newChain(new Handler(Looper.getMainLooper()));
        chain.onAudioStarted(RATE, 2);

        short[] second = sine(1000, 1.0, RATE, 2);
        chain.onProcessAudio(second, 0, second.length);
        ShadowLooper.idleMainLooper();
        assertEquals(1000 / ProAudio.LEVEL_WINDOW_MILLIS, readings.size());
        for (float[] reading : readings) {
            assertEquals(0f, reading[0], 0.01f);
            assertEquals(-3.01f, reading[1], 0.05f);
        }

        readings.clear();
        audio.setGainDb(-6f);
        second = sine(1000, 1.0, RATE, 2);
        chain.onProcessAudio(second, 0, second.length);
        ShadowLooper.idleMainLooper();
        assertEquals(20, readings.size());
        assertEquals(-6f, readings.get(5)[0], 0.05f);
        assertEquals(-9.01f, readings.get(5)[1], 0.05f);

        readings.clear();
        audio.setMuted(true);
        second = sine(1000, 1.0, RATE / 10, 2);
        chain.onProcessAudio(second, 0, second.length);
        ShadowLooper.idleMainLooper();
        assertEquals(2, readings.size());
        assertEquals(Float.NEGATIVE_INFINITY, readings.get(0)[0], 0f);
        assertEquals(Float.NEGATIVE_INFINITY, readings.get(0)[1], 0f);
    }

    /** Wind reduction cuts a 30 Hz rumble by 30 dB or more and leaves 1 kHz as it was. */
    @Test
    public void windReductionCutsTheRumbleOnly() {
        ProAudio audio = new ProAudio();
        audio.setWindReductionEnabled(true);

        short[] rumble = sine(30, 0.5, RATE, 1);
        process(audio, rumble, 1);
        double rumbleRms = rms(rumble, RATE / 2, rumble.length);
        double rumbleBefore = 0.5 * 32767 / Math.sqrt(2);
        assertTrue("30 Hz down " + 20 * Math.log10(rumbleRms / rumbleBefore) + " dB",
                20 * Math.log10(rumbleRms / rumbleBefore) < -30);

        ProAudio fresh = new ProAudio();
        fresh.setWindReductionEnabled(true);
        short[] voice = sine(1000, 0.5, RATE, 1);
        process(fresh, voice, 1);
        double voiceRms = rms(voice, RATE / 2, voice.length);
        assertEquals("1 kHz untouched", 0, 20 * Math.log10(voiceRms / rumbleBefore), 0.2);

        ProAudio off = new ProAudio();
        short[] untouched = sine(30, 0.5, RATE, 1);
        short[] copy = untouched.clone();
        process(off, untouched, 1);
        for (int i = 0; i < copy.length; i++) {
            assertEquals(copy[i], untouched[i]);
        }
    }

    /** The library's own processors run first, so the gain and the meter see what they made. */
    @Test
    public void extraProcessorsRunFirst() {
        ProAudio audio = new ProAudio();
        audio.addProcessor(new AudioProcessor() {
            @Override
            public void onAudioStarted(int sampleRate, int channelCount) {}

            @Override
            public void onProcessAudio(@NonNull short[] samples, int offset, int count) {
                for (int i = offset; i < offset + count; i++) {
                    samples[i] = 1000;
                }
            }
        });
        audio.setGainDb(6.0206f);
        short[] samples = new short[8];
        process(audio, samples, 2);
        assertEquals(2000, samples[0], 1);
    }

    /** A direction is asked of the platform only from Android 10, which can point one. */
    @Test
    public void aDirectionIsAskedFromAndroid10() {
        ProAudio audio = new ProAudio();
        assertEquals(CameraView.MICROPHONE_DIRECTION_CAMERA, audio.getDirection());
        assertFalse(audio.hasDirection());
        audio.setDirection(CameraView.MICROPHONE_DIRECTION_AWAY_FROM_USER);
        assertTrue(audio.hasDirection());
        assertFalse("a direction alone needs no processing", audio.needsProcessing());
    }

    @Test
    @Config(sdk = 28)
    public void belowAndroid10NoDirectionIsAsked() {
        ProAudio audio = new ProAudio();
        audio.setDirection(CameraView.MICROPHONE_DIRECTION_TOWARDS_USER);
        assertFalse(audio.hasDirection());
    }

    /**
     * A stream's chain is a recording's without the library's own processors or the app's, since
     * a stream runs its voice and the app's processor itself: the gain still works on the sound
     * as it comes.
     */
    @Test
    public void aStreamsChainLeavesTheVoiceToTheStream() {
        ProAudio audio = new ProAudio();
        audio.addProcessor((samples, offset, count) -> {
            for (int i = offset; i < offset + count; i++) {
                samples[i] = 1000;
            }
        });
        // Nor the app's, which a stream runs itself, ahead of these.
        audio.setAppProcessor((samples, offset, count) -> {
            for (int i = offset; i < offset + count; i++) {
                samples[i] = 3000;
            }
        });
        audio.setGainDb(6.0206f);
        ProAudio.Chain chain = audio.newStreamChain(new Handler(Looper.getMainLooper()));
        assertNull(chain.getAppProcessor());
        chain.onAudioStarted(RATE, 1);
        short[] samples = {100, -100, 200, -200};
        chain.onProcessAudio(samples, 0, samples.length);
        assertEquals(200, samples[0], 1);
        assertEquals(-400, samples[3], 1);
    }

    /**
     * A running stream hears mute, gain and the level listener as they change, with nothing in
     * use as it started: with nothing set, its sound passes through exactly as it came.
     */
    @Test
    public void aRunningStreamHearsTheSettingsAtOnce() {
        ProAudio audio = new ProAudio();
        ProAudio.Chain chain = audio.newStreamChain(new Handler(Looper.getMainLooper()));
        chain.onAudioStarted(RATE, 1);
        short[] sound = sine(1000, 0.5, RATE / 10, 1);

        short[] untouched = sound.clone();
        chain.onProcessAudio(untouched, 0, untouched.length);
        assertArrayEquals("nothing set leaves it as it came", sound, untouched);

        audio.setMuted(true);
        short[] muted = sound.clone();
        chain.onProcessAudio(muted, 0, muted.length);
        assertEquals(0, rms(muted, 0, muted.length), 0);

        audio.setMuted(false);
        audio.setGainDb(-6.0206f);
        List<float[]> readings = new ArrayList<>();
        audio.setLevelListener((peak, rms) -> readings.add(new float[] {peak, rms}));
        short[] quieter = sound.clone();
        chain.onProcessAudio(quieter, 0, quieter.length);
        ShadowLooper.idleMainLooper();
        assertEquals(rms(sound, 0, sound.length) / 2, rms(quieter, 0, quieter.length), 2);
        assertEquals(2, readings.size());
        assertEquals(-12.04f, readings.get(0)[0], 0.1f);
    }

    /** The app's own processor puts recordings on the path that reads the microphone. */
    @Test
    public void anAppsProcessorAsksForThePath() {
        ProAudio audio = new ProAudio();
        AudioProcessor app = (samples, offset, count) -> { };
        audio.setAppProcessor(app);
        assertSame(app, audio.getAppProcessor());
        assertTrue(audio.needsProcessing());
        audio.setAppProcessor(null);
        assertFalse(audio.needsProcessing());
    }

    /**
     * The app's processor hears the library's, such as the voice, and the gain, mute and level
     * meter hear the app's: a voice's 1000 doubled by the app is 2000, which 6 dB of gain makes
     * 4000, and the meter reads that.
     */
    @Test
    public void theAppsProcessorRunsAfterTheVoiceAndBeforeTheGainAndTheMeter() {
        ProAudio audio = new ProAudio();
        audio.addProcessor((samples, offset, count) -> {
            for (int i = offset; i < offset + count; i++) {
                samples[i] = 1000;
            }
        });
        List<Short> heard = new ArrayList<>();
        audio.setAppProcessor((samples, offset, count) -> {
            heard.add(samples[offset]);
            for (int i = offset; i < offset + count; i++) {
                samples[i] *= 2;
            }
        });
        audio.setGainDb(6.0206f);
        List<float[]> readings = new ArrayList<>();
        audio.setLevelListener((peak, rms) -> readings.add(new float[] {peak, rms}));
        short[] samples = new short[RATE * ProAudio.LEVEL_WINDOW_MILLIS / 1000];
        process(audio, samples, 1);
        ShadowLooper.idleMainLooper();

        assertEquals(Short.valueOf((short) 1000), heard.get(0));
        assertEquals(4000, samples[0], 1);
        assertEquals(1, readings.size());
        assertEquals(ProAudio.dbfs(4000), readings.get(0)[0], 0.01f);

        audio.setMuted(true);
        process(audio, samples, 1);
        assertEquals("the app hears the sound unmuted", Short.valueOf((short) 1000),
                heard.get(1));
        assertEquals(0, samples[0]);
    }

    /**
     * Each recording starts the app's processor before its first buffer and stops it after its
     * last, and takes the processor set as it starts: one set afterwards waits for the next.
     */
    @Test
    public void eachRecordingStartsAndStopsTheAppsProcessor() {
        ProAudio audio = new ProAudio();
        List<String> events = new ArrayList<>();
        AudioProcessor first = noting("first", events);
        audio.setAppProcessor(first);
        ProAudio.Chain recording = audio.newChain(new Handler(Looper.getMainLooper()));
        audio.setAppProcessor(noting("second", events));
        assertSame("the recording keeps the one it started with", first,
                recording.getAppProcessor());

        recording.onAudioStarted(RATE, 2);
        recording.onProcessAudio(new short[4], 0, 4);
        recording.onAudioStopped();
        ProAudio.Chain next = audio.newChain(new Handler(Looper.getMainLooper()));
        next.onAudioStarted(44_100, 1);
        next.onAudioStopped();
        audio.setAppProcessor(null);
        assertNull(audio.newChain(new Handler(Looper.getMainLooper())).getAppProcessor());

        assertEquals(Arrays.asList("first start " + RATE + " 2", "first 4",
                "first stop", "second start 44100 1", "second stop"), events);
    }

    /** A processor that notes what it was told, under a name. */
    private static AudioProcessor noting(@NonNull String name, @NonNull List<String> events) {
        return new AudioProcessor() {
            @Override
            public void onAudioStarted(int sampleRate, int channelCount) {
                events.add(name + " start " + sampleRate + " " + channelCount);
            }

            @Override
            public void onProcessAudio(@NonNull short[] samples, int offset, int count) {
                events.add(name + " " + count);
            }

            @Override
            public void onAudioStopped() {
                events.add(name + " stop");
            }
        };
    }

    /** dBFS of full scale is 0, of silence negative infinity. */
    @Test
    public void dbfsIsFromFullScale() {
        assertEquals(0f, ProAudio.dbfs(32768), 1e-4f);
        assertEquals(-6.02f, ProAudio.dbfs(16384), 0.01f);
        assertEquals(Float.NEGATIVE_INFINITY, ProAudio.dbfs(0), 0f);
    }

    private static void process(@NonNull ProAudio audio, @NonNull short[] samples,
            int channels) {
        ProAudio.Chain chain = audio.newChain(new Handler(Looper.getMainLooper()));
        chain.onAudioStarted(RATE, channels);
        chain.onProcessAudio(samples, 0, samples.length);
        chain.onAudioStopped();
    }

    /** A sine at a fraction of full scale, interleaved over the channels. */
    private static short[] sine(double hz, double amplitude, int frames, int channels) {
        short[] samples = new short[frames * channels];
        for (int i = 0; i < frames; i++) {
            short value = (short) Math.round(
                    amplitude * 32767 * Math.sin(2 * Math.PI * hz * i / RATE));
            for (int c = 0; c < channels; c++) {
                samples[i * channels + c] = value;
            }
        }
        return samples;
    }

    private static double rms(@NonNull short[] samples, int from, int to) {
        double squares = 0;
        for (int i = from; i < to; i++) {
            squares += (double) samples[i] * samples[i];
        }
        return Math.sqrt(squares / (to - from));
    }

    /** A processor that changes nothing, standing in for one of the library's own. */
    private static final class Silence implements AudioProcessor {
        @Override
        public void onAudioStarted(int sampleRate, int channelCount) {}

        @Override
        public void onProcessAudio(@NonNull short[] samples, int offset, int count) {}
    }
}
