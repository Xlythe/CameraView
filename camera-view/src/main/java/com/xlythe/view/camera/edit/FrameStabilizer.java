package com.xlythe.view.camera.edit;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

/**
 * Works out how to steady a recording from the motion measured in its own frames, for one with
 * no motion track, as {@link VideoStabilizer} does from a gyroscope: the picture's path from
 * frame to frame, a smoothed copy of it that the viewer should see, and a warp of each frame by
 * the difference.
 *
 * <ul>
 *   <li><b>The path:</b> where the first frame's picture is in each later one, as a similarity,
 *       chained from the motion {@link FrameShake} measures between neighbouring frames. A
 *       file says nothing of its lens, so the path stays in the picture's own terms, a shift, a
 *       roll and a scale, rather than turns of a camera at a guessed focal length, which would
 *       bend the picture's edges by pixels where the guess was wrong.</li>
 *   <li><b>The smoothing:</b> a Gaussian low-pass of each of the four, over
 *       {@link VideoStabilizer#SMOOTHING_SECONDS}, the scale as its logarithm.</li>
 *   <li><b>The crop budget:</b> the same as from a gyroscope, {@link VideoStabilizer#MARGIN} on
 *       each side, with the steady path pulled back towards the real one where it would show an
 *       edge.</li>
 *   <li><b>The warp:</b> from a point of the steady picture, out to the first frame through the
 *       steady path, and into the real frame through the real one.</li>
 * </ul>
 *
 * <p>Similarities are {shift x, shift y, roll, scale}, taking a point measured from the middle
 * of the picture, in pixels with x to the right and y down, to where it is in a later frame.</p>
 */
final class FrameStabilizer {
    /** How many halvings find how far a frame's correction can go within the crop budget. */
    private static final int BUDGET_STEPS = 16;

    private FrameStabilizer() {}

    /**
     * Each frame's homography: from a point of the steadied picture, in pixels, to the point of
     * the picture as it arrives that shows it.
     *
     * @param frameTimesUs when each frame is shown, rising
     * @param motions how the picture moved from each frame to the next, as {@link FrameShake}
     *     measures it, in the stored picture's pixels, or null where it could not be measured:
     *     one fewer than the frames
     * @param arrivalTurn how far the picture is turned clockwise from how the file stores it, as
     *     it reaches the warp
     * @param width the width of the picture as it arrives, in pixels
     * @param height the height of the picture as it arrives, in pixels
     */
    @NonNull
    static double[][] homographies(@NonNull long[] frameTimesUs, @NonNull double[][] motions,
            int arrivalTurn, int width, int height) {
        double[][] real = path(motions, frameTimesUs.length, arrivalTurn);
        double zoom = 1 / (1 - 2 * VideoStabilizer.MARGIN);
        double[][] steady = steadyPath(frameTimesUs, real, zoom, width, height);
        double[][] homographies = new double[real.length][];
        for (int i = 0; i < real.length; i++) {
            homographies[i] = homography(real[i], steady[i], zoom, width, height);
        }
        return homographies;
    }

    /**
     * Where the first frame's picture is in each frame, from the motion between neighbours,
     * turned as the picture arrives. A frame whose motion could not be measured is taken not to
     * have moved from the one before.
     */
    @VisibleForTesting
    @NonNull
    static double[][] path(@NonNull double[][] motions, int count, int arrivalTurn) {
        double[][] path = new double[count][];
        if (count == 0) {
            return path;
        }
        path[0] = new double[] {0, 0, 0, 1};
        for (int i = 1; i < count; i++) {
            double[] motion = i - 1 < motions.length ? motions[i - 1] : null;
            path[i] = motion == null ? path[i - 1].clone()
                    : then(path[i - 1], turned(motion, arrivalTurn));
        }
        return path;
    }

    /**
     * A motion measured in the picture as the file stores it, as it is in the picture turned
     * clockwise by quarters: its shift turned with it, its roll and scale as they are.
     */
    @VisibleForTesting
    @NonNull
    static double[] turned(@NonNull double[] motion, int arrivalTurn) {
        double x = motion[0];
        double y = motion[1];
        int quarters = ((Math.round(arrivalTurn / 90f) % 4) + 4) % 4;
        for (int i = 0; i < quarters; i++) {
            // A quarter turn clockwise, with y down, takes the right to the bottom.
            double turnedX = -y;
            y = x;
            x = turnedX;
        }
        return new double[] {x, y, motion[2], motion[3]};
    }

    /**
     * The steady path at each frame: the real path smoothed, then kept within the crop budget,
     * as {@link VideoStabilizer} keeps a gyroscope's.
     */
    @VisibleForTesting
    @NonNull
    static double[][] steadyPath(@NonNull long[] framesUs, @NonNull double[][] real, double zoom,
            int width, int height) {
        double[][] steady = smooth(framesUs, real, VideoStabilizer.SMOOTHING_SECONDS);
        for (int pass = 0; pass < VideoStabilizer.BUDGET_PASSES; pass++) {
            boolean pulled = false;
            for (int i = 0; i < steady.length; i++) {
                double[] within = withinBudget(real[i], steady[i], zoom, width, height);
                pulled |= within != steady[i];
                steady[i] = within;
            }
            if (!pulled) {
                return steady;
            }
            steady = smooth(framesUs, steady, VideoStabilizer.SMOOTHING_SECONDS);
        }
        for (int i = 0; i < steady.length; i++) {
            steady[i] = withinBudget(real[i], steady[i], zoom, width, height);
        }
        return steady;
    }

