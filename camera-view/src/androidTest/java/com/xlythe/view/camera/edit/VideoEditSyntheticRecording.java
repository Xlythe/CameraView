package com.xlythe.view.camera.edit;

import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;

/**
 * Recordings made on the device under test with its own encoder: grey, with a white bar along
 * the bottom that steps 4 pixels right each frame, starting a step in, as the AV1 recordings in
 * the test assets do. Nothing is filmed, so they hold nothing of the room a device sits in.
 */
final class VideoEditSyntheticRecording {
    private static final String TAG = "VideoEditKeyframes";

    /** How long to wait for the codec each time, in microseconds. */
    private static final long TIMEOUT_US = 10_000;
    /** The grey, as luma in the encoder's usual limited range, and the bar's white. */
    private static final byte GREY = (byte) 71;
    private static final byte WHITE = (byte) 235;
    /** Chroma with no colour. */
    private static final byte NEUTRAL = (byte) 128;
    /** Where the bar runs, in rows of the recording, and how far it steps each frame. */
    private static final int BAR_TOP = 340;
    private static final int BAR_STEP = 4;

    private VideoEditSyntheticRecording() {}

    /**
     * Writes a recording of a size and length with the device's own encoder for a type, saying
     * to turn it clockwise by a rotation to show it upright.
     *
     * @return whether it was written; false if the device has no encoder for the type
     */
    static boolean write(@NonNull File file, @NonNull String mime, int width, int height,
            int fps, int frames, int rotation) throws IOException {
        return write(file, mime, width, height, fps, frames, rotation, false);
    }

    /**
     * Writes a recording as {@link #write(File, String, int, int, int, int, int)} does, or, when
     * {@code noisy}, one whose grey is speckled with fresh noise every frame, which no encoder
     * can squeeze below the bit rate it is given, so an encoder's rate shows in its file.
     */
    static boolean write(@NonNull File file, @NonNull String mime, int width, int height,
            int fps, int frames, int rotation, boolean noisy) throws IOException {
        MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        String name = new MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .findEncoderForFormat(format);
        if (name == null) {
            Log.i(TAG, "No encoder for " + mime + " at " + width + "x" + height);
            return false;
        }
        Log.i(TAG, "Writing " + file.getName() + " with " + name);
        MediaCodec codec = MediaCodec.createByCodecName(name);
        MediaMuxer muxer = new MediaMuxer(file.getPath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        muxer.setOrientationHint(rotation);
        int track = -1;
        boolean muxing = false;
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int queued = 0;
            boolean inputDone = false;
            while (true) {
                if (!inputDone) {
                    int in = codec.dequeueInputBuffer(TIMEOUT_US);
                    if (in >= 0) {
                        long timeUs = Math.round(queued * 1_000_000.0 / fps);
                        if (queued == frames) {
                            codec.queueInputBuffer(in, 0, 0, timeUs,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            ByteBuffer buffer = codec.getInputBuffer(in);
                            int size = buffer == null ? 0 : buffer.capacity();
                            Image image = codec.getInputImage(in);
                            if (image == null) {
                                throw new IOException(name + " gave no input image");
                            }
                            draw(image, queued, noisy);
                            codec.queueInputBuffer(in, 0, size, timeUs, 0);
                            queued++;
                        }
                    }
                }
                int out = codec.dequeueOutputBuffer(info, TIMEOUT_US);
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                    muxing = true;
                } else if (out >= 0) {
                    ByteBuffer data = codec.getOutputBuffer(out);
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (data != null && info.size > 0 && !config && muxing) {
                        data.position(info.offset);
                        data.limit(info.offset + info.size);
                        muxer.writeSampleData(track, data, info);
                    }
                    codec.releaseOutputBuffer(out, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break;
                    }
                }
            }
        } finally {
            codec.stop();
            codec.release();
            if (muxing) {
                muxer.stop();
            }
            muxer.release();
        }
        return true;
    }

