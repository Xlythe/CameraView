package com.xlythe.view.camera.caption;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Decoded audio becoming the 16 kHz mono windows a recognizer hears. */
public class SpeechAudioTest {
    /** A tone at some rate and channel count, each channel the same. */
    private static short[] tone(int rate, int channels, double hz, int frames, int amplitude) {
        short[] samples = new short[frames * channels];
        for (int frame = 0; frame < frames; frame++) {
            short value = (short) Math.round(amplitude * Math.sin(2 * Math.PI * hz * frame / rate));
            for (int channel = 0; channel < channels; channel++) {
                samples[frame * channels + channel] = value;
            }
        }
        return samples;
    }

    /** How many times a signal crosses zero going up, which counts its cycles. */
    private static int risingZeroCrossings(short[] samples) {
        int count = 0;
        for (int i = 1; i < samples.length; i++) {
            if (samples[i - 1] < 0 && samples[i] >= 0) {
                count++;
            }
        }
        return count;
    }

    private static short peak(short[] samples, int from) {
        short peak = 0;
        for (int i = from; i < samples.length; i++) {
            peak = (short) Math.max(peak, Math.abs(samples[i]));
        }
        return peak;
    }

    @Test
    public void stereoAt48kBecomesMonoAt16kWithTheSamePitch() {
        MonoResampler resampler = new MonoResampler(48_000, 2);
        short[] input = tone(48_000, 2, 440, 48_000, 10_000);

        // Fed in uneven chunks, as a decoder hands them over.
        short[] out = concat(
                resampler.process(slice(input, 0, 2 * 1_000)),
                resampler.process(slice(input, 2 * 1_000, 2 * 30_001)),
                resampler.process(slice(input, 2 * 30_001, input.length)));

        assertEquals(16_000, out.length, 1);
        assertEquals(440, risingZeroCrossings(out), 2);
        assertEquals(10_000, peak(out, 100), 300);
    }

    @Test
    public void channelsAreAveraged() {
        MonoResampler resampler = new MonoResampler(16_000, 2);
        short[] input = {1_000, 3_000, -2_000, 4_000, 500, 500};

        short[] out = resampler.process(input);

        assertEquals(3, out.length);
        assertEquals(2_000, out[0]);
        assertEquals(1_000, out[1]);
        assertEquals(500, out[2]);
    }

    @Test
    public void sixteenKilohertzMonoPassesThrough() {
        MonoResampler resampler = new MonoResampler(16_000, 1);
        short[] input = tone(16_000, 1, 300, 1_600, 12_000);

        short[] out = resampler.process(input);

        assertEquals(input.length, out.length);
        for (int i = 0; i < input.length; i++) {
            assertEquals(input[i], out[i]);
        }
    }

    @Test
    public void oddRatesAndSlowerRatesKeepTheirLengthAndPitch() {
        MonoResampler cd = new MonoResampler(44_100, 1);
        short[] fromCd = concat(cd.process(tone(44_100, 1, 500, 22_050, 8_000)),
                cd.process(new short[0]));
        assertEquals(8_000, fromCd.length, 1);
        assertEquals(250, risingZeroCrossings(fromCd), 2);

        MonoResampler phone = new MonoResampler(8_000, 1);
        short[] fromPhone = phone.process(tone(8_000, 1, 200, 8_000, 8_000));
        assertEquals(16_000, fromPhone.length, 2);
        assertEquals(200, risingZeroCrossings(fromPhone), 2);
    }

    @Test
    public void aPartialFrameIsIgnoredAndALoudOneIsClipped() {
        MonoResampler resampler = new MonoResampler(16_000, 2);

        short[] out = resampler.process(new short[] {Short.MAX_VALUE, Short.MAX_VALUE, 7});

        assertEquals(1, out.length);
        assertEquals(Short.MAX_VALUE, out[0]);
        assertThrows(IllegalArgumentException.class, () -> new MonoResampler(0, 1));
        assertThrows(IllegalArgumentException.class, () -> new MonoResampler(16_000, 0));
    }

    @Test
    public void windowsWaitForEnoughAudioThenCutAtTheQuietestMoment() {
        SpeechWindows windows = new SpeechWindows();
        // Ten seconds of speech-loud tone, with a pause from 6.5s to 6.6s.
        short[] audio = tone(16_000, 1, 220, 160_000, 9_000);
        for (int i = 104_000; i < 105_600; i++) {
            audio[i] = 0;
        }
        windows.add(slice(audio, 0, 100_000));
        assertNull("6.25 seconds isn't a whole window yet", windows.take(false));
        windows.add(slice(audio, 100_000, audio.length));

        SpeechWindows.Window first = windows.take(false);
        assertEquals(0, first.mStartMs);
        assertTrue("cut at " + first.getEndMs(),
                first.getEndMs() >= 6_500 && first.getEndMs() <= 6_600);
        assertNull("what is left isn't a whole window", windows.take(false));

        SpeechWindows.Window last = windows.take(true);
        assertEquals(first.getEndMs(), last.mStartMs);
        assertEquals(10_000, last.getEndMs());
        assertNull(windows.take(true));
    }

    @Test
    public void unbrokenSoundIsCutAtTheLongestWindow() {
        SpeechWindows windows = new SpeechWindows();
        short[] audio = new short[300_000];
        java.util.Arrays.fill(audio, (short) 5_000);
        windows.add(audio);

        SpeechWindows.Window first = windows.take(false);
        SpeechWindows.Window second = windows.take(false);
        SpeechWindows.Window rest = windows.take(true);

        // Every frame ties, and a tie goes to the latest, so windows are as long as allowed.
        assertTrue(first.getEndMs() >= SpeechWindows.MAX_WINDOW_MS - SpeechWindows.FRAME_MS);
        assertEquals(first.getEndMs(), second.mStartMs);
        assertEquals(second.getEndMs(), rest.mStartMs);
        assertEquals(18_750, rest.getEndMs());
    }

    private static short[] slice(short[] samples, int from, int to) {
        short[] slice = new short[to - from];
        System.arraycopy(samples, from, slice, 0, slice.length);
        return slice;
    }

    private static short[] concat(short[]... parts) {
        int length = 0;
        for (short[] part : parts) {
            length += part.length;
        }
        short[] all = new short[length];
        int at = 0;
        for (short[] part : parts) {
            System.arraycopy(part, 0, all, at, part.length);
            at += part.length;
        }
        return all;
    }
}