    /**
     * Each similarity averaged with its neighbours', weighted by a Gaussian of how far apart they
     * are in time, out to three standard deviations: the shift and roll as they are, the scale as
     * its logarithm.
     */
    @VisibleForTesting
    @NonNull
    static double[][] smooth(@NonNull long[] framesUs, @NonNull double[][] path,
            double sigmaSeconds) {
        double[][] smoothed = new double[path.length][];
        double sigmaUs = sigmaSeconds * 1e6;
        double reachUs = 3 * sigmaUs;
        int first = 0;
        for (int i = 0; i < path.length; i++) {
            while (framesUs[i] - framesUs[first] > reachUs) {
                first++;
            }
            double[] sum = new double[4];
            double weights = 0;
            for (int k = first; k < path.length && framesUs[k] - framesUs[i] <= reachUs; k++) {
                double apart = (framesUs[k] - framesUs[i]) / sigmaUs;
                double weight = Math.exp(-apart * apart / 2);
                sum[0] += weight * path[k][0];
                sum[1] += weight * path[k][1];
                sum[2] += weight * path[k][2];
                sum[3] += weight * Math.log(path[k][3]);
                weights += weight;
            }
            smoothed[i] = new double[] {sum[0] / weights, sum[1] / weights, sum[2] / weights,
                    Math.exp(sum[3] / weights)};
        }
        return smoothed;
    }

    /**
     * The steady similarity, or where it would crop past the picture, the one as far from the
     * real one towards it as keeps the crop within the picture. Returns the same array when it
     * is already within.
     */
    @VisibleForTesting
    @NonNull
    static double[] withinBudget(@NonNull double[] real, @NonNull double[] steady, double zoom,
            int width, int height) {
        if (VideoStabilizer.covers(homography(real, steady, zoom, width, height), width,
                height)) {
            return steady;
        }
        double low = 0;
        double high = 1;
        for (int step = 0; step < BUDGET_STEPS; step++) {
            double middle = (low + high) / 2;
            double[] tried = between(real, steady, middle);
            if (VideoStabilizer.covers(homography(real, tried, zoom, width, height), width,
                    height)) {
                low = middle;
            } else {
                high = middle;
            }
        }
        return between(real, steady, low);
    }

    /** The similarity a fraction of the way from one to another, the scale geometrically. */
    @NonNull
    private static double[] between(@NonNull double[] a, @NonNull double[] b, double fraction) {
        return new double[] {a[0] + (b[0] - a[0]) * fraction, a[1] + (b[1] - a[1]) * fraction,
                a[2] + (b[2] - a[2]) * fraction,
                a[3] * Math.pow(b[3] / a[3], fraction)};
    }

    /**
     * The homography, row by row, from a point of the steady picture to the point of the real
     * picture that shows it: the steady picture's point, zoomed back out by the crop, taken to
     * the first frame through the steady path undone, then into the real frame through the
     * real path.
     */
    @VisibleForTesting
    @NonNull
    static double[] homography(@NonNull double[] real, @NonNull double[] steady, double zoom,
            int width, int height) {
        double cx = width / 2.0;
        double cy = height / 2.0;
        double[] fromPixels = {
                1 / zoom, 0, -cx / zoom,
                0, 1 / zoom, -cy / zoom,
                0, 0, 1};
        double[] toPixels = {
                1, 0, cx,
                0, 1, cy,
                0, 0, 1};
        return VideoStabilizer.times(toPixels, VideoStabilizer.times(matrix(real),
                VideoStabilizer.times(matrix(inverse(steady)), fromPixels)));
    }

    /** A similarity as a 3 by 3 matrix, row by row. */
    @NonNull
    private static double[] matrix(@NonNull double[] similarity) {
        double cos = similarity[3] * Math.cos(similarity[2]);
        double sin = similarity[3] * Math.sin(similarity[2]);
        return new double[] {
                cos, -sin, similarity[0],
                sin, cos, similarity[1],
                0, 0, 1};
    }

    /** One similarity after another: where the first takes a point, the second then takes it. */
    @NonNull
    static double[] then(@NonNull double[] first, @NonNull double[] second) {
        double[] moved = FrameShake.apply(second, first[0], first[1]);
        return new double[] {moved[0], moved[1], first[2] + second[2], first[3] * second[3]};
    }

    /** The similarity that undoes one. */
    @NonNull
    static double[] inverse(@NonNull double[] similarity) {
        double scale = 1 / similarity[3];
        double cos = scale * Math.cos(-similarity[2]);
        double sin = scale * Math.sin(-similarity[2]);
        double x = -similarity[0];
        double y = -similarity[1];
        return new double[] {cos * x - sin * y, sin * x + cos * y, -similarity[2], scale};
    }

}
