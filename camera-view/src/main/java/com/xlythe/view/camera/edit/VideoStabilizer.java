package com.xlythe.view.camera.edit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.xlythe.view.camera.RecordedMotion;

import java.util.Arrays;

/**
 * Works out how to steady a recording from the camera's own motion, as phone makers and
 * Gyroflow do: the gyroscope gives the camera's orientation at every frame, a smoothed copy of
 * that path is the steady camera the viewer should see, and each frame is warped by the turn
 * between the two.
 *
 * <ul>
 *   <li><b>The path:</b> the gyroscope's readings are integrated into the camera's orientation,
 *       as quaternions, from the first reading. A slow-motion movie's readings are spread over
 *       more of its clock than they took, so their time is shrunk back first. A frame's time is
 *       when its exposure started, and it shows the scene as it was partway through: the file
 *       does not say how long each exposure was, so each frame's orientation is taken half a
 *       frame interval after its time, the middle of the longest exposure a video frame has.</li>
 *   <li><b>The smoothing:</b> a Gaussian low-pass of the orientation at each frame, over
 *       {@link #SMOOTHING_SECONDS}, taken in the tangent space of each frame's own
 *       orientation.</li>
 *   <li><b>The crop budget:</b> every frame is cropped by {@link #MARGIN} on each side and
 *       scaled back up. Where the steady camera turns so far from the real one that the crop
 *       would reach past the picture, it is pulled back towards the real one just far enough,
 *       and the pulled-back path is smoothed again, {@link #BUDGET_PASSES} times, then pulled
 *       back a last time so that no frame shows an edge.</li>
 *   <li><b>The warp:</b> a homography per frame, from a point of the steady picture to the
 *       point of the real picture that shows it: K R<sub>real</sub><sup>T</sup>
 *       R<sub>steady</sub> K<sub>zoomed</sub><sup>-1</sup>.</li>
 * </ul>
 *
 * <p>Rolling shutter: a sensor reads its rows out one after another, so where the file says how
 * long that takes, each frame gets a homography for its first row read out and one for its last,
 * from the camera's orientation as each was read, and the rows between are drawn through a blend
 * of the two. The steady camera has no rolling shutter. Where the file does not say, each frame
 * is turned as a whole.</p>
 *
 * <p>Optical stabilisation: where the file says how far the lens's optical centre had moved as
 * each row was read, the real picture's K has its centre moved by as much, so the warp takes
 * off only the motion the lens left in the picture, rather than fighting the lens. The shifts
 * are stamped on the frames' own clock, so the gyroscope's offset from the frames does not apply
 * to them.</p>
 *
 * <p>Pictures are in pixels with x to the right and y down, and the camera's axes are x to the
 * right, y down and z out of the lens, as the motion track has them. Quaternions are
 * {w, x, y, z} and turn the camera's axes into those of the camera at the first reading.</p>
 */
final class VideoStabilizer {
    /** How much of each side of the picture is cropped away: 5%, so 10% of each dimension. */
    static final double MARGIN = 0.05;

    /** The Gaussian's standard deviation, in seconds of capture. */
    static final double SMOOTHING_SECONDS = 0.4;

    /** How many times a path pulled back within the crop budget is smoothed again. */
    static final int BUDGET_PASSES = 4;

    /** How many halvings find how far a frame's correction can go within the crop budget. */
    private static final int BUDGET_STEPS = 16;

    /** The diagonal of the 36 by 24 mm frame 35 mm equivalents are measured against. */
    private static final double FULL_FRAME_DIAGONAL_MM = Math.hypot(36, 24);

    /** No move of the optical centre, for a lens the file says nothing of. */
    private static final double[] NO_SHIFT = {0, 0};

    private VideoStabilizer() {}

