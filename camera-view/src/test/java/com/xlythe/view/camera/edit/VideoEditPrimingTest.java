package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
 * Dropping the priming a clip's sound keeps, on numbered frames at 8 kHz, so each millisecond is
 * 8 frames and every frame says where it came from.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
@OptIn(markerClass = UnstableApi.class)
public class VideoEditPrimingTest {
    private static final AudioProcessor.AudioFormat STEREO_16 =
            new AudioProcessor.AudioFormat(8000, 2, C.ENCODING_PCM_16BIT);

    @Test
    public void thePrimingsWorthOfSoundIsDroppedFromTheStart() throws Exception {
        // 5 ms: 40 frames.
        VideoEditPriming priming = new VideoEditPriming(5_000, false);
        priming.configure(STEREO_16);
        priming.flush(AudioProcessor.StreamMetadata.DEFAULT);
        assertTrue(priming.isActive());
        assertEquals(40, priming.framesToDrop());

        // In three buffers, the first all dropped and the second cut part way.
        short[] out = concat(
                process(priming, numbered(0, 30)),
                process(priming, numbered(30, 30)),
                process(priming, numbered(60, 40)),
                end(priming));

        assertArrayEquals(numbered(40, 60), out);
    }

    @Test
    public void aClipCutAtItsEndHasItsLengthMadeUpWithSilence() throws Exception {
        VideoEditPriming priming = new VideoEditPriming(5_000, true);
        priming.configure(STEREO_16);
        priming.flush(AudioProcessor.StreamMetadata.DEFAULT);

        short[] out = concat(process(priming, numbered(0, 100)), end(priming));

        assertEquals("as long as it came in", 100 * 2, out.length);
        assertArrayEquals(numbered(40, 60), Arrays.copyOf(out, 60 * 2));
        assertArrayEquals(new short[40 * 2], Arrays.copyOfRange(out, 60 * 2, 100 * 2));
    }

    @Test
    public void theSilenceGoesOutOnceHoweverOftenTheEndIsSaid() throws Exception {
        VideoEditPriming priming = new VideoEditPriming(5_000, true);
        priming.configure(STEREO_16);
        priming.flush(AudioProcessor.StreamMetadata.DEFAULT);
        process(priming, numbered(0, 100));

        short[] first = end(priming);
        short[] again = end(priming);

        assertEquals(40 * 2, first.length);
        assertEquals(0, again.length);
        assertTrue(priming.isEnded());
    }

    @Test
    public void aFlushStartsTheClipAgain() throws Exception {
        VideoEditPriming priming = new VideoEditPriming(5_000, false);
        priming.configure(STEREO_16);
        priming.flush(AudioProcessor.StreamMetadata.DEFAULT);
        process(priming, numbered(0, 100));

        priming.flush(AudioProcessor.StreamMetadata.DEFAULT);

        assertArrayEquals(numbered(40, 60), process(priming, numbered(0, 100)));
    }

    @Test
    public void anEmptyBufferPassesThrough() throws Exception {
        VideoEditPriming priming = new VideoEditPriming(5_000, false);
        priming.configure(STEREO_16);
        priming.flush(AudioProcessor.StreamMetadata.DEFAULT);

        // media3 hands on its one shared empty buffer, which is also what an empty output is.
        priming.queueInput(AudioProcessor.EMPTY_BUFFER);

        assertFalse(priming.getOutput().hasRemaining());
        assertArrayEquals(numbered(40, 60), process(priming, numbered(0, 100)));
    }

    @Test
    public void noPrimingChangesNothing() throws Exception {
        VideoEditPriming priming = new VideoEditPriming(0, true);
        priming.configure(STEREO_16);
        assertFalse(priming.isActive());
    }

    /** Frames numbered from [first], the same number in both channels. */
    private static short[] numbered(int first, int frames) {
        short[] samples = new short[frames * 2];
        for (int frame = 0; frame < frames; frame++) {
            samples[frame * 2] = (short) (first + frame);
            samples[frame * 2 + 1] = (short) (first + frame);
        }
        return samples;
    }

    /** Queues [samples] and reads what comes out. */
    private static short[] process(VideoEditPriming priming, short[] samples) {
        ByteBuffer input = ByteBuffer.allocateDirect(samples.length * 2).order(ByteOrder.nativeOrder());
        input.asShortBuffer().put(samples);
        priming.queueInput(input);
        return read(priming.getOutput());
    }

    /** Ends the stream and reads what comes out. */
    private static short[] end(VideoEditPriming priming) {
        priming.queueEndOfStream();
        return read(priming.getOutput());
    }

    private static short[] read(ByteBuffer output) {
        short[] samples = new short[output.remaining() / 2];
        output.order(ByteOrder.nativeOrder()).asShortBuffer().get(samples);
        return samples;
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
