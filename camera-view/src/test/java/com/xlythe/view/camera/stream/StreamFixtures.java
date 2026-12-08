package com.xlythe.view.camera.stream;

import android.media.MediaCodecInfo;
import android.media.MediaFormat;

import org.robolectric.shadows.MediaCodecInfoBuilder;
import org.robolectric.shadows.ShadowMediaCodec;
import org.robolectric.shadows.ShadowMediaCodecList;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/** A video stream's bytes as the recorder writes them, and a decoder to play them, for tests. */
public final class StreamFixtures {
    private StreamFixtures() {}

    /** The header a recorder writes first, describing an upright video of this size. */
    public static byte[] header(int width, int height) {
        return framed(new VideoFrame.Builder(VideoFrame.Type.HEADER)
                .width(width)
                .height(height)
                .orientation(0)
                .flipped(false)
                .bitRate(1_000_000)
                .frameRate(30)
                .iframeInterval(1)
                .build());
    }

    /** A data frame of this many bytes, with the encoder's buffer flags. */
    public static byte[] frame(int size, int flags) {
        return framed(new VideoFrame.Builder(VideoFrame.Type.DATA)
                .data(new byte[size])
                .presentationTimeUs(0)
                .flags(flags)
                .build());
    }

    /**
     * Lists an H.264 decoder that passes its input through: the bytes in are the bytes out, which
     * is all a player needs of it.
     */
    public static void listDecoder(String name, boolean softwareOnly) {
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
                .setName(name)
                .setIsEncoder(false)
                .setIsSoftwareOnly(softwareOnly)
                .setIsHardwareAccelerated(!softwareOnly)
                .setIsVendor(!softwareOnly)
                .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(MediaFormat.createVideoFormat(
                                MediaFormat.MIMETYPE_VIDEO_AVC, 640, 480))
                        .setIsEncoder(false)
                        .setColorFormats(new int[] {
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                        })
                        .build())
                .build());
        ShadowMediaCodec.addDecoder(name, new ShadowMediaCodec.CodecConfig(
                4096 /* inputBufferSize */, 4096 /* outputBufferSize */,
                (in, out) -> out.put(in)));
    }

    /** The wire format: the frame, prefixed with its length. */
    private static byte[] framed(VideoFrame frame) {
        byte[] bytes = frame.asBytes();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            out.write(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
            out.write(bytes);
        } catch (IOException error) {
            throw new AssertionError(error);
        }
        return out.toByteArray();
    }
}