    /**
     * Each frame's homography, row by row: from a point of the steadied picture, in pixels, to
     * the point of the picture as it arrives that shows it.
     *
     * @param motion the recording's motion, with its readings in the axes of the picture as it
     *     is stored
     * @param arrivalTurn how far the picture is turned clockwise from how the file stores it, as
     *     it reaches the warp: 0, or the file's own turn where the decoder stands it upright
     * @param width the width of the picture as it arrives, in pixels
     * @param height the height of the picture as it arrives, in pixels
     * @param offsetUs how much later on the movie's clock the gyroscope's readings belong, as
     *     {@link MotionSync} finds it
     * @param lensRatio the picture's focal length over the one the file names, as
     *     {@link MotionSync} measures it, or 1
     */
    @NonNull
    static double[][] homographies(@NonNull RecordedMotion motion, int arrivalTurn, int width,
            int height, long offsetUs, double lensRatio) {
        double[][] rates = new double[motion.getGyroscope().length][];
        for (int i = 0; i < rates.length; i++) {
            rates[i] = arrivalRates(motion.getGyroscope()[i], arrivalTurn, motion.isMirrored());
        }
        long[] exposures = exposureTimesUs(motion.getFrameTimesUs());
        for (int i = 0; i < exposures.length; i++) {
            exposures[i] -= offsetUs;
        }
        double[][] shifts = lensShiftsAt(motion, exposureTimesUs(motion.getFrameTimesUs()),
                arrivalTurn, width, height);
        double[][] real = orientationsAt(motion.getGyroscopeTimesUs(), integrate(
                motion.getGyroscopeTimesUs(), rates, motion.getTimeScale()), exposures);
        double focal = focalLengthPixels(motion.getFocalLength35mm(), width, height) * lensRatio;
        double zoom = 1 / (1 - 2 * MARGIN);
        double[][] steady = steadyPath(motion.getFrameTimesUs(), real, motion.getTimeScale(),
                focal, zoom, width, height);
        double[][] homographies = new double[real.length][];
        for (int i = 0; i < real.length; i++) {
            double[] kept = withinBudget(real[i], steady[i], focal, zoom, width, height,
                    shifts[i]);
            homographies[i] = homography(real[i], kept, focal, zoom, width, height, shifts[i]);
        }
        return homographies;
    }

    /**
     * Each frame's homographies for the first row the sensor read out and the last, as
     * {@link #homographies} works them out for the whole frame, from the camera's orientation
     * as each row was read: the frame's own, less and plus half the readout. Both are the same
     * where the file does not say how long the readout took. The steady camera, being steady,
     * is the same for every row, and is kept where both rows' crops stay within the picture.
     */
    @NonNull
    static double[][][] rowHomographies(@NonNull RecordedMotion motion, int arrivalTurn,
            int width, int height, long offsetUs, double lensRatio) {
        double[][] rates = new double[motion.getGyroscope().length][];
        for (int i = 0; i < rates.length; i++) {
            rates[i] = arrivalRates(motion.getGyroscope()[i], arrivalTurn, motion.isMirrored());
        }
        double[][] path = integrate(motion.getGyroscopeTimesUs(), rates, motion.getTimeScale());
        long[] exposures = exposureTimesUs(motion.getFrameTimesUs());
        long halfReadoutUs = Math.round(motion.getReadoutUs() * motion.getTimeScale() / 2);
        long[] firstRows = new long[exposures.length];
        long[] lastRows = new long[exposures.length];
        for (int i = 0; i < exposures.length; i++) {
            firstRows[i] = exposures[i] - halfReadoutUs;
            lastRows[i] = exposures[i] + halfReadoutUs;
        }
        double[][] firstShifts = lensShiftsAt(motion, firstRows, arrivalTurn, width, height);
        double[][] lastShifts = lensShiftsAt(motion, lastRows, arrivalTurn, width, height);
        for (int i = 0; i < exposures.length; i++) {
            exposures[i] -= offsetUs;
            firstRows[i] -= offsetUs;
            lastRows[i] -= offsetUs;
        }
        long[] times = motion.getGyroscopeTimesUs();
        double[][] real = orientationsAt(times, path, exposures);
        double[][] first = orientationsAt(times, path, firstRows);
        double[][] last = orientationsAt(times, path, lastRows);
        double focal = focalLengthPixels(motion.getFocalLength35mm(), width, height) * lensRatio;
        double zoom = 1 / (1 - 2 * MARGIN);
        double[][] steady = steadyPath(motion.getFrameTimesUs(), real, motion.getTimeScale(),
                focal, zoom, width, height);
        double[][][] homographies = new double[real.length][][];
        for (int i = 0; i < real.length; i++) {
            double[] kept = withinBudget(last[i],
                    withinBudget(first[i], steady[i], focal, zoom, width, height,
                            firstShifts[i]),
                    focal, zoom, width, height, lastShifts[i]);
            homographies[i] = new double[][] {
                    homography(first[i], kept, focal, zoom, width, height, firstShifts[i]),
                    homography(last[i], kept, focal, zoom, width, height, lastShifts[i])};
        }
        return homographies;
    }

