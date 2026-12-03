package com.xlythe.view.camera.edit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

/**
 * Finds how far a recording's gyroscope is out of step with its frames, from the video itself,
 * as Gyroflow does: the frame-to-frame motion the gyroscope predicts is matched against the
 * motion measured in the frames, at every offset within {@link #REACH_US} either way, and the
 * offset where they agree best is the gyroscope's.
 *
 * <p>A turn of the camera moves the picture by the focal length times the angle: about y, along
 * x the other way, and about x, along y. The match is a correlation over both, so it says how
 * sure it is: a track that is out of step by more than the reach, a picture that does not show
 * the camera's motion, or a camera that hardly moved all give a weak match, and a weak match
 * leaves the recording as it is rather than steady it wrongly.</p>
 *
 * <p>Where the match is strong, the ratio of measured to predicted motion is the picture's focal
 * length over the one assumed, and the picture's own focal length is taken.</p>
 */
final class MotionSync {
    /** How far either way the gyroscope is searched for: 60 ms. */
    static final long REACH_US = 60_000;

    /** The steps the search takes: 2 ms. */
    private static final long STEP_US = 2_000;

    /** The weakest correlation that is trusted to steady a recording. */
    static final double MIN_CORRELATION = 0.5;

    /** The weakest correlation that is trusted to measure the picture's focal length. */
    static final double MIN_LENS_CORRELATION = 0.8;

    /** The furthest the measured focal length may be from the one assumed, either way. */
    static final double MAX_LENS_RATIO = 3;

    /** The least predicted motion, in pixels a frame, that is worth matching. */
    static final double MIN_MOTION_PIXELS = 0.5;

    /** What the match found. */
    static final class Result {
        /** How much later on the movie's clock the gyroscope's readings belong, in µs. */
        final long offsetUs;

        /** How well the motion matched there: a correlation from -1 to 1. */
        final double confidence;

        /** The picture's focal length over the one assumed, or 1 where it was not measured. */
        final double lensRatio;

        /** Whether the match is strong enough to steady the recording by. */
        final boolean trusted;

        /** Why the match is not trusted, or null where it is. */
        @Nullable final String reason;

        Result(long offsetUs, double confidence, double lensRatio, boolean trusted,
                @Nullable String reason) {
            this.offsetUs = offsetUs;
            this.confidence = confidence;
            this.lensRatio = lensRatio;
            this.trusted = trusted;
            this.reason = reason;
        }

        @NonNull
        @Override
        public String toString() {
            return "offset " + offsetUs + " us, correlation " + Math.round(confidence * 1000)
                    / 1000.0 + ", lens x" + Math.round(lensRatio * 100) / 100.0
                    + (trusted ? "" : ", not trusted: " + reason);
        }
    }

    private MotionSync() {}

    /**
     * Matches the gyroscope against the frames' motion.
     *
     * @param gyroscopeTimesUs when each reading was taken, rising, on the movie's clock
     * @param path the camera's orientation at each reading, in the axes of the measured picture
     * @param frameTimesUs when each measured frame was taken, on the movie's clock, rising
     * @param shifts how far the picture's content moved from each frame to the next, in pixels,
     *     x to the right and y down: one fewer than the frames
     * @param focal the focal length assumed, in the measured picture's pixels
     */
    @NonNull
    static Result match(@NonNull long[] gyroscopeTimesUs, @NonNull double[][] path,
            @NonNull long[] frameTimesUs, @NonNull double[][] shifts, double focal) {
        int count = Math.min(shifts.length, frameTimesUs.length - 1);
        if (count < 10) {
            return new Result(0, 0, 1, false, "too few frames: " + count);
        }
        double[] measured = new double[2 * count];
        for (int i = 0; i < count; i++) {
            measured[2 * i] = shifts[i][0];
            measured[2 * i + 1] = shifts[i][1];
        }
        long bestOffset = 0;
        double best = -2;
        double[] bestPredicted = null;
        int steps = (int) (2 * REACH_US / STEP_US);
        double[] scores = new double[steps + 1];
        for (int step = 0; step <= steps; step++) {
            long offset = -REACH_US + step * STEP_US;
            double[] predicted = predict(gyroscopeTimesUs, path, frameTimesUs, count, offset,
                    focal);
            scores[step] = correlation(predicted, measured);
            if (scores[step] > best) {
                best = scores[step];
                bestOffset = offset;
                bestPredicted = predicted;
            }
        }
        if (bestPredicted == null || rms(bestPredicted) < MIN_MOTION_PIXELS) {
            return new Result(bestOffset, Math.max(best, 0), 1, false, "the camera hardly moved");
        }
        if (best < MIN_CORRELATION) {
            return new Result(bestOffset, best, 1, false, "the frames do not follow the gyroscope");
        }
        // A peak at either end, still rising into it, may be past the reach.
        if ((scores[0] >= best && scores[0] > scores[1] + 0.01)
                || (scores[steps] >= best && scores[steps] > scores[steps - 1] + 0.01)) {
            return new Result(bestOffset, best, 1, false, "the best match is past the reach");
        }
        double lensRatio = 1;
        if (best >= MIN_LENS_CORRELATION) {
            double slope = dot(bestPredicted, measured) / dot(bestPredicted, bestPredicted);
            if (slope >= 1 / MAX_LENS_RATIO && slope <= MAX_LENS_RATIO) {
                lensRatio = slope;
            }
        }
        return new Result(bestOffset, best, lensRatio, true, null);
    }

    /**
     * The motion the gyroscope predicts from each frame to the next, at an offset, in pixels: x
     * and y for each, side by side.
     */
    @VisibleForTesting
    @NonNull
    static double[] predict(@NonNull long[] gyroscopeTimesUs, @NonNull double[][] path,
            @NonNull long[] frameTimesUs, int count, long offsetUs, double focal) {
        long[] at = new long[count + 1];
        for (int i = 0; i <= count; i++) {
            at[i] = frameTimesUs[i] - offsetUs;
        }
        double[][] orientations = VideoStabilizer.orientationsAt(gyroscopeTimesUs, path, at);
        double[] predicted = new double[2 * count];
        for (int i = 0; i < count; i++) {
            double[] turn = VideoStabilizer.log(VideoStabilizer.multiply(
                    VideoStabilizer.conjugate(orientations[i]), orientations[i + 1]));
            // Turning right, about y, moves the picture left; turning up, about x, moves it down.
            predicted[2 * i] = -focal * turn[1];
            predicted[2 * i + 1] = focal * turn[0];
        }
        return predicted;
    }

    /** The correlation of two series, about their means. */
    @VisibleForTesting
    static double correlation(@NonNull double[] a, @NonNull double[] b) {
        double meanA = 0;
        double meanB = 0;
        for (int i = 0; i < a.length; i++) {
            meanA += a[i];
            meanB += b[i];
        }
        meanA /= a.length;
        meanB /= b.length;
        double ab = 0;
        double aa = 0;
        double bb = 0;
        for (int i = 0; i < a.length; i++) {
            ab += (a[i] - meanA) * (b[i] - meanB);
            aa += (a[i] - meanA) * (a[i] - meanA);
            bb += (b[i] - meanB) * (b[i] - meanB);
        }
        return aa == 0 || bb == 0 ? 0 : ab / Math.sqrt(aa * bb);
    }

    private static double dot(@NonNull double[] a, @NonNull double[] b) {
        double sum = 0;
        for (int i = 0; i < a.length; i++) {
            sum += a[i] * b[i];
        }
        return sum;
    }

    private static double rms(@NonNull double[] a) {
        return Math.sqrt(dot(a, a) / a.length);
    }
}
