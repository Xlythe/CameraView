package com.xlythe.view.camera.x;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

import android.media.AudioFormat;

import androidx.annotation.NonNull;
import androidx.camera.video.AudioProcessor;

import com.xlythe.view.camera.PcmProcessor;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** The app's processors in CameraX's own sound path. */
@RunWith(RobolectricTestRunner.class)
public class ProcessedAudioTest {
    /** The processors are told the format, and 16-bit PCM is all they take. */
    @Test
    public void onlySixteenBitPcmIsTaken() throws Exception {
        int[] configured = new int[2];
        ProcessedAudio audio = new ProcessedAudio(new PcmProcessor() {
            @Override
            public void configure(int sampleRate, int channelCount) {
                configured[0] = sampleRate;
                configured[1] = channelCount;
            }

            @Override
            public void process(@NonNull short[] samples, int offset, int count) {}
        });
        AudioProcessor.AudioFormat pcm16 = new AudioProcessor.AudioFormat(48_000, 2,
                AudioFormat.ENCODING_PCM_16BIT);
        assertSame(pcm16, audio.configure(pcm16));
        assertEquals(48_000, configured[0]);
        assertEquals(2, configured[1]);
        try {
            audio.configure(new AudioProcessor.AudioFormat(48_000, 2,
                    AudioFormat.ENCODING_PCM_FLOAT));
            fail("float PCM was taken");
        } catch (AudioProcessor.UnsupportedAudioFormatException expected) {
            // Refused, so CameraX reports it rather than recording noise.
        }
    }

    /** Each buffer comes back processed, in the input's byte order, and the input is used up. */
    @Test
    public void eachBufferComesBackProcessed() {
        ProcessedAudio audio = new ProcessedAudio(new PcmProcessor() {
            @Override
            public void configure(int sampleRate, int channelCount) {}

            @Override
            public void process(@NonNull short[] samples, int offset, int count) {
                for (int i = offset; i < offset + count; i++) {
                    samples[i] = (short) (samples[i] / 2);
                }
            }
        });
        ByteBuffer input = ByteBuffer.allocateDirect(8).order(ByteOrder.LITTLE_ENDIAN);
        input.asShortBuffer().put(new short[] {1000, -1000, 32000, 4});

        audio.queueInput(input);
        ByteBuffer output = audio.getOutput();

        assertEquals(0, input.remaining());
        assertEquals(8, output.remaining());
        output.order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(500, output.getShort(0));
        assertEquals(-500, output.getShort(2));
        assertEquals(16000, output.getShort(4));
        assertEquals(2, output.getShort(6));
        assertEquals("handed back once", 0, audio.getOutput().remaining());
    }
}