    /**
     * How far the lens's optical centre had moved at each of the given times, in pixels of the
     * picture as it arrives, along its x and y: the file's shifts in the stored picture's pixels,
     * interpolated between the two nearest and held beyond the first and last, then turned and
     * scaled with the picture. All 0 where the file says nothing of its lens.
     *
     * @param timesUs the times, in microseconds on the movie's clock
     */
    @VisibleForTesting
    @NonNull
    static double[][] lensShiftsAt(@NonNull RecordedMotion motion, @NonNull long[] timesUs,
            int arrivalTurn, int width, int height) {
        double[][] shifts = new double[timesUs.length][2];
        long[] shiftTimes = motion.getLensShiftTimesUs();
        double[][] stored = motion.getLensShifts();
        if (shiftTimes.length == 0 || stored.length < shiftTimes.length) {
            return shifts;
        }
        int quarters = ((Math.round(arrivalTurn / 90f) % 4) + 4) % 4;
        int storedWidth = quarters % 2 == 0 ? motion.getWidth() : motion.getHeight();
        double scale = storedWidth > 0 ? width / (double) storedWidth : 1;
        int next = 0;
        for (int i = 0; i < timesUs.length; i++) {
            while (next < shiftTimes.length && shiftTimes[next] <= timesUs[i]) {
                next++;
            }
            double x;
            double y;
            if (next == 0) {
                x = stored[0][0];
                y = stored[0][1];
            } else if (next == shiftTimes.length) {
                x = stored[next - 1][0];
                y = stored[next - 1][1];
            } else {
                long span = shiftTimes[next] - shiftTimes[next - 1];
                double fraction = span <= 0 ? 0
                        : (timesUs[i] - shiftTimes[next - 1]) / (double) span;
                x = stored[next - 1][0] + (stored[next][0] - stored[next - 1][0]) * fraction;
                y = stored[next - 1][1] + (stored[next][1] - stored[next - 1][1]) * fraction;
            }
            // Turned as the picture turns, as a point of it is: each quarter turn clockwise
            // takes x to y and y to -x.
            for (int turn = 0; turn < quarters; turn++) {
                double turned = -y;
                y = x;
                x = turned;
            }
            shifts[i][0] = x * scale;
            shifts[i][1] = y * scale;
        }
        return shifts;
    }

    /**
     * Where along the readout each point of the picture as it arrives was read, as the
     * coefficients {a, b, c} of a·u + b·v + c over its texture coordinates, from 0 at the first
     * row read out to 1 at the last. The sensor reads its own picture from the top down; the file
     * says how far the stored picture is turned from it and whether it is mirrored, and media3
     * turns it again on its way in.
     */
    @NonNull
    static float[] readoutAxis(int pictureTurn, boolean mirrored, int arrivalTurn) {
        // Down the sensor's picture, in pixels with y down, turned with the picture.
        int x = 0;
        int y = 1;
        for (int i = 0; i < ((Math.round(pictureTurn / 90f) % 4) + 4) % 4; i++) {
            int turned = -y;
            y = x;
            x = turned;
        }
        if (mirrored) {
            x = -x;
        }
        for (int i = 0; i < ((Math.round(arrivalTurn / 90f) % 4) + 4) % 4; i++) {
            int turned = -y;
            y = x;
            x = turned;
        }
        // Texture coordinates run with x and against y.
        if (y == 1) {
            return new float[] {0, -1, 1};
        } else if (y == -1) {
            return new float[] {0, 1, 0};
        } else if (x == 1) {
            return new float[] {1, 0, 0};
        }
        return new float[] {-1, 0, 1};
    }

