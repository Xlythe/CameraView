package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.util.UnstableApi;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * A clip's volume and its fades, on synthetic sound: a steady tone at 1 kHz, 8 kHz stereo, so
 * that each millisecond is 8 frames and a level can be read from any stretch of it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
@OptIn(markerClass = UnstableApi.class)
public class VideoEditGainTest {
    private static final int RATE = 8000;
    private static final AudioProcessor.AudioFormat STEREO_16 =
            new AudioProcessor.AudioFormat(RATE, 2, C.ENCODING_PCM_16BIT);
    private static final AudioProcessor.AudioFormat MONO_FLOAT =
            new AudioProcessor.AudioFormat(RATE, 1, C.ENCODING_PCM_FLOAT);

    @Test
    public void aSteadyGainScalesTheLevelEverywhere() throws Exception {
        VideoEditGain gain = new VideoEditGain(0.25f, 0, 0, C.TIME_UNSET);
        gain.configure(STEREO_16);
        gain.flush(AudioProcessor.StreamMetadata.DEFAULT);
        assertTrue(gain.isActive());

        short[] out = process16(gain, tone16(16000, 800, 2), 2);

        assertEquals(0.25 * rms(tone16(16000, 800, 2)), rms(out), 2);
        assertEquals("the channels stay apart", out.length, 800 * 2);
    }

    @Test
    public void aFadeInRisesAlongAQuarterSine() throws Exception {
        // A 100 ms fade at the start of a 1 s clip.
        VideoEditGain gain = new VideoEditGain(1f, 100_000, 0, 1_000_000);
        gain.configure(STEREO_16);
        gain.flush(AudioProcessor.StreamMetadata.DEFAULT);

        short[] out = process16(gain, constant16(10000, 1600, 2), 2);

        assertEquals("silent at the start", 0, out[0]);
        assertEquals("half power halfway in", 10000 * Math.sin(Math.PI / 4),
                out[frameAt(50) * 2], 2);
        assertEquals("the same in both channels", out[frameAt(50) * 2], out[frameAt(50) * 2 + 1]);
        assertEquals("whole after the fade", 10000, out[frameAt(150) * 2]);
    }

    @Test
    public void aFadeOutFallsToSilenceAtTheEndOfTheClip() throws Exception {
        VideoEditGain gain = new VideoEditGain(1f, 0, 100_000, 200_000);
        gain.configure(MONO_FLOAT);
        gain.flush(AudioProcessor.StreamMetadata.DEFAULT);

        float[] out = processFloat(gain, constantFloat(0.8f, frameAt(200)));

        assertEquals(0.8f, out[frameAt(50)], 1e-4f);
        assertEquals(0.8f, out[frameAt(100)], 1e-4f);
        assertEquals(0.8f * Math.cos(Math.PI / 4), out[frameAt(150)], 1e-3f);
        assertEquals(0f, out[frameAt(200) - 1], 0.01f);
    }

    @Test
    public void crossingFadesKeepTheLoudnessOfEitherClipAlone() {
        VideoEditGain out = new VideoEditGain(1f, 0, 500_000, 2_000_000);
        VideoEditGain in = new VideoEditGain(1f, 500_000, 0, 2_000_000);
        for (long t = 0; t <= 500_000; t += 50_000) {
            float outgoing = out.gainAt(1_500_000 + t);
            float incoming = in.gainAt(t);
            assertEquals("equal power at " + t + " us",
                    1f, outgoing * outgoing + incoming * incoming, 1e-4f);
        }
    }

    @Test
    public void timeCountsFromTheLastFlushAcrossBuffers() throws Exception {
        VideoEditGain gain = new VideoEditGain(1f, 100_000, 0, 1_000_000);
        gain.configure(STEREO_16);
        gain.flush(AudioProcessor.StreamMetadata.DEFAULT);
        process16(gain, constant16(10000, frameAt(100), 2), 2);
        short[] later = process16(gain, constant16(10000, 8, 2), 2);
        assertEquals("the second buffer starts after the fade", 10000, later[0]);

        gain.flush(AudioProcessor.StreamMetadata.DEFAULT);
        short[] again = process16(gain, constant16(10000, 8, 2), 2);
        assertEquals("a flush starts the clip over", 0, again[0]);
    }

    @Test
    public void unityGainWithoutFadesStaysOutOfTheChain() throws Exception {
        VideoEditGain gain = new VideoEditGain(1f, 0, 0, C.TIME_UNSET);
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, gain.configure(STEREO_16));
        assertFalse(gain.isActive());
    }

    @Test
    public void anEncodingItCannotScaleIsRefused() {
        VideoEditGain gain = new VideoEditGain(0.5f, 0, 0, C.TIME_UNSET);
        assertThrows(AudioProcessor.UnhandledAudioFormatException.class, () -> gain.configure(
                new AudioProcessor.AudioFormat(RATE, 2, C.ENCODING_PCM_24BIT)));
    }

    private static int frameAt(long millis) {
        return (int) (millis * RATE / 1000);
    }

    private static short[] tone16(int amplitude, int frames, int channels) {
        short[] samples = new short[frames * channels];
        for (int i = 0; i < frames; i++) {
            short value = (short) (amplitude * Math.sin(2 * Math.PI * 1000 * i / RATE));
            for (int c = 0; c < channels; c++) {
                samples[i * channels + c] = value;
            }
        }
        return samples;
    }

    private static short[] constant16(int value, int frames, int channels) {
        short[] samples = new short[frames * channels];
        Arrays.fill(samples, (short) value);
        return samples;
    }

    private static float[] constantFloat(float value, int frames) {
        float[] samples = new float[frames];
        Arrays.fill(samples, value);
        return samples;
    }

    private static short[] process16(AudioProcessor processor, short[] samples, int channels) {
        ByteBuffer input = ByteBuffer.allocateDirect(samples.length * 2)
                .order(ByteOrder.nativeOrder());
        input.asShortBuffer().put(samples);
        processor.queueInput(input);
        ByteBuffer output = processor.getOutput();
        short[] out = new short[output.remaining() / 2];
        output.order(ByteOrder.nativeOrder()).asShortBuffer().get(out);
        return out;
    }

    private static float[] processFloat(AudioProcessor processor, float[] samples) {
        ByteBuffer input = ByteBuffer.allocateDirect(samples.length * 4)
                .order(ByteOrder.nativeOrder());
        input.asFloatBuffer().put(samples);
        processor.queueInput(input);
        ByteBuffer output = processor.getOutput();
        float[] out = new float[output.remaining() / 4];
        output.order(ByteOrder.nativeOrder()).asFloatBuffer().get(out);
        return out;
    }

    private static double rms(short[] samples) {
        double sum = 0;
        for (short sample : samples) {
            sum += (double) sample * sample;
        }
        return Math.sqrt(sum / samples.length);
    }
}
