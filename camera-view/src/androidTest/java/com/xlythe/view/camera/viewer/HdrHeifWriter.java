package com.xlythe.view.camera.viewer;

import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Writes a large 10-bit BT.2020 HLG or PQ HEIC with the platform's own encoders, as a phone's
 * camera does: an HEVC Main 10 encoder codes the picture as 512 x 512 tiles, one intra frame
 * each, and MediaMuxer files them as a HEIF grid. No gain map; the pixels are HDR themselves.
 * MediaMuxer leaves the picture's colour out, so {@link HeifColour} adds it.
 *
 * <p>The picture: a band of R'G'B' 0.9 across the top eighth; below it four quarters, red
 * (0.7, 0.2, 0.2) top left, green top right, blue bottom left and yellow bottom right; and a
 * smooth ramp of up to 0.15 added across and 0.1 down everywhere, so that a seam between tiles
 * shows as a step in it.</p>
 */
@RequiresApi(33)
final class HdrHeifWriter {
    private static final String TAG = "HdrHeifWriter";

    /** The side of each coded tile. */
    static final int TILE = 512;

    /** Each tile's frame duration, as the encoder is told frames are spaced. */
    private static final long FRAME_MICROS = 33_333;

    private HdrHeifWriter() {}

    /** The R'G'B' of the picture at a pixel, for a picture of a size. */
    @NonNull
    static float[] rgb(int x, int y, int width, int height) {
        float ramp = 0.15f * x / width + 0.1f * y / height;
        if (y < height / 8) {
            return new float[] {0.9f, 0.9f, 0.9f};
        }
        boolean right = x >= width / 2;
        boolean bottom = y >= (height / 8) + (height - height / 8) / 2;
        float[] c;
        if (!right && !bottom) {
            c = new float[] {0.7f, 0.2f, 0.2f};
        } else if (right && !bottom) {
            c = new float[] {0.2f, 0.7f, 0.2f};
        } else if (!right) {
            c = new float[] {0.2f, 0.2f, 0.7f};
        } else {
            c = new float[] {0.7f, 0.7f, 0.2f};
        }
        return new float[] {c[0] + ramp, c[1] + ramp, c[2] + ramp};
    }

    /**
     * Writes the picture, with both of {@link HeifColour}'s colour boxes.
     *
     * @param transfer {@link MediaFormat#COLOR_TRANSFER_HLG} or
     *     {@link MediaFormat#COLOR_TRANSFER_ST2084}
     * @return the encoder used
     */
    @NonNull
    static String write(@NonNull File file, int width, int height, int transfer)
            throws IOException {
        return write(file, width, height, transfer, HeifColour.Boxes.BOTH);
    }