    /**
     * A gyroscope reading in the stored picture's axes, in the axes of the picture as it
     * arrives: turned with it, and for a mirrored picture, mirrored with it. Mirroring the
     * picture across its width turns the camera the other way about y and z, which is the same
     * homography as a camera turning by (x, -y, -z), a proper turn.
     */
    @NonNull
    static double[] arrivalRates(@NonNull double[] stored, int arrivalTurn, boolean mirrored) {
        double[] rates = {stored[0], stored[1], stored[2]};
        // A mirrored picture is turned the other way, seen from the axes flipped back.
        int quarters = ((Math.round((mirrored ? -arrivalTurn : arrivalTurn) / 90f) % 4) + 4) % 4;
        for (int i = 0; i < quarters; i++) {
            double x = rates[0];
            rates[0] = -rates[1];
            rates[1] = x;
        }
        if (mirrored) {
            rates[1] = -rates[1];
            rates[2] = -rates[2];
        }
        return rates;
    }

    /**
     * A picture's focal length in pixels, from its 35 mm equivalent: that focal length scaled
     * by how much longer the picture's diagonal is, in pixels, than a 36 by 24 mm frame's, in
     * millimetres.
     */
    static double focalLengthPixels(double focalLength35mm, int width, int height) {
        return focalLength35mm * Math.hypot(width, height) / FULL_FRAME_DIAGONAL_MM;
    }

    // ---------- The path ----------

    /**
     * When each frame's picture was taken: half its usual interval after its time, which is
     * when its exposure started. The usual interval is the median one, which dropped frames
     * leave as it is.
     */
    @NonNull
    static long[] exposureTimesUs(@NonNull long[] frameTimesUs) {
        if (frameTimesUs.length < 2) {
            return frameTimesUs.clone();
        }
        long[] intervals = new long[frameTimesUs.length - 1];
        for (int i = 0; i < intervals.length; i++) {
            intervals[i] = frameTimesUs[i + 1] - frameTimesUs[i];
        }
        Arrays.sort(intervals);
        long halfUs = intervals[intervals.length / 2] / 2;
        long[] times = new long[frameTimesUs.length];
        for (int i = 0; i < times.length; i++) {
            times[i] = frameTimesUs[i] + halfUs;
        }
        return times;
    }

    /**
     * The camera's orientation at each reading, from the first: each step turns by the mean of
     * the readings either side of it, for the capture time between them.
     *
     * @param timesUs when each reading was taken, rising, on the movie's clock
     * @param rates each reading, in radians a second
     * @param timeScale how much longer the movie shows a moment than it took
     */
    @NonNull
    static double[][] integrate(@NonNull long[] timesUs, @NonNull double[][] rates,
            double timeScale) {
        double[][] orientations = new double[timesUs.length][];
        if (timesUs.length == 0) {
            return orientations;
        }
        orientations[0] = new double[] {1, 0, 0, 0};
        for (int i = 1; i < timesUs.length; i++) {
            double seconds = (timesUs[i] - timesUs[i - 1]) / 1e6 / timeScale;
            double[] turn = new double[3];
            for (int axis = 0; axis < 3; axis++) {
                turn[axis] = (rates[i - 1][axis] + rates[i][axis]) / 2 * seconds;
            }
            orientations[i] = normalize(multiply(orientations[i - 1], exp(turn)));
        }
        return orientations;
    }

