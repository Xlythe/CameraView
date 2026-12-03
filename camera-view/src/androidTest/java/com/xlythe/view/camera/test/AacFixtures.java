package com.xlythe.view.camera.test;

import static org.junit.Assert.assertTrue;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Encodes PCM into an AAC track in an MP4, the way a recording holds its sound. */
public final class AacFixtures {
    private AacFixtures() {}

    /** Encodes little-endian 16-bit PCM, from bytes[pcmOffset] for pcmLength bytes, into an MP4. */
    public static void encode(byte[] bytes, int pcmOffset, int pcmLength, int rate, int channels,
            File mp4) throws IOException {
        assertTrue("no samples to encode", pcmLength > 0);
        int dataStart = pcmOffset;
        int dataLength = pcmLength;
        MediaFormat format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels);
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 96_000);
        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoder.start();
        MediaMuxer muxer = new MediaMuxer(mp4.getAbsolutePath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int track = -1;
        int offset = 0;
        boolean inputDone = false;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            while (true) {
                if (!inputDone) {
                    int index = encoder.dequeueInputBuffer(10_000);
                    if (index >= 0) {
                        ByteBuffer input = encoder.getInputBuffer(index);
                        int length = Math.min(input.remaining(), dataLength - offset);
                        long timeUs = offset / 2 / channels * 1_000_000L / rate;
                        if (length <= 0) {
                            encoder.queueInputBuffer(index, 0, 0, timeUs,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            input.put(bytes, dataStart + offset, length);
                            encoder.queueInputBuffer(index, 0, length, timeUs, 0);
                            offset += length;
                        }
                    }
                }
                int index = encoder.dequeueOutputBuffer(info, 10_000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                } else if (index >= 0) {
                    ByteBuffer output = encoder.getOutputBuffer(index);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0
                            && track >= 0) {
                        muxer.writeSampleData(track, output, info);
                    }
                    encoder.releaseOutputBuffer(index, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break;
                    }
                }
            }
        } finally {
            encoder.stop();
            encoder.release();
            if (track >= 0) {
                muxer.stop();
            }
            muxer.release();
        }
    }
}
