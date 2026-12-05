package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * What a recording says about how its camera moved, as the video editor steadies it: the
 * gyroscope readings of its motion track, how far optical stabilisation moved its lens, when each
 * of its frames is shown, the picture it stores and the lens that took it.
 *
 * <p>Every time is on the movie's clock, in microseconds. The readings are in the axes of the
 * picture as the video stores it, before any turn a player gives it, as the motion track keeps
 * them.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class RecordedMotion {
    /** The 35 mm equivalent focal length taken for a recording that does not say its own. */
    public static final int TYPICAL_FOCAL_LENGTH_35MM = 27;

    /** The value {@link VideoMetadata.Tag#CAMERA_IDENTIFIER} has for a front camera. */
    public static final String FRONT = "Front";

    /** The value {@link VideoMetadata.Tag#CAMERA_IDENTIFIER} has for a back camera. */
    public static final String BACK = "Back";

    /** When each gyroscope reading was taken, rising. */
    @NonNull private final long[] mGyroscopeTimesUs;

    /** Each gyroscope reading, in radians a second about x, y and z. */
    @NonNull private final double[][] mGyroscope;

    /** When each lens shift was measured, rising; empty where the file has none. */
    @NonNull private final long[] mLensShiftTimesUs;

    /** Each lens shift, along the stored picture's x and y, in its pixels. */
    @NonNull private final double[][] mLensShifts;

    /** When each frame is shown, rising. */
    @NonNull private final long[] mFrameTimesUs;

    /**
     * How much longer the movie shows a moment than it took: a slow-motion movie's capture rate
     * over the rate it plays at, and 1 for any other.
     */
    private final double mTimeScale;

    /** The width of the picture as the video stores it, in pixels. */
    private final int mWidth;

    /** The height of the picture as the video stores it, in pixels. */
    private final int mHeight;

    /** How far a player turns the stored picture clockwise to show it: 0, 90, 180 or 270. */
    private final int mRotation;

    /** The picture's focal length in 35 mm terms, in millimetres, as the file says or typical. */
    private final int mFocalLength35mm;

    /** Whether a front camera recorded it. */
    private final boolean mFront;

    /** Whether the picture is stored mirrored left to right from how the lens saw it. */
    private final boolean mMirrored;

    /** How long the sensor took to read a frame out, in µs of capture, or 0 if not said. */
    private final long mReadoutUs;

    /**
     * How far the stored picture is turned clockwise from the sensor's own, 0, 90, 180 or 270,
     * which says which way the readout runs across it.
     */
    private final int mPictureTurn;

    private RecordedMotion(@NonNull long[] gyroscopeTimesUs, @NonNull double[][] gyroscope,
            @NonNull long[] lensShiftTimesUs, @NonNull double[][] lensShifts,
            @NonNull long[] frameTimesUs, double timeScale, int width, int height, int rotation,
            int focalLength35mm, boolean front, boolean mirrored, long readoutUs,
            int pictureTurn) {
        mGyroscopeTimesUs = gyroscopeTimesUs;
        mGyroscope = gyroscope;
        mLensShiftTimesUs = lensShiftTimesUs;
        mLensShifts = lensShifts;
        mFrameTimesUs = frameTimesUs;
        mTimeScale = timeScale;
        mWidth = width;
        mHeight = height;
        mRotation = rotation;
        mFocalLength35mm = focalLength35mm;
        mFront = front;
        mMirrored = mirrored;
        mReadoutUs = readoutUs;
        mPictureTurn = pictureTurn;
    }

    /** A recording's motion as given, for the steadying worked out from it to be tested. */
    @VisibleForTesting(otherwise = VisibleForTesting.NONE)
    @NonNull
    public static RecordedMotion of(@NonNull long[] gyroscopeTimesUs,
            @NonNull double[][] gyroscope, @NonNull long[] frameTimesUs, double timeScale,
            int width, int height, int rotation, int focalLength35mm, boolean front,
            boolean mirrored) {
        return of(gyroscopeTimesUs, gyroscope, frameTimesUs, timeScale, width, height,
                rotation, focalLength35mm, front, mirrored, 0, 0);
    }

    /** A recording's motion as given, with its readout, for the steadying to be tested. */
    @VisibleForTesting(otherwise = VisibleForTesting.NONE)
    @NonNull
    public static RecordedMotion of(@NonNull long[] gyroscopeTimesUs,
            @NonNull double[][] gyroscope, @NonNull long[] frameTimesUs, double timeScale,
            int width, int height, int rotation, int focalLength35mm, boolean front,
            boolean mirrored, long readoutUs, int pictureTurn) {
        return new RecordedMotion(gyroscopeTimesUs, gyroscope, new long[0], new double[0][],
                frameTimesUs, timeScale, width, height, rotation, focalLength35mm, front,
                mirrored, readoutUs, pictureTurn);
    }

    /**
     * A recording's motion as given, with how far optical stabilisation moved its lens, for the
     * steadying to be tested.
     */
    @VisibleForTesting(otherwise = VisibleForTesting.NONE)
    @NonNull
    public static RecordedMotion of(@NonNull long[] gyroscopeTimesUs,
            @NonNull double[][] gyroscope, @NonNull long[] lensShiftTimesUs,
            @NonNull double[][] lensShifts, @NonNull long[] frameTimesUs, double timeScale,
            int width, int height, int rotation, int focalLength35mm, boolean front,
            boolean mirrored, long readoutUs, int pictureTurn) {
        return new RecordedMotion(gyroscopeTimesUs, gyroscope, lensShiftTimesUs, lensShifts,
                frameTimesUs, timeScale, width, height, rotation, focalLength35mm, front,
                mirrored, readoutUs, pictureTurn);
    }

    /**
     * Reads a recording's motion, or null where it has no gyroscope readings or no frames this
     * can read.
     */
    @WorkerThread
    @Nullable
    public static RecordedMotion read(@NonNull File file) throws IOException {
        MediaTags tags = MediaTags.open(file);
        List<long[]> times = new ArrayList<>();
        List<double[]> rates = new ArrayList<>();
        for (MediaTags.MotionSample sample : tags.getMotionSamples()) {
            if (sample.getType() == MediaTags.MotionSample.TYPE_GYROSCOPE) {
                times.add(new long[] {sample.getTime(TimeUnit.MICROSECONDS)});
                rates.add(sample.getValues());
            }
        }
        long[] frames = Mp4Container.videoFrameTimesUs(file);
        int[] upright = tags.getVideoSize();
        if (times.size() < 2 || frames == null || frames.length < 2 || upright == null) {
            return null;
        }
        long shownFirstUs = Mp4Container.firstVideoFrameUs(file);
        for (int i = 0; i < frames.length; i++) {
            frames[i] += shownFirstUs;
        }
        long[] gyroscopeTimesUs = new long[times.size()];
        for (int i = 0; i < gyroscopeTimesUs.length; i++) {
            gyroscopeTimesUs[i] = times.get(i)[0];
        }
        List<MediaTags.LensShiftSample> shifts = tags.getLensShiftSamples();
        long[] lensShiftTimesUs = new long[shifts.size()];
        double[][] lensShifts = new double[shifts.size()][];
        for (int i = 0; i < lensShiftTimesUs.length; i++) {
            lensShiftTimesUs[i] = shifts.get(i).getTime(TimeUnit.MICROSECONDS);
            lensShifts[i] = new double[] {shifts.get(i).getX(), shifts.get(i).getY()};
        }
        int rotation = tags.getRotation();
        boolean sideways = rotation % 180 != 0;
        boolean front = FRONT.equals(tags.getVideoTag(VideoMetadata.Tag.CAMERA_IDENTIFIER));
        return new RecordedMotion(gyroscopeTimesUs, rates.toArray(new double[0][]),
                lensShiftTimesUs, lensShifts, frames,
                timeScale(tags.getVideoTag(VideoMetadata.Tag.CAPTURE_FPS), frames),
                sideways ? upright[1] : upright[0], sideways ? upright[0] : upright[1], rotation,
                focalLength35mm(tags.getVideoTag(VideoMetadata.Tag.CAMERA_FOCAL_LENGTH_35MM)),
                front, isMirrored(VideoMetadata.readLibraryKey(file, VideoMetadata.KEY_MIRRORED),
                        front),
                wholeNumber(tags.getVideoTag(VideoMetadata.Tag.CAMERA_FRAME_READOUT_TIME)),
                (int) wholeNumber(VideoMetadata.readLibraryKey(file,
                        VideoMetadata.KEY_PICTURE_TURN)));
    }

    /**
     * How much longer a movie shows a moment than it took: its capture rate over the rate its
     * frames are shown at, where it was captured at more than twice that rate, as slow motion
     * is, and 1 otherwise.
     *
     * @param captureFps the capture rate the file names, or null
     * @param frameTimesUs when each frame is shown, rising
     */
    static double timeScale(@Nullable String captureFps, @NonNull long[] frameTimesUs) {
        if (captureFps == null || frameTimesUs.length < 2) {
            return 1;
        }
        double capture;
        try {
            capture = Double.parseDouble(captureFps);
        } catch (NumberFormatException e) {
            return 1;
        }
        long spanUs = frameTimesUs[frameTimesUs.length - 1] - frameTimesUs[0];
        if (spanUs <= 0) {
            return 1;
        }
        double shown = (frameTimesUs.length - 1) * 1_000_000.0 / spanUs;
        return capture > 2 * shown ? capture / shown : 1;
    }

    /**
     * Whether a recording's picture is stored mirrored: as the library said when it recorded
     * it, or for a recording from elsewhere, mirrored where a front camera took it, as most
     * cameras store a front camera's picture as its preview showed it.
     *
     * @param said the library's own key, or null where the file has none
     */
    static boolean isMirrored(@Nullable String said, boolean front) {
        if (said != null) {
            try {
                return Integer.parseInt(said.trim()) != 0;
            } catch (NumberFormatException e) {
                // Not a number, so the camera that took it decides.
            }
        }
        return front;
    }

    /** A whole number the file holds, or 0 where it holds none that is sound. */
    static long wholeNumber(@Nullable String held) {
        if (held == null) {
            return 0;
        }
        try {
            return Math.max(0, Long.parseLong(held.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** A focal length the file names, or the typical one where it names none that is sound. */
    static int focalLength35mm(@Nullable String named) {
        if (named != null) {
            try {
                int focalLength = Integer.parseInt(named.trim());
                if (focalLength > 0) {
                    return focalLength;
                }
            } catch (NumberFormatException e) {
                // Not a number, so the typical lens stands in.
            }
        }
        return TYPICAL_FOCAL_LENGTH_35MM;
    }

    /** When each gyroscope reading was taken, rising, in microseconds on the movie's clock. */
    @NonNull
    public long[] getGyroscopeTimesUs() {
        return mGyroscopeTimesUs;
    }

    /** Each gyroscope reading, in radians a second about the stored picture's x, y and z. */
    @NonNull
    public double[][] getGyroscope() {
        return mGyroscope;
    }

    /**
     * When each lens shift was measured, rising, in microseconds on the movie's clock; empty
     * where the file says nothing of its lens.
     */
    @NonNull
    public long[] getLensShiftTimesUs() {
        return mLensShiftTimesUs;
    }

    /**
     * How far optical stabilisation had moved the lens's optical centre at each lens shift's
     * time, along the stored picture's x and y, in its pixels.
     */
    @NonNull
    public double[][] getLensShifts() {
        return mLensShifts;
    }

    /** When each frame is shown, rising, in microseconds on the movie's clock. */
    @NonNull
    public long[] getFrameTimesUs() {
        return mFrameTimesUs;
    }

    /** How much longer the movie shows a moment than it took: more than 1 for slow motion. */
    public double getTimeScale() {
        return mTimeScale;
    }

    /** The width of the picture as the video stores it, in pixels. */
    public int getWidth() {
        return mWidth;
    }

    /** The height of the picture as the video stores it, in pixels. */
    public int getHeight() {
        return mHeight;
    }

    /** How far a player turns the stored picture clockwise to show it: 0, 90, 180 or 270. */
    public int getRotation() {
        return mRotation;
    }

    /** The picture's focal length in 35 mm terms, in millimetres. */
    public int getFocalLength35mm() {
        return mFocalLength35mm;
    }

    /** Whether a front camera recorded it. */
    public boolean isFront() {
        return mFront;
    }

    /** Whether the picture is stored mirrored left to right from how the lens saw it. */
    public boolean isMirrored() {
        return mMirrored;
    }

    /** How long the sensor took to read a frame out, in µs of capture, or 0 if not said. */
    public long getReadoutUs() {
        return mReadoutUs;
    }

    /** How far the stored picture is turned clockwise from the sensor's own. */
    public int getPictureTurn() {
        return mPictureTurn;
    }
}