    /**
     * The orientation at each of the given times, between the readings either side of it, or
     * the first or last before or after them all.
     */
    @VisibleForTesting
    @NonNull
    static double[][] orientationsAt(@NonNull long[] timesUs, @NonNull double[][] orientations,
            @NonNull long[] atUs) {
        double[][] at = new double[atUs.length][];
        int next = 0;
        for (int i = 0; i < atUs.length; i++) {
            while (next < timesUs.length && timesUs[next] < atUs[i]) {
                next++;
            }
            if (next == 0) {
                at[i] = orientations[0].clone();
            } else if (next == timesUs.length) {
                at[i] = orientations[timesUs.length - 1].clone();
            } else {
                double fraction = (atUs[i] - timesUs[next - 1])
                        / (double) (timesUs[next] - timesUs[next - 1]);
                at[i] = slerp(orientations[next - 1], orientations[next], fraction);
            }
        }
        return at;
    }

    /**
     * The steady camera at each frame: the real path smoothed, then kept within the crop
     * budget, as the class says.
     */
    @VisibleForTesting
    @NonNull
    static double[][] steadyPath(@NonNull long[] framesUs, @NonNull double[][] real,
            double timeScale, double focal, double zoom, int width, int height) {
        double[][] steady = smooth(framesUs, real, timeScale, SMOOTHING_SECONDS);
        for (int pass = 0; pass < BUDGET_PASSES; pass++) {
            boolean pulled = false;
            for (int i = 0; i < steady.length; i++) {
                double[] within = withinBudget(real[i], steady[i], focal, zoom, width, height);
                pulled |= within != steady[i];
                steady[i] = within;
            }
            if (!pulled) {
                return steady;
            }
            steady = smooth(framesUs, steady, timeScale, SMOOTHING_SECONDS);
        }
        for (int i = 0; i < steady.length; i++) {
            steady[i] = withinBudget(real[i], steady[i], focal, zoom, width, height);
        }
        return steady;
    }

    /**
     * Each orientation averaged with its neighbours, weighted by a Gaussian of how far apart in
     * capture time they are, out to three standard deviations: each neighbour as a turn from
     * this frame's own orientation, so the average is taken where turns add.
     */
    @VisibleForTesting
    @NonNull
    static double[][] smooth(@NonNull long[] framesUs, @NonNull double[][] path,
            double timeScale, double sigmaSeconds) {
        double[][] smoothed = new double[path.length][];
        double reachUs = 3 * sigmaSeconds * 1e6 * timeScale;
        double sigmaUs = sigmaSeconds * 1e6 * timeScale;
        int first = 0;
        for (int i = 0; i < path.length; i++) {
            while (framesUs[i] - framesUs[first] > reachUs) {
                first++;
            }
            double[] inverse = conjugate(path[i]);
            double[] sum = new double[3];
            double weights = 0;
            for (int k = first; k < path.length && framesUs[k] - framesUs[i] <= reachUs; k++) {
                double apart = (framesUs[k] - framesUs[i]) / sigmaUs;
                double weight = Math.exp(-apart * apart / 2);
                double[] turn = log(multiply(inverse, path[k]));
                for (int axis = 0; axis < 3; axis++) {
                    sum[axis] += weight * turn[axis];
                }
                weights += weight;
            }
            for (int axis = 0; axis < 3; axis++) {
                sum[axis] /= weights;
            }
            smoothed[i] = normalize(multiply(path[i], exp(sum)));
        }
        return smoothed;
    }

    /**
     * The steady orientation, or where it would crop past the picture, the orientation as far
     * from the real one towards it as keeps the crop within the picture. Returns the same array
     * when it is already within.
     */
    @VisibleForTesting
    @NonNull
    static double[] withinBudget(@NonNull double[] real, @NonNull double[] steady, double focal,
            double zoom, int width, int height) {
        return withinBudget(real, steady, focal, zoom, width, height, NO_SHIFT);
    }

