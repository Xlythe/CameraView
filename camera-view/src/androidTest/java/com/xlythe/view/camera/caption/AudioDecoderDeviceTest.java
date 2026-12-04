package com.xlythe.view.camera.caption;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.util.Log;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;

import com.xlythe.view.camera.test.AacFixtures;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** A real AAC recording decoded by the device's codec into the 16 kHz mono a recognizer hears. */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 24)
public class AudioDecoderDeviceTest {
    private static final String TAG = "AudioDecoderDeviceTest";

    @Test
    public void stereoAacAt44kDecodesToSixteenKilohertzMonoOfTheSameLengthAndPitch()
            throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        int rate = 44_100;
        int seconds = 3;
        ByteBuffer pcm = ByteBuffer.allocate(rate * seconds * 2 * 2)
                .order(ByteOrder.LITTLE_ENDIAN);
        for (int frame = 0; frame < rate * seconds; frame++) {
            short value = (short) Math.round(8_000 * Math.sin(2 * Math.PI * 440 * frame / rate));
            // The right channel is the left's inverse, half as loud, so averaging must happen.
            pcm.putShort(value).putShort((short) (-value / 2));
        }
        File mp4 = new File(context.getCacheDir(), "tone.mp4");
        AacFixtures.encode(pcm.array(), 0, pcm.capacity(), rate, 2, mp4);

        AudioDecoder decoder = AudioDecoder.open(context, mp4, null);
        assertNotNull("the recording's audio didn't open", decoder);
        int samples = 0;
        int crossings = 0;
        long squares = 0;
        short previous = 0;
        try {
            assertEquals(seconds * 1000, decoder.getDurationMs(), 100);
            short[] chunk;
            while ((chunk = decoder.read()) != null) {
                for (short sample : chunk) {
                    if (previous < 0 && sample >= 0) {
                        crossings++;
                    }
                    squares += (long) sample * sample;
                    previous = sample;
                }
                samples += chunk.length;
            }
        } finally {
            decoder.close();
        }
        double rms = Math.sqrt((double) squares / Math.max(1, samples));
        Log.i(TAG, samples + " samples, " + crossings + " rising crossings, rms " + rms);
        // AAC adds a little priming and padding at the ends.
        assertEquals(16_000 * seconds, samples, 16_000 * 0.1);
        assertEquals(440 * seconds, crossings, 440 * seconds * 0.05);
        // The channels average to a quarter of the left's amplitude: 2000, whose rms is 1414.
        assertTrue("rms " + rms, rms > 1_000 && rms < 1_800);
    }

    @Test
    public void aFileWithNoAudioOpensAsNothing() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File empty = new File(context.getCacheDir(), "not-a-recording.mp4");
        java.nio.file.Files.write(empty.toPath(), new byte[] {0, 1, 2, 3});

        assertEquals(null, AudioDecoder.open(context, empty, null));
    }
}