    /**
     * Writes the picture with some of {@link HeifColour}'s colour boxes.
     *
     * @return the encoder used
     */
    @NonNull
    static String write(@NonNull File file, int width, int height, int transfer,
            @NonNull HeifColour.Boxes boxes) throws IOException {
        if (width % TILE != 0 || height % TILE != 0) {
            throw new IllegalArgumentException("A whole number of tiles, please");
        }
        String name = encoder();
        if (name == null) {
            throw new IOException("No HEVC encoder takes 10-bit P010 input here");
        }
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC,
                TILE, TILE);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010);
        format.setInteger(MediaFormat.KEY_PROFILE,
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10);
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, transfer);
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 12_000_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0);
        MediaCodec codec = MediaCodec.createByCodecName(name);
        MediaMuxer muxer = null;
        int columns = width / TILE;
        int rows = height / TILE;
        int tiles = columns * rows;
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            muxer = new MediaMuxer(file.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_HEIF);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int queued = 0;
            int written = 0;
            int track = -1;
            long deadline = System.currentTimeMillis() + 120_000;
            while (written < tiles) {
                if (System.currentTimeMillis() > deadline) {
                    throw new IOException("Encoding timed out at tile " + written);
                }
                if (queued < tiles) {
                    int input = codec.dequeueInputBuffer(5_000);
                    if (input >= 0) {
                        Image image = codec.getInputImage(input);
                        if (image == null) {
                            throw new IOException("The encoder gave no input image");
                        }
                        fill(image, (queued % columns) * TILE, (queued / columns) * TILE,
                                width, height);
                        codec.queueInputBuffer(input, 0, inputSize(image), queued * FRAME_MICROS,
                                queued == tiles - 1 ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                        queued++;
                    }
                }
                int output = codec.dequeueOutputBuffer(info, 5_000);
                if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat coded = codec.getOutputFormat();
                    MediaFormat grid = new MediaFormat();
                    grid.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_IMAGE_ANDROID_HEIC);
                    grid.setInteger(MediaFormat.KEY_WIDTH, width);
                    grid.setInteger(MediaFormat.KEY_HEIGHT, height);
                    grid.setInteger(MediaFormat.KEY_TILE_WIDTH, TILE);
                    grid.setInteger(MediaFormat.KEY_TILE_HEIGHT, TILE);
                    grid.setInteger(MediaFormat.KEY_GRID_ROWS, rows);
                    grid.setInteger(MediaFormat.KEY_GRID_COLUMNS, columns);
                    grid.setByteBuffer("csd-0", coded.getByteBuffer("csd-0"));
                    grid.setInteger(MediaFormat.KEY_COLOR_STANDARD,
                            MediaFormat.COLOR_STANDARD_BT2020);
                    grid.setInteger(MediaFormat.KEY_COLOR_TRANSFER, transfer);
                    grid.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
                    Log.i(TAG, "coded " + coded + "; filed as " + grid);
                    track = muxer.addTrack(grid);
                    muxer.start();
                } else if (output >= 0) {
                    ByteBuffer data = codec.getOutputBuffer(output);
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (!config && info.size > 0 && data != null && track >= 0) {
                        info.presentationTimeUs = written * FRAME_MICROS;
                        muxer.writeSampleData(track, data, info);
                        written++;
                    }
                    codec.releaseOutputBuffer(output, false);
                }
            }
        } finally {
            codec.stop();
            codec.release();
            if (muxer != null) {
                muxer.stop();
                muxer.release();
            }
        }
        HeifColour.tag(file, transfer == MediaFormat.COLOR_TRANSFER_HLG
                ? HeifColour.TRANSFER_HLG : HeifColour.TRANSFER_PQ, boxes);
        return name;
    }

    /** An HEVC encoder that codes Main 10 from P010 buffers, hardware first. */
    @Nullable
    static String encoder() {
        String found = null;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .getCodecInfos()) {
            if (!info.isEncoder() || !Arrays.asList(info.getSupportedTypes())
                    .contains(MediaFormat.MIMETYPE_VIDEO_HEVC)) {
                continue;
            }
            MediaCodecInfo.CodecCapabilities capabilities =
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC);
            boolean main10 = false;
            for (MediaCodecInfo.CodecProfileLevel level : capabilities.profileLevels) {
                main10 |= level.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10;
            }
            boolean p010 = false;
            for (int color : capabilities.colorFormats) {
                p010 |= color == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010;
            }
            Log.i(TAG, info.getName() + ": Main 10 " + main10 + ", P010 " + p010
                    + ", colour formats " + Arrays.toString(capabilities.colorFormats));
            if (main10 && p010 && (found == null || info.isHardwareAccelerated())) {
                found = info.getName();
            }
        }
        return found;
    }

    /** Fills a P010 input image with the tile whose top left is at x, y. */
    private static void fill(@NonNull Image image, int left, int top, int width, int height) {
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yPlane = planes[0].getBuffer().order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer uPlane = planes[1].getBuffer().order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer vPlane = planes[2].getBuffer().order(ByteOrder.LITTLE_ENDIAN);
        int yRow = planes[0].getRowStride();
        int yPixel = planes[0].getPixelStride();
        int uRow = planes[1].getRowStride();
        int uPixel = planes[1].getPixelStride();
        int vRow = planes[2].getRowStride();
        int vPixel = planes[2].getPixelStride();
        for (int y = 0; y < TILE; y += 2) {
            for (int x = 0; x < TILE; x += 2) {
                float cbSum = 0;
                float crSum = 0;
                for (int dy = 0; dy < 2; dy++) {
                    for (int dx = 0; dx < 2; dx++) {
                        float[] c = rgb(left + x + dx, top + y + dy, width, height);
                        float luma = 0.2627f * c[0] + 0.6780f * c[1] + 0.0593f * c[2];
                        cbSum += (c[2] - luma) / 1.8814f;
                        crSum += (c[0] - luma) / 1.4746f;
                        int code = Math.round(64 + 876 * luma);
                        yPlane.putShort((y + dy) * yRow + (x + dx) * yPixel, (short) (code << 6));
                    }
                }
                int cb = Math.round(512 + 896 * cbSum / 4);
                int cr = Math.round(512 + 896 * crSum / 4);
                uPlane.putShort((y / 2) * uRow + (x / 2) * uPixel, (short) (cb << 6));
                vPlane.putShort((y / 2) * vRow + (x / 2) * vPixel, (short) (cr << 6));
            }
        }
    }

    /** How many bytes of the input buffer the image covers. */
    private static int inputSize(@NonNull Image image) {
        Image.Plane[] planes = image.getPlanes();
        return planes[0].getRowStride() * TILE + planes[1].getRowStride() * TILE / 2;
    }
}