    /**
     * The steady orientation kept within the crop budget, as {@link #withinBudget(double[],
     * double[], double, double, int, int)} keeps it, for a real picture whose optical centre had
     * moved by the given shift.
     */
    @VisibleForTesting
    @NonNull
    static double[] withinBudget(@NonNull double[] real, @NonNull double[] steady, double focal,
            double zoom, int width, int height, @NonNull double[] centreShift) {
        if (covers(homography(real, steady, focal, zoom, width, height, centreShift), width,
                height)) {
            return steady;
        }
        double[] turn = log(multiply(conjugate(real), steady));
        double low = 0;
        double high = 1;
        for (int step = 0; step < BUDGET_STEPS; step++) {
            double middle = (low + high) / 2;
            double[] tried = multiply(real, exp(scale(turn, middle)));
            if (covers(homography(real, tried, focal, zoom, width, height, centreShift), width,
                    height)) {
                low = middle;
            } else {
                high = middle;
            }
        }
        return normalize(multiply(real, exp(scale(turn, low))));
    }

    // ---------- The warp ----------

    /**
     * The homography, row by row, from a point of the steady picture to the point of the real
     * picture that shows it: K R<sub>real</sub><sup>T</sup> R<sub>steady</sub>
     * K<sub>zoomed</sub><sup>-1</sup>, where K has the focal length in pixels and the centre of
     * the picture, and the zoomed K a focal length scaled up by the crop.
     */
    @VisibleForTesting
    @NonNull
    static double[] homography(@NonNull double[] real, @NonNull double[] steady, double focal,
            double zoom, int width, int height) {
        return homography(real, steady, focal, zoom, width, height, NO_SHIFT);
    }

    /**
     * The homography from a point of the steady picture to the point of the real picture that
     * shows it, as {@link #homography(double[], double[], double, double, int, int)} works it
     * out, for a real picture whose optical centre optical stabilisation had moved by the given
     * shift, in pixels along x and y. The steady picture's centre stays where it is.
     */
    @VisibleForTesting
    @NonNull
    static double[] homography(@NonNull double[] real, @NonNull double[] steady, double focal,
            double zoom, int width, int height, @NonNull double[] centreShift) {
        double cx = width / 2.0;
        double cy = height / 2.0;
        double[] turn = matrix(multiply(conjugate(real), steady));
        double zoomed = focal * zoom;
        double[] unproject = {
                1 / zoomed, 0, -cx / zoomed,
                0, 1 / zoomed, -cy / zoomed,
                0, 0, 1};
        double[] project = {
                focal, 0, cx + centreShift[0],
                0, focal, cy + centreShift[1],
                0, 0, 1};
        return times(project, times(turn, unproject));
    }

    /**
     * Whether a homography takes every corner of the steady picture to a point within the real
     * one, in front of the camera, so the warped frame shows no edge.
     */
    static boolean covers(@NonNull double[] homography, int width, int height) {
        double[][] corners = {{0, 0}, {width, 0}, {0, height}, {width, height}};
        // A thousandth of a pixel of give, for the rounding of a correction that just fits.
        double give = 1e-3;
        for (double[] corner : corners) {
            double[] point = apply(homography, corner[0], corner[1]);
            if (point == null || point[0] < -give || point[0] > width + give
                    || point[1] < -give || point[1] > height + give) {
                return false;
            }
        }
        return true;
    }

    /** Where a homography takes a point, or null for one it takes behind the camera. */
    @Nullable
    static double[] apply(@NonNull double[] homography, double x, double y) {
        double w = homography[6] * x + homography[7] * y + homography[8];
        if (w <= 0) {
            return null;
        }
        return new double[] {
                (homography[0] * x + homography[1] * y + homography[2]) / w,
                (homography[3] * x + homography[4] * y + homography[5]) / w};
    }

