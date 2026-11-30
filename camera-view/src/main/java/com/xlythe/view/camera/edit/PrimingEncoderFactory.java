package com.xlythe.view.camera.edit;

import android.media.MediaCodec;
import android.media.metrics.LogSessionId;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ExperimentalApi;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.transformer.Codec;
import androidx.media3.transformer.ExportException;

import java.nio.ByteBuffer;

/**
 * Makes encoders as another factory does, and has an AAC encoder that does not account for its
 * own priming say how long it is.
 *
 * <p>An AAC encoder puts priming samples ahead of the sound it was given. Media3's muxer moves
 * the track back by {@link Format#encoderDelay} to make up for them, but media3 never reads the
 * delay a codec reports, so it is always 0. The platform's software encoder before Android 10
 * starts its priming at the first timestamp, and re-encoded sound came out about 42 ms behind the
 * picture: 2048 samples at 48 kHz. The encoders since then place their output themselves, and
 * are left alone.</p>
 */
@RequiresApi(23)
@OptIn(markerClass = {UnstableApi.class, ExperimentalApi.class})
final class PrimingEncoderFactory implements Codec.EncoderFactory {
    /** The platform's software AAC encoder before Android 10, which ignores its own priming. */
    @VisibleForTesting
    static final String PLATFORM_AAC_ENCODER = "OMX.google.aac.encoder";
    /** How many samples that encoder primes with, per channel. */
    @VisibleForTesting
    static final int PLATFORM_AAC_PRIMING_SAMPLES = 2048;

    /** The factory the encoders come from. */
    private final Codec.EncoderFactory mFactory;

    PrimingEncoderFactory(@NonNull Codec.EncoderFactory factory) {
        mFactory = factory;
    }

    @NonNull
    @Override
    public Codec createForAudioEncoding(@NonNull Format format,
            @Nullable LogSessionId logSessionId) throws ExportException {
        Codec codec = mFactory.createForAudioEncoding(format, logSessionId);
        int priming = primingSamples(codec.getName(), format.sampleMimeType);
        return priming > 0 ? new PrimedCodec(codec, priming) : codec;
    }

    @NonNull
    @Override
    public Codec createForVideoEncoding(@NonNull Format format,
            @Nullable LogSessionId logSessionId) throws ExportException {
        return mFactory.createForVideoEncoding(format, logSessionId);
    }

    @Override
    public boolean isVideoFormatSupported(@NonNull Format format) {
        return mFactory.isVideoFormatSupported(format);
    }

    @Override
    public boolean audioNeedsEncoding() {
        return mFactory.audioNeedsEncoding();
    }

    @Override
    public boolean videoNeedsEncoding() {
        return mFactory.videoNeedsEncoding();
    }

    /**
     * How many priming samples an encoder puts ahead of its sound without accounting for them,
     * or 0 when it accounts for them itself or adds none.
     */
    @VisibleForTesting
    static int primingSamples(@NonNull String codecName, @Nullable String mimeType) {
        return PLATFORM_AAC_ENCODER.equals(codecName) && MimeTypes.AUDIO_AAC.equals(mimeType)
                ? PLATFORM_AAC_PRIMING_SAMPLES : 0;
    }

    /** An encoder whose output format says how many priming samples it adds. */
    @VisibleForTesting
    static final class PrimedCodec implements Codec {
        /** The encoder that does the work. */
        private final Codec mCodec;
        /** How many priming samples it adds, per channel. */
        private final int mPrimingSamples;

        PrimedCodec(@NonNull Codec codec, int primingSamples) {
            mCodec = codec;
            mPrimingSamples = primingSamples;
        }

        /** The encoder's output format, with its priming said, unless it says one itself. */
        @Nullable
        @Override
        public Format getOutputFormat() throws ExportException {
            Format format = mCodec.getOutputFormat();
            if (format == null || format.encoderDelay > 0) {
                return format;
            }
            return format.buildUpon().setEncoderDelay(mPrimingSamples).build();
        }

        @NonNull
        @Override
        public Format getConfigurationFormat() {
            return mCodec.getConfigurationFormat();
        }

        @NonNull
        @Override
        public String getName() {
            return mCodec.getName();
        }

        @Override
        public Surface getInputSurface() {
            return mCodec.getInputSurface();
        }

        @Override
        public int getMaxPendingFrameCount() {
            return mCodec.getMaxPendingFrameCount();
        }

        @Override
        public boolean maybeDequeueInputBuffer(@NonNull DecoderInputBuffer inputBuffer)
                throws ExportException {
            return mCodec.maybeDequeueInputBuffer(inputBuffer);
        }

        @Override
        public void queueInputBuffer(@NonNull DecoderInputBuffer inputBuffer)
                throws ExportException {
            mCodec.queueInputBuffer(inputBuffer);
        }

        @Override
        public void signalEndOfInputStream() throws ExportException {
            mCodec.signalEndOfInputStream();
        }

        @Nullable
        @Override
        public Format getInputFormat() throws ExportException {
            return mCodec.getInputFormat();
        }

        @Nullable
        @Override
        public ByteBuffer getOutputBuffer() throws ExportException {
            return mCodec.getOutputBuffer();
        }

        @Nullable
        @Override
        public MediaCodec.BufferInfo getOutputBufferInfo() throws ExportException {
            return mCodec.getOutputBufferInfo();
        }

        @Override
        public void releaseOutputBuffer(boolean render) throws ExportException {
            mCodec.releaseOutputBuffer(render);
        }

        @Override
        public void releaseOutputBuffer(long renderPresentationTimeUs) throws ExportException {
            mCodec.releaseOutputBuffer(renderPresentationTimeUs);
        }

        @Override
        public boolean isEnded() {
            return mCodec.isEnded();
        }

        @Override
        public void release() {
            mCodec.release();
        }
    }
}
