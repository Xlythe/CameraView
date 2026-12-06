package com.xlythe.view.camera.edit;

import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * A recording's motion measured from its own frames, for steadying one that has no motion
 * track: each frame of a clip is decoded, shrunk, and compared with the one before by
 * {@link FrameShake}. Frames are in the picture as the file stores it, before any turn a player
 * gives it.
 */
@RequiresApi(23)
final class MeasuredMotion {
    private static final String TAG = MeasuredMotion.class.getSimpleName();

    /** How long to wait for the decoder at each step, in µs. */
    private static final long TIMEOUT_US = 10_000;

    /** How many waits in a row with nothing from the decoder end the clip: two seconds. */
    private static final int MAX_IDLE_WAITS = 200;

    /** When each frame of the clip is shown, on the movie's clock, from its first frame, rising. */
    @NonNull final long[] frameTimesUs;

    /**
     * How the picture moved from each frame to the next, as {@link FrameShake#measure} says, in
     * the stored picture's pixels, or null where it could not be measured: one fewer than the
     * frames.
     */
    @NonNull final double[][] motions;

    /** The stored picture's width, in pixels. */
    final int width;

    /** The stored picture's height, in pixels. */
    final int height;

    /** How far a player turns the stored picture clockwise to show it upright, in degrees. */
    final int rotation;

    @VisibleForTesting
    MeasuredMotion(@NonNull long[] frameTimesUs, @NonNull double[][] motions, int width,
            int height, int rotation) {
        this.frameTimesUs = frameTimesUs;
        this.motions = motions;
        this.width = width;
        this.height = height;
        this.rotation = rotation;
    }

    /**
     * Decodes a clip of a recording and measures its motion, or returns null where it cannot be
     * decoded here.
     *
     * @param startUs where the clip starts, on the movie's clock from its first frame
     * @param endUs where it ends, or {@link Long#MAX_VALUE} for the end of the recording
     */
    @WorkerThread
    @Nullable
    static MeasuredMotion read(@NonNull File file, long startUs, long endUs) {
        int rotation = rotationOf(file);
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        try {
            extractor.setDataSource(file.getAbsolutePath());
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                String mime = candidate.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    extractor.selectTrack(i);
                    format = candidate;
                    break;
                }
            }
            if (format == null) {
                return null;
            }
            // The extractor's clock starts wherever the file's edit puts the first frame, so it
            // is lined up with the movie's by the earliest of the first frames it shows.
            long first = Long.MAX_VALUE;
            for (int i = 0; i < 16 && extractor.getSampleTime() >= 0; i++) {
                first = Math.min(first, extractor.getSampleTime());
                extractor.advance();
            }
            long offsetUs = first == Long.MAX_VALUE ? 0 : first;
            long fromUs = startUs + offsetUs;
            long untilUs = endUs == Long.MAX_VALUE ? Long.MAX_VALUE : endUs + offsetUs;
            extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            decoder.configure(format, null, null, 0);
            decoder.start();

            List<Long> times = new ArrayList<>();
            List<double[]> motions = new ArrayList<>();
            float[] previous = null;
            int[] size = new int[2];
            int width = 0;
            int height = 0;
            byte[] luma = null;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            int idle = 0;
            while (!outputDone && idle < MAX_IDLE_WAITS) {
                if (!inputDone) {
                    int input = decoder.dequeueInputBuffer(TIMEOUT_US);
                    if (input >= 0) {
                        ByteBuffer buffer = decoder.getInputBuffer(input);
                        int sampleSize = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                        long time = extractor.getSampleTime();
                        // A second past the end, for frames shown before ones decoded after.
                        if (sampleSize < 0 || (untilUs != Long.MAX_VALUE
                                && time > untilUs + 1_000_000)) {
                            decoder.queueInputBuffer(input, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            decoder.queueInputBuffer(input, 0, sampleSize, time, 0);
                            extractor.advance();
                        }
                    }
                }
                int output = decoder.dequeueOutputBuffer(info, TIMEOUT_US);
                if (output < 0) {
                    idle++;
                    continue;
                }
                idle = 0;
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outputDone = true;
                }
                long time = info.presentationTimeUs;
                if (info.size > 0 && time >= fromUs && time <= untilUs) {
                    Image image = decoder.getOutputImage(output);
                    if (image != null) {
                        Rect crop = image.getCropRect();
                        width = crop.width();
                        height = crop.height();
                        int step = step(width, height);
                        int sampledWidth = width / step;
                        int sampledHeight = height / step;
                        if (luma == null || luma.length < sampledWidth * sampledHeight) {
                            luma = new byte[sampledWidth * sampledHeight];
                        }
                        copyLuma(image, luma, step);
                        image.close();
                        float[] shrunk = FrameShake.shrink(luma, sampledWidth, sampledHeight,
                                sampledWidth, size);
                        if (previous != null) {
                            double[] motion = FrameShake.measure(previous, shrunk, size[0],
                                    size[1]);
                            motions.add(motion == null ? null
                                    : toStoredPixels(motion, width / (double) size[0]));
                        }
                        previous = shrunk;
                        times.add(time - offsetUs);
                    }
                }
                decoder.releaseOutputBuffer(output, false);
            }
            long[] frameTimes = new long[times.size()];
            for (int i = 0; i < frameTimes.length; i++) {
                frameTimes[i] = times.get(i);
            }
            return new MeasuredMotion(frameTimes, motions.toArray(new double[0][]), width,
                    height, rotation);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to measure the motion in " + file, e);
            return null;
        } finally {
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (RuntimeException e) {
                    // Already stopped by the failure that got here.
                }
                decoder.release();
            }
            extractor.release();
        }
    }

    /** A measured motion in the stored picture's pixels: its shift scaled, its roll as it is. */
    @VisibleForTesting
    @NonNull
    static double[] toStoredPixels(@NonNull double[] motion, double scale) {
        return new double[] {motion[0] * scale, motion[1] * scale, motion[2], motion[3]};
    }

    /**
     * Every how many pixels a frame is sampled, along rows and down columns, to read no more than
     * twice what {@link FrameShake} shrinks it to: the rest would only be averaged away.
     */
    @VisibleForTesting
    static int step(int width, int height) {
        return Math.max(1, Math.max(width, height) / (2 * FrameShake.WORKING_SIZE));
    }

    /**
     * Copies a frame's brightness at every step-th pixel each way, without the padding a decoder
     * can leave around it.
     */
    private static void copyLuma(@NonNull Image image, @NonNull byte[] luma, int step) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        Rect crop = image.getCropRect();
        int width = crop.width() / step;
        int height = crop.height() / step;
        for (int y = 0; y < height; y++) {
            int row = (crop.top + y * step) * rowStride + crop.left * pixelStride;
            for (int x = 0; x < width; x++) {
                luma[y * width + x] = buffer.get(row + x * step * pixelStride);
            }
        }
    }

    /** How far a player turns a recording clockwise to show it upright, or 0 if unknown. */
    private static int rotationOf(@NonNull File file) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            String rotation = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            return rotation == null ? 0 : Integer.parseInt(rotation);
        } catch (RuntimeException e) {
            return 0;
        } finally {
            try {
                retriever.release();
            } catch (IOException | RuntimeException e) {
                // Released already, or never set up.
            }
        }
    }
}