    /**
     * The homography in the frame's texture coordinates, column by column as GL takes a mat3:
     * from 0 to 1 across the picture with y up, as a texture has it, rather than in pixels with
     * y down.
     */
    @NonNull
    static float[] textureHomography(@NonNull double[] homography, int width, int height) {
        double[] toPixels = {
                width, 0, 0,
                0, -height, height,
                0, 0, 1};
        double[] toTexture = {
                1.0 / width, 0, 0,
                0, -1.0 / height, 1,
                0, 0, 1};
        double[] texture = times(toTexture, times(homography, toPixels));
        return new float[] {
                (float) texture[0], (float) texture[3], (float) texture[6],
                (float) texture[1], (float) texture[4], (float) texture[7],
                (float) texture[2], (float) texture[5], (float) texture[8]};
    }

    // ---------- Quaternions and matrices ----------

    /** The product of two quaternions: b's turn, then a's, as rotations of axes. */
    @VisibleForTesting
    @NonNull
    static double[] multiply(@NonNull double[] a, @NonNull double[] b) {
        return new double[] {
                a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3],
                a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
                a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1],
                a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0]};
    }

    /** The inverse of a unit quaternion. */
    @NonNull
    static double[] conjugate(@NonNull double[] q) {
        return new double[] {q[0], -q[1], -q[2], -q[3]};
    }

    /** A quaternion scaled to unit length. */
    @NonNull
    static double[] normalize(@NonNull double[] q) {
        double length = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        return new double[] {q[0] / length, q[1] / length, q[2] / length, q[3] / length};
    }

    /** The unit quaternion that turns by a rotation vector: its length in radians about it. */
    @VisibleForTesting
    @NonNull
    static double[] exp(@NonNull double[] turn) {
        double angle = Math.sqrt(turn[0] * turn[0] + turn[1] * turn[1] + turn[2] * turn[2]);
        if (angle < 1e-12) {
            return new double[] {1, turn[0] / 2, turn[1] / 2, turn[2] / 2};
        }
        double sine = Math.sin(angle / 2) / angle;
        return new double[] {Math.cos(angle / 2), turn[0] * sine, turn[1] * sine,
                turn[2] * sine};
    }

    /** The rotation vector of a unit quaternion, taking the shorter way round. */
    @VisibleForTesting
    @NonNull
    static double[] log(@NonNull double[] q) {
        double w = q[0];
        double x = q[1];
        double y = q[2];
        double z = q[3];
        if (w < 0) {
            w = -w;
            x = -x;
            y = -y;
            z = -z;
        }
        double sine = Math.sqrt(x * x + y * y + z * z);
        if (sine < 1e-12) {
            return new double[] {2 * x, 2 * y, 2 * z};
        }
        double angle = 2 * Math.atan2(sine, w);
        return new double[] {x / sine * angle, y / sine * angle, z / sine * angle};
    }

    /** The orientation a fraction of the way from a to b, along the shorter arc. */
    @NonNull
    static double[] slerp(@NonNull double[] a, @NonNull double[] b, double fraction) {
        return normalize(multiply(a, exp(scale(log(multiply(conjugate(a), b)), fraction))));
    }

    /** A rotation vector scaled. */
    @NonNull
    private static double[] scale(@NonNull double[] turn, double by) {
        return new double[] {turn[0] * by, turn[1] * by, turn[2] * by};
    }

    /** A unit quaternion's rotation matrix, row by row. */
    @VisibleForTesting
    @NonNull
    static double[] matrix(@NonNull double[] q) {
        double w = q[0];
        double x = q[1];
        double y = q[2];
        double z = q[3];
        return new double[] {
                1 - 2 * (y * y + z * z), 2 * (x * y - w * z), 2 * (x * z + w * y),
                2 * (x * y + w * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w * x),
                2 * (x * z - w * y), 2 * (y * z + w * x), 1 - 2 * (x * x + y * y)};
    }

    /** The product of two 3 by 3 matrices, row by row. */
    @NonNull
    static double[] times(@NonNull double[] a, @NonNull double[] b) {
        double[] product = new double[9];
        for (int row = 0; row < 3; row++) {
            for (int column = 0; column < 3; column++) {
                for (int k = 0; k < 3; k++) {
                    product[row * 3 + column] += a[row * 3 + k] * b[k * 3 + column];
                }
            }
        }
        return product;
    }
}