    /** Draws frame n: grey, speckled when noisy, with the bar at 4(n + 1) pixels across. */
    private static void draw(@NonNull Image image, int n, boolean noisy) {
        Rect crop = image.getCropRect();
        int width = crop.width();
        int height = crop.height();
        Image.Plane luma = image.getPlanes()[0];
        byte[] grey = new byte[width];
        Arrays.fill(grey, GREY);
        byte[] barred = grey.clone();
        int barLeft = (n + 1) * BAR_STEP;
        for (int x = barLeft; x < barLeft + BAR_STEP && x < width; x++) {
            barred[x] = WHITE;
        }
        Random noise = new Random(n);
        byte[] speckled = new byte[width];
        for (int y = 0; y < height; y++) {
            boolean bar = y >= BAR_TOP && y < BAR_TOP + 20;
            byte[] row = bar ? barred : grey;
            if (noisy) {
                for (int x = 0; x < width; x++) {
                    speckled[x] = (byte) Math.max(16,
                            Math.min(235, (row[x] & 0xFF) + noise.nextInt(64) - 32));
                }
                row = speckled;
            }
            putRow(luma, crop.left, crop.top + y, row);
        }
        byte[] neutral = new byte[width / 2];
        Arrays.fill(neutral, NEUTRAL);
        for (int plane = 1; plane <= 2; plane++) {
            for (int y = 0; y < height / 2; y++) {
                putRow(image.getPlanes()[plane], crop.left / 2, crop.top / 2 + y, neutral);
            }
        }
    }

    /** Writes a row of samples to a plane, whatever its strides. */
    private static void putRow(@NonNull Image.Plane plane, int left, int row,
            @NonNull byte[] samples) {
        ByteBuffer buffer = plane.getBuffer();
        int start = row * plane.getRowStride() + left * plane.getPixelStride();
        if (plane.getPixelStride() == 1) {
            buffer.position(start);
            buffer.put(samples);
            return;
        }
        for (int x = 0; x < samples.length; x++) {
            int at = start + x * plane.getPixelStride();
            if (at < buffer.limit()) {
                buffer.put(at, samples[x]);
            }
        }
    }

    /**
     * Whether the device's first decoder for a recording's video, the one an export takes,
     * decodes its first frames in this process, or why not.
     *
     * @return null if it does, or what went wrong
     */
    @Nullable
    static String whyNotDecodable(@NonNull File file) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        extractor.setDataSource(file.getPath());
        MediaFormat format = null;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                extractor.selectTrack(i);
                format = extractor.getTrackFormat(i);
                break;
            }
        }
        if (format == null) {
            extractor.release();
            // As AV1 in MP4 is to the platform's extractor before Android 10.
            return "no video track the platform reads in " + file.getName();
        }
        // Without the frame rate, which some releases refuse to match on.
        MediaFormat match = MediaFormat.createVideoFormat(
                format.getString(MediaFormat.KEY_MIME), format.getInteger(MediaFormat.KEY_WIDTH),
                format.getInteger(MediaFormat.KEY_HEIGHT));
        String name = new MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .findDecoderForFormat(match);
        if (name == null) {
            extractor.release();
            return "no decoder for " + match.getString(MediaFormat.KEY_MIME);
        }
        MediaCodec codec = null;
        try {
            codec = MediaCodec.createByCodecName(name);
            codec.configure(format, null, null, 0);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline) {
                int in = codec.dequeueInputBuffer(TIMEOUT_US);
                if (in >= 0) {
                    ByteBuffer buffer = codec.getInputBuffer(in);
                    int size = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                    if (size < 0) {
                        codec.queueInputBuffer(in, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    } else {
                        codec.queueInputBuffer(in, 0, size, extractor.getSampleTime(), 0);
                        extractor.advance();
                    }
                }
                int out = codec.dequeueOutputBuffer(info, TIMEOUT_US);
                if (out >= 0) {
                    codec.releaseOutputBuffer(out, false);
                    return null;
                }
            }
            return name + " gave no frame in 3 s";
        } catch (RuntimeException e) {
            Log.i(TAG, name + " cannot decode " + file.getName(), e);
            return name + " failed: " + e;
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (RuntimeException e) {
                    // Already failed; it is released below either way.
                }
                codec.release();
            }
            extractor.release();
        }
    }
}
