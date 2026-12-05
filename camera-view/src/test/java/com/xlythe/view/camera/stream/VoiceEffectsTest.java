package com.xlythe.view.camera.stream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.xlythe.view.camera.VideoStream;

import org.junit.Test;

/**
 * The voice effects on 16-bit PCM, as a stream reads it from the microphone: what each does to
 * the sound, and that it carries on across reads and channels.
 */
public class VoiceEffectsTest {
    private static final int SAMPLE_RATE = 16000;

    @Test
    public void eachVoiceHasItsEffect() {
        assertNull(VoiceEffects.of(VideoStream.VOICE_NONE));
        assertTrue(VoiceEffects.of(VideoStream.VOICE_ROBOT) instanceof VoiceEffects.Robot);
        assertTrue(VoiceEffects.of(VideoStream.VOICE_ECHO) instanceof VoiceEffects.Echo);
        assertTrue(VoiceEffects.of(VideoStream.VOICE_PHONE) instanceof VoiceEffects.Phone);
        assertNull("an unknown voice has none", VoiceEffects.of(42));
    }

    /** The robot moves a tone up and down by the carrier, and leaves none where it was. */
    @Test
    public void theRobotMovesEachFrequencyByTheCarrier() {
        byte[] pcm = tone(1000, SAMPLE_RATE, 1, 0.5);
        VoiceEffects.Effect robot = new VoiceEffects.Robot();
        robot.prepare(SAMPLE_RATE, 1);
        double before = level(pcm, 1000, SAMPLE_RATE, 1, 0);
        robot.processPcm16(pcm, 0, pcm.length);
        assertTrue(level(pcm, 1000, SAMPLE_RATE, 1, 0) < before * 0.02);
        assertEquals(before / 2, level(pcm, 1000 - VoiceEffects.ROBOT_CARRIER_HZ, SAMPLE_RATE,
                1, 0), before * 0.05);
        assertEquals(before / 2, level(pcm, 1000 + VoiceEffects.ROBOT_CARRIER_HZ, SAMPLE_RATE,
                1, 0), before * 0.05);
    }

    /** The echo brings a click back a quarter of a second later, and again, fainter each time. */
    @Test
    public void theEchoBringsTheSoundBack() {
        int delay = (int) (VoiceEffects.ECHO_DELAY_US * SAMPLE_RATE / 1_000_000L);
        byte[] pcm = new byte[2 * 3 * delay + 2];
        putSample(pcm, 0, 20000);
        VoiceEffects.Effect echo = new VoiceEffects.Echo();
        echo.prepare(SAMPLE_RATE, 1);
        echo.processPcm16(pcm, 0, pcm.length);
        assertEquals(20000, sample(pcm, 0));
        assertEquals(0, sample(pcm, delay - 1));
        assertEquals(20000 * VoiceEffects.ECHO_FEEDBACK, sample(pcm, delay), 1);
        assertEquals(20000 * VoiceEffects.ECHO_FEEDBACK * VoiceEffects.ECHO_FEEDBACK,
                sample(pcm, 2 * delay), 1);
    }

    /** The phone keeps the band a call carries and loses the lows and highs either side. */
    @Test
    public void thePhoneKeepsOnlyTheBandOfACall() {
        int rate = 48000;
        assertEquals(1, gain(new VoiceEffects.Phone(), 1000, rate), 0.12);
        assertTrue(gain(new VoiceEffects.Phone(), 80, rate) < 0.05);
        assertTrue(gain(new VoiceEffects.Phone(), 10000, rate) < 0.05);
    }

