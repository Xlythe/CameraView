package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.SonicAudioProcessor;
import androidx.media3.common.util.UnstableApi;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import com.xlythe.view.camera.CameraView;

/**
 * The voice effects on synthetic sound, measured by frequency and level: a tone's strength at a
 * frequency is read with the Goertzel algorithm, as the amplitude of that sine in the output.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
@OptIn(markerClass = UnstableApi.class)
public class VideoEditVoicesTest {
    private static final int RATE = 44_100;
    private static final AudioProcessor.AudioFormat MONO_FLOAT =
            new AudioProcessor.AudioFormat(RATE, 1, C.ENCODING_PCM_FLOAT);

    @Test
    public void eachVoiceHasItsProcessor() {
        assertNull(VideoEditVoices.of(CameraView.VOICE_NONE));
        assertTrue(VideoEditVoices.of(CameraView.VOICE_ROBOT) instanceof VideoEditVoices.Robot);
        assertTrue(VideoEditVoices.of(CameraView.VOICE_ECHO) instanceof VideoEditVoices.Echo);
        assertTrue(VideoEditVoices.of(CameraView.VOICE_PHONE) instanceof VideoEditVoices.Phone);
    }

    @Test
    public void theRobotMovesEveryFrequencyAwayFromWhereItWas() throws Exception {
        float[] out = processFloat(configured(new VideoEditVoices.Robot()), tone(1000, 0.5f, RATE));

        // A ring modulator leaves nothing at the tone, and half its amplitude either side of it,
        // the carrier's frequency away.
        float carrier = VideoEditVoices.ROBOT_CARRIER_HZ;
        assertEquals(0f, amplitudeAt(out, 1000), 0.01f);
        assertEquals(0.25f, amplitudeAt(out, 1000 - carrier), 0.02f);
        assertEquals(0.25f, amplitudeAt(out, 1000 + carrier), 0.02f);
        assertEquals("the level falls by the carrier's average",
                rms(tone(1000, 0.5f, RATE)) / Math.sqrt(2), rms(out), 0.01);
    }

    @Test
    public void theEchoComesBackFainterEachTime() throws Exception {
        AudioProcessor.AudioFormat stereo =
                new AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT);
        VideoEditVoices.Echo echo = new VideoEditVoices.Echo();
        echo.configure(stereo);
        echo.flush(AudioProcessor.StreamMetadata.DEFAULT);
        int delay = (int) (VideoEditVoices.ECHO_DELAY_US * 48_000 / C.MICROS_PER_SECOND);
        // A click in the left channel alone, played across two buffers to show the echo
        // carries over between them.
        short[] input = new short[(delay * 2 + 100) * 2];
        input[0] = 16384;
        int split = 7_000 * 2;
        short[] first = process16(echo, Arrays.copyOfRange(input, 0, split));
        short[] second = process16(echo, Arrays.copyOfRange(input, split, input.length));
        short[] out = new short[input.length];
        System.arraycopy(first, 0, out, 0, first.length);
        System.arraycopy(second, 0, out, first.length, second.length);

        float feedback = VideoEditVoices.ECHO_FEEDBACK;
        assertEquals(16384, out[0]);
        assertEquals(16384 * feedback, out[delay * 2], 1);
        assertEquals(16384 * feedback * feedback, out[delay * 4], 1);
        assertEquals("nothing between the echoes", 0, out[delay]);
        assertEquals("the right channel stays silent", 0, out[delay * 2 + 1]);
    }

    @Test
    public void aFlushClearsTheEchoStillSounding() throws Exception {
        VideoEditVoices.Echo echo = (VideoEditVoices.Echo) configured(new VideoEditVoices.Echo());
        float[] click = new float[RATE];
        click[0] = 0.5f;
        processFloat(echo, click);

        echo.flush(AudioProcessor.StreamMetadata.DEFAULT);
        float[] after = processFloat(echo, new float[RATE]);

        assertEquals(0f, rms(after), 0.0);
    }

    @Test
    public void aLoudEchoIsClippedRatherThanWrapped() throws Exception {
        AudioProcessor.AudioFormat mono16 =
                new AudioProcessor.AudioFormat(RATE, 1, C.ENCODING_PCM_16BIT);
        VideoEditVoices.Echo echo = new VideoEditVoices.Echo();
        echo.configure(mono16);
        echo.flush(AudioProcessor.StreamMetadata.DEFAULT);
        short[] loud = new short[RATE];
        Arrays.fill(loud, (short) 30_000);

        short[] out = process16(echo, loud);

        assertEquals(30_000, out[0]);
        assertEquals(Short.MAX_VALUE, out[out.length - 1]);
    }

    @Test
    public void thePhoneKeepsOnlyTheBandACallCarries() throws Exception {
        float pass = gainOf(new VideoEditVoices.Phone(), 1000);
        float low = gainOf(new VideoEditVoices.Phone(), 100);
        float high = gainOf(new VideoEditVoices.Phone(), 7000);

        assertEquals("a voice's middle passes untouched", 1f, pass, 0.05f);
        assertTrue("a hum is cut by more than 25 dB, " + low, low < 0.056f);
        assertTrue("a hiss is cut by more than 20 dB, " + high, high < 0.1f);
        float edge = gainOf(new VideoEditVoices.Phone(), VideoEditVoices.PHONE_HIGH_HZ);
        assertEquals("half the amplitude at the band's edge", 0.5f, edge, 0.06f);
    }

    @Test
    public void aPitchIsShiftedWithoutChangingTheLength() throws Exception {
        SonicAudioProcessor pitch = new SonicAudioProcessor();
        pitch.setPitch(2f);
        pitch.configure(MONO_FLOAT);
        pitch.flush(AudioProcessor.StreamMetadata.DEFAULT);
        float[] input = tone(440, 0.5f, RATE);

        float[] out = drain(pitch, input);

        assertEquals("the same length, within Sonic's buffering", input.length, out.length,
                RATE / 50);
        float[] middle = Arrays.copyOfRange(out, RATE / 4, RATE * 3 / 4);
        assertTrue("an octave up", amplitudeAt(middle, 880) > 0.3f);
        assertTrue("nothing left where it was", amplitudeAt(middle, 440) < 0.05f);
    }

    @Test
    public void anEncodingTheVoicesCannotReadIsRefused() {
        assertThrows(AudioProcessor.UnhandledAudioFormatException.class,
                () -> new VideoEditVoices.Robot().configure(
                        new AudioProcessor.AudioFormat(RATE, 2, C.ENCODING_PCM_24BIT)));
    }

    /** How much of a tone's amplitude the phone passes, measured once its filters settle. */
    private static float gainOf(VideoEditVoices.Phone phone, float frequency) throws Exception {
        float[] out = processFloat(configured(phone), tone(frequency, 0.5f, RATE));
        float[] settled = Arrays.copyOfRange(out, RATE / 10, out.length);
        return amplitudeAt(settled, frequency) / 0.5f;
    }

    private static AudioProcessor configured(AudioProcessor processor) throws Exception {
        processor.configure(MONO_FLOAT);
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT);
        return processor;
    }

    private static float[] tone(float frequency, float amplitude, int samples) {
        float[] tone = new float[samples];
        for (int i = 0; i < samples; i++) {
            tone[i] = (float) (amplitude * Math.sin(2 * Math.PI * frequency * i / RATE));
        }
        return tone;
    }

    /** The amplitude of the sine at a frequency in mono sound, by the Goertzel algorithm. */
    private static float amplitudeAt(float[] samples, float frequency) {
        double coefficient = 2 * Math.cos(2 * Math.PI * frequency / RATE);
        double previous = 0;
        double beforeThat = 0;
        for (float sample : samples) {
            double current = sample + coefficient * previous - beforeThat;
            beforeThat = previous;
            previous = current;
        }
        double power = previous * previous + beforeThat * beforeThat
                - coefficient * previous * beforeThat;
        return (float) (2 * Math.sqrt(Math.max(0, power)) / samples.length);
    }

    private static double rms(float[] samples) {
        double sum = 0;
        for (float sample : samples) {
            sum += (double) sample * sample;
        }
        return Math.sqrt(sum / samples.length);
    }

    private static float[] processFloat(AudioProcessor processor, float[] samples) {
        ByteBuffer input = ByteBuffer.allocateDirect(samples.length * 4)
                .order(ByteOrder.nativeOrder());
        input.asFloatBuffer().put(samples);
        processor.queueInput(input);
        return floats(processor.getOutput());
    }

    private static short[] process16(AudioProcessor processor, short[] samples) {
        ByteBuffer input = ByteBuffer.allocateDirect(samples.length * 2)
                .order(ByteOrder.nativeOrder());
        input.asShortBuffer().put(samples);
        processor.queueInput(input);
        ByteBuffer output = processor.getOutput().order(ByteOrder.nativeOrder());
        short[] out = new short[output.remaining() / 2];
        output.asShortBuffer().get(out);
        return out;
    }

    /** Everything a buffering processor gives back for some sound, through its end. */
    private static float[] drain(AudioProcessor processor, float[] samples) {
        ByteBuffer input = ByteBuffer.allocateDirect(samples.length * 4)
                .order(ByteOrder.nativeOrder());
        input.asFloatBuffer().put(samples);
        ByteArrayOutputStream collected = new ByteArrayOutputStream();
        while (input.hasRemaining()) {
            processor.queueInput(input);
            collect(processor.getOutput(), collected);
        }
        processor.queueEndOfStream();
        while (!processor.isEnded()) {
            collect(processor.getOutput(), collected);
        }
        byte[] bytes = collected.toByteArray();
        return floats(ByteBuffer.wrap(bytes));
    }

    private static void collect(ByteBuffer output, ByteArrayOutputStream collected) {
        byte[] bytes = new byte[output.remaining()];
        output.get(bytes);
        collected.write(bytes, 0, bytes.length);
    }

    private static float[] floats(ByteBuffer output) {
        float[] out = new float[output.remaining() / 4];
        output.order(ByteOrder.nativeOrder()).asFloatBuffer().get(out);
        return out;
    }
}
