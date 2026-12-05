package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import androidx.annotation.NonNull;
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
import java.util.ArrayList;
import java.util.List;

/**
 * The app's processor on an export's sound, through media3's audio processor calls: started with
 * the sound's rate and channels before the first buffer, handed the samples as 16-bit whatever
 * the encoding, and stopped at the end of the sound, a flush or a reset.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
@OptIn(markerClass = UnstableApi.class)
public class VideoEditAudioProcessorTest {
    private static final AudioProcessor.AudioFormat STEREO_16 =
            new AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT);

    @Test
    public void theAppsProcessorChangesTheSamples() throws Exception {
        Halving app = new Halving();
        VideoEditAudioProcessor processor = new VideoEditAudioProcessor(app);
        processor.configure(STEREO_16);
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT);
        assertTrue(processor.isActive());

        short[] out = process16(processor, new short[] {1000, -1000, 2000, -2000});
        assertArrayEquals(new short[] {500, -500, 1000, -1000}, out);
        processor.queueEndOfStream();
        processor.reset();
        assertEquals("[start 48000 2, 4 samples, stop]", app.events.toString());
    }

    @Test
    public void floatSoundIsHandedOverAs16Bit() throws Exception {
        Halving app = new Halving();
        VideoEditAudioProcessor processor = new VideoEditAudioProcessor(app);
        processor.configure(new AudioProcessor.AudioFormat(44_100, 1, C.ENCODING_PCM_FLOAT));
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT);

        ByteBuffer input = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder());
        input.putFloat(0.5f).putFloat(-0.25f).flip();
        processor.queueInput(input);
        ByteBuffer output = processor.getOutput().order(ByteOrder.nativeOrder());
        assertEquals(0.25f, output.getFloat(), 1f / 32768);
        assertEquals(-0.125f, output.getFloat(), 1f / 32768);
        assertEquals("[start 44100 1, 2 samples]", app.events.toString());
        assertEquals("the app was handed 16-bit samples", 16384, app.first);
    }

    /** A flush starts the sound over, so the processor stops and starts afresh with it. */
    @Test
    public void aFlushStartsTheProcessorAfresh() throws Exception {
        Halving app = new Halving();
        VideoEditAudioProcessor processor = new VideoEditAudioProcessor(app);
        processor.configure(STEREO_16);
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT);
        process16(processor, new short[] {1, 1});
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT);
        process16(processor, new short[] {2, 2});
        processor.reset();
        assertEquals("[start 48000 2, 2 samples, stop, start 48000 2, 2 samples, stop]",
                app.events.toString());
    }

    /** Configured and reset with no sound between, it never starts the app's processor. */
    @Test
    public void noSoundNeverStartsIt() throws Exception {
        Halving app = new Halving();
        VideoEditAudioProcessor processor = new VideoEditAudioProcessor(app);
        processor.configure(STEREO_16);
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT);
        processor.reset();
        assertEquals("[]", app.events.toString());
    }

    @Test
    public void anEncodingItCannotReadIsRefused() {
        VideoEditAudioProcessor processor = new VideoEditAudioProcessor(new Halving());
        assertThrows(AudioProcessor.UnhandledAudioFormatException.class, () -> processor.configure(
                new AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_24BIT)));
    }

    private static short[] process16(VideoEditAudioProcessor processor, short[] samples) {
        ByteBuffer input = ByteBuffer.allocateDirect(samples.length * 2)
                .order(ByteOrder.nativeOrder());
        for (short sample : samples) {
            input.putShort(sample);
        }
        input.flip();
        processor.queueInput(input);
        ByteBuffer output = processor.getOutput().order(ByteOrder.nativeOrder());
        short[] out = new short[output.remaining() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = output.getShort();
        }
        return out;
    }

    /** Halves every sample, and notes what it was told. */
    private static final class Halving implements com.xlythe.view.camera.AudioProcessor {
        final List<String> events = new ArrayList<>();
        /** The first sample it was handed. */
        short first;

        @Override
        public void onAudioStarted(int sampleRate, int channelCount) {
            events.add("start " + sampleRate + " " + channelCount);
        }

        @Override
        public void onProcessAudio(@NonNull short[] samples, int offset, int count) {
            if (events.size() == 1) {
                first = samples[offset];
            }
            for (int i = offset; i < offset + count; i++) {
                samples[i] /= 2;
            }
            events.add(count + " samples");
        }

        @Override
        public void onAudioStopped() {
            events.add("stop");
        }
    }
}