    /**
     * The microphone is read a chunk at a time, so an effect carries on from one read to the
     * next: the robot's carrier and the echo's delay run on as if it were one long read.
     */
    @Test
    public void anEffectCarriesOnAcrossReads() {
        for (int voice : new int[] {VideoStream.VOICE_ROBOT, VideoStream.VOICE_ECHO,
                VideoStream.VOICE_PHONE}) {
            byte[] whole = tone(440, SAMPLE_RATE, 1, 0.6);
            byte[] chunked = whole.clone();
            VoiceEffects.Effect once = VoiceEffects.of(voice);
            once.prepare(SAMPLE_RATE, 1);
            once.processPcm16(whole, 0, whole.length);
            VoiceEffects.Effect inChunks = VoiceEffects.of(voice);
            inChunks.prepare(SAMPLE_RATE, 1);
            for (int offset = 0; offset < chunked.length; offset += 640) {
                inChunks.processPcm16(chunked, offset, Math.min(640, chunked.length - offset));
            }
            assertArrayEquals("voice " + voice, whole, chunked);
        }
    }

    /** Each channel of a stereo read has its own sound: an echo of one stays out of the other. */
    @Test
    public void theChannelsStayApart() {
        byte[] stereo = tone(1000, SAMPLE_RATE, 2, 0.5);
        // The right channel silent, so anything there came from the left.
        for (int frame = 0; frame < stereo.length / 4; frame++) {
            putSample(stereo, 2 * frame + 1, 0);
        }
        VoiceEffects.Effect echo = new VoiceEffects.Echo();
        echo.prepare(SAMPLE_RATE, 2);
        echo.processPcm16(stereo, 0, stereo.length);
        for (int frame = 0; frame < stereo.length / 4; frame++) {
            assertEquals(0, sample(stereo, 2 * frame + 1));
        }
        assertTrue(level(stereo, 1000, SAMPLE_RATE, 2, 0) > 1000);
    }

    /** A read that ends partway through a frame leaves that frame's bytes as they are. */
    @Test
    public void aPartFrameIsLeftAsItIs() {
        byte[] pcm = {1, 2, 3, 4, 5};
        VoiceEffects.Effect robot = new VoiceEffects.Robot();
        robot.prepare(SAMPLE_RATE, 2);
        robot.processPcm16(pcm, 0, 3);
        assertArrayEquals(new byte[] {1, 2, 3, 4, 5}, pcm);
    }

    /** A steady tone's level after an effect, against its level before, after it settles. */
    private static double gain(VoiceEffects.Effect effect, double frequency, int rate) {
        byte[] pcm = tone(frequency, rate, 1, 0.4);
        double before = level(pcm, frequency, rate, 1, rate / 10);
        effect.prepare(rate, 1);
        effect.processPcm16(pcm, 0, pcm.length);
        return level(pcm, frequency, rate, 1, rate / 10) / before;
    }

    /** A second of a tone at a level, as 16-bit PCM in each of some channels. */
    static byte[] tone(double frequency, int rate, int channels, double level) {
        byte[] pcm = new byte[2 * channels * rate];
        for (int frame = 0; frame < rate; frame++) {
            int value = (int) Math.round(level * 32767
                    * Math.sin(2 * Math.PI * frequency * frame / rate));
            for (int channel = 0; channel < channels; channel++) {
                putSample(pcm, frame * channels + channel, value);
            }
        }
        return pcm;
    }

    /**
     * How strong a frequency is in one channel, by the Goertzel algorithm, from a frame on: the
     * amplitude of a sine at that frequency, in sample units.
     */
    static double level(byte[] pcm, double frequency, int rate, int channels, int from) {
        int frames = pcm.length / (2 * channels);
        double coefficient = 2 * Math.cos(2 * Math.PI * frequency / rate);
        double previous = 0;
        double before = 0;
        for (int frame = from; frame < frames; frame++) {
            double value = sample(pcm, frame * channels) + coefficient * previous - before;
            before = previous;
            previous = value;
        }
        double power = previous * previous + before * before - coefficient * previous * before;
        return 2 * Math.sqrt(Math.max(0, power)) / (frames - from);
    }

    static int sample(byte[] pcm, int index) {
        return (short) ((pcm[2 * index] & 0xFF) | (pcm[2 * index + 1] << 8));
    }

    static void putSample(byte[] pcm, int index, int value) {
        pcm[2 * index] = (byte) value;
        pcm[2 * index + 1] = (byte) (value >> 8);
    }
}
