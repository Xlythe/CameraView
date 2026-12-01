package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.transformer.Codec;
import androidx.media3.transformer.ExportException;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Which encoders have their priming said, and how. The delay they leave unsaid is measured on a
 * device; this covers the arithmetic around it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@OptIn(markerClass = UnstableApi.class)
public class PrimingEncoderFactoryTest {
    private static final Format AAC = new Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setSampleRate(48_000)
            .setChannelCount(2)
            .build();

    /** The old platform AAC encoder primes 2048 samples without saying so. */
    @Test
    public void theOldPlatformAacEncoderPrimesUnsaid() {
        assertEquals(2048, PrimingEncoderFactory.primingSamples(
                "OMX.google.aac.encoder", MimeTypes.AUDIO_AAC));
    }

    /** The encoders since place their own output, and are left alone. */
    @Test
    public void newerEncodersAreLeftAlone() {
        assertEquals(0, PrimingEncoderFactory.primingSamples(
                "c2.android.aac.encoder", MimeTypes.AUDIO_AAC));
        assertEquals(0, PrimingEncoderFactory.primingSamples(
                "c2.sec.aac.encoder", MimeTypes.AUDIO_AAC));
        assertEquals("and the old encoder making something else", 0,
                PrimingEncoderFactory.primingSamples("OMX.google.aac.encoder",
                        MimeTypes.AUDIO_AMR_NB));
    }

    /** The old platform encoder's output format says its priming, which the muxer then removes. */
    @Test
    public void thePrimedEncodersFormatSaysItsPriming() throws ExportException {
        Codec.EncoderFactory delegate = mock(Codec.EncoderFactory.class);
        Codec platform = codec("OMX.google.aac.encoder", AAC);
        when(delegate.createForAudioEncoding(any(), any())).thenReturn(platform);

        Codec made = new PrimingEncoderFactory(delegate).createForAudioEncoding(AAC, null);

        Format output = made.getOutputFormat();
        assertEquals(2048, output.encoderDelay);
        assertEquals("and is otherwise the encoder's own", 48_000, output.sampleRate);
        assertEquals("OMX.google.aac.encoder", made.getName());
    }

    /** Another encoder is handed back as it was made. */
    @Test
    public void anotherEncoderIsHandedBackUntouched() throws ExportException {
        Codec.EncoderFactory delegate = mock(Codec.EncoderFactory.class);
        Codec codec2 = codec("c2.android.aac.encoder", AAC);
        when(delegate.createForAudioEncoding(any(), any())).thenReturn(codec2);

        assertSame(codec2, new PrimingEncoderFactory(delegate).createForAudioEncoding(AAC, null));
    }

    /** A delay the encoder says itself is kept, and a format not yet known stays unknown. */
    @Test
    public void aDelayTheEncoderSaysIsKept() throws ExportException {
        Codec saysItsOwn = codec("OMX.google.aac.encoder",
                AAC.buildUpon().setEncoderDelay(1024).build());
        assertEquals(1024,
                new PrimingEncoderFactory.PrimedCodec(saysItsOwn, 2048).getOutputFormat()
                        .encoderDelay);

        Codec notYet = codec("OMX.google.aac.encoder", null);
        assertNull(new PrimingEncoderFactory.PrimedCodec(notYet, 2048).getOutputFormat());
    }

    /** Video encoders come from the factory as they are. */
    @Test
    public void videoEncodersAreTheFactorys() throws ExportException {
        Codec.EncoderFactory delegate = mock(Codec.EncoderFactory.class);
        Codec video = codec("c2.android.avc.encoder", null);
        when(delegate.createForVideoEncoding(any(), any())).thenReturn(video);
        when(delegate.videoNeedsEncoding()).thenReturn(true);

        PrimingEncoderFactory factory = new PrimingEncoderFactory(delegate);
        assertSame(video, factory.createForVideoEncoding(AAC, null));
        assertTrue(factory.videoNeedsEncoding());
    }

    private static Codec codec(String name, Format outputFormat) throws ExportException {
        Codec codec = mock(Codec.class);
        when(codec.getName()).thenReturn(name);
        when(codec.getOutputFormat()).thenReturn(outputFormat);
        return codec;
    }
}
