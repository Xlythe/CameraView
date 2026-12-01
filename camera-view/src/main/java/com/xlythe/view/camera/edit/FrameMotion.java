package com.xlythe.view.camera.edit;

import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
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
 * Measures how a recording's picture moves from frame to frame, for {@link MotionSync} to match
 * the gyroscope against: a stretch of the recording is decoded, each frame's brightness shrunk to
 * a small square, and consecutive squares compared by phase correlation.
 *
 * <p>The stretch is the {@link #WINDOW_US} in which the gyroscope says the camera moved most,
 * since a still camera shows nothing to match. Frames are in the picture as the file stores it,
 * before any turn a player gives it, as the gyroscope's axes are.</p>
 */
@RequiresApi(23)
final class FrameMotion {
    private static final String TAG = FrameMotion.class.getSimpleName();

    /** How long a stretch is measured: 8 seconds of the movie. */
    static final long WINDOW_US = 8_000_000;

    /** The side of the square each frame is shrunk to. */
    private static final int SIZE = 128;

    /** How long to wait for the decoder at each step, in µs. */
    private static final long TIMEOUT_US = 10_000;

    /** How many waits in a row with nothing from the decoder end the stretch: two seconds. */
    private static final int MAX_IDLE_WAITS = 200;

    /** When each measured frame is shown, on the movie's clock, rising. */
    @NonNull final long[] frameTimesUs;

    /** How far the content moved from each measured frame to the next, in the file's pixels. */
    @NonNull final double[][] shifts;

    private FrameMotion(@NonNull long[] frameTimesUs, @NonNull double[][] shifts) {
        this.frameTimesUs = frameTimesUs;
        this.shifts = shifts;
    }

    /**
     * Where the stretch to measure starts: the frame, at or after the clip's start, from which
     * the gyroscope's readings over the next {@link #WINDOW_US} turn the most.
     *
     * @param rates each reading's turn, in radians a second
     */
    @VisibleForTesting
    static long windowStartUs(@NonNull long[] gyroscopeTimesUs, @NonNull double[][] rates,
            @NonNull long[] frameTimesUs, long clipStartUs) {
        // How much the camera turned up to each reading, so any stretch is a difference.
        double[] turned = new double[gyroscopeTimesUs.length];
        for (int i = 1; i < turned.length; i++) {
            double[] r = rates[i];
            turned[i] = turned[i - 1] + Math.sqrt(r[0] * r[0] + r[1] * r[1] + r[2] * r[2])
                    * (gyroscopeTimesUs[i] - gyroscopeTimesUs[i - 1]) / 1e6;
        }
        long best = clipStartUs;
        double most = -1;
        for (long start : frameTimesUs) {
            if (start < clipStartUs) {
                continue;
            }
            double amount = turnedAt(gyroscopeTimesUs, turned, start + WINDOW_US)
                    - turnedAt(gyroscopeTimesUs, turned, start);
            if (amount > most + 1e-9) {
                most = amount;
                best = start;
            }
        }
        return best;
    }

    private static double turnedAt(@NonNull long[] timesUs, @NonNull double[] turned, long atUs) {
        int i = 0;
        while (i < timesUs.length && timesUs[i] <= atUs) {
            i++;
        }
        return i == 0 ? 0 : turned[i - 1];
    }

    /**
     * Decodes the stretch from a time and measures its motion, or null where the recording
     * cannot be decoded here.
     *
     * @param frameTimesUs when the recording shows each frame, on the movie's clock, rising
     * @param startUs where on the movie's clock the stretch starts
     * @param width the stored picture's width, in pixels
     * @param height the stored picture's height, in pixels
     */
    @WorkerThread
    @Nullable
    static FrameMotion measure(@NonNull File file, @NonNull long[] frameTimesUs, long startUs,
            int width, int height) {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        try {
            extractor.setDataSource(file.getAbsolutePath());
            int track = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                String mime = candidate.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    track = i;
                    format = candidate;
                    break;
                }
            }
            if (format == null) {
                return null;
            }
            extractor.selectTrack(track);
            // The extractor's clock can differ from the movie's by the edit that holds the video
            // back, so the two are lined up by the first frame each shows.
            long first = Long.MAX_VALUE;
            for (int i = 0; i < 16 && extractor.getSampleTime() >= 0; i++) {
                first = Math.min(first, extractor.getSampleTime());
                extractor.advance();
            }
            long extractorOffsetUs = first == Long.MAX_VALUE ? 0 : first - frameTimesUs[0];
            long fromUs = startUs + extractorOffsetUs;
            long untilUs = fromUs + WINDOW_US;
            extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            String mime = format.getString(MediaFormat.KEY_MIME);
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(format, null, null, 0);
            decoder.start();

            PhaseCorrelation correlation = new PhaseCorrelation(SIZE);
            List<long[]> times = new ArrayList<>();
            List<double[]> shifts = new ArrayList<>();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            int idle = 0;
            while (!outputDone && idle < MAX_IDLE_WAITS) {
                if (!inputDone) {
                    int input = decoder.dequeueInputBuffer(TIMEOUT_US);
                    if (input >= 0) {
                        ByteBuffer buffer = decoder.getInputBuffer(input);
                        int size = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                        long time = extractor.getSampleTime();
                        if (size < 0 || time > untilUs + 1_000_000) {
                            decoder.queueInputBuffer(input, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            decoder.queueInputBuffer(input, 0, size, time, 0);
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
                        double[] shift = correlation.next(shrink(image));
                        image.close();
                        if (shift != null) {
                            // Back to the file's pixels; the square stretched each way apart.
                            shifts.add(new double[] {shift[0] * width / SIZE,
                                    shift[1] * height / SIZE});
                        }
                        times.add(new long[] {time - extractorOffsetUs});
                    }
                }
                decoder.releaseOutputBuffer(output, false);
                if (time > untilUs) {
                    outputDone = true;
                }
            }
            long[] frameTimes = new long[times.size()];
            for (int i = 0; i < frameTimes.length; i++) {
                frameTimes[i] = times.get(i)[0];
            }
            return new FrameMotion(frameTimes, shifts.toArray(new double[0][]));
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

    /** A frame's brightness, averaged down to {@link #SIZE} by {@link #SIZE}. */
    @NonNull
    private static float[] shrink(@NonNull Image image) {
        Image.Plane luma = image.getPlanes()[0];
        ByteBuffer buffer = luma.getBuffer();
        int rowStride = luma.getRowStride();
        int pixelStride = luma.getPixelStride();
        // The picture, without the padding a decoder can leave around it.
        Rect crop = image.getCropRect();
        int width = crop.width();
        int height = crop.height();
        float[] square = new float[SIZE * SIZE];
        int[] counts = new int[SIZE * SIZE];
        // Every other row and column is plenty to average.
        for (int y = 0; y < height; y += 2) {
            int row = y * SIZE / height * SIZE;
            for (int x = 0; x < width; x += 2) {
                int at = row + x * SIZE / width;
                square[at] += buffer.get((crop.top + y) * rowStride
                        + (crop.left + x) * pixelStride) & 0xFF;
                counts[at]++;
            }
        }
        for (int i = 0; i < square.length; i++) {
            if (counts[i] > 0) {
                square[i] /= counts[i];
            }
        }
        return square;
    }
}
