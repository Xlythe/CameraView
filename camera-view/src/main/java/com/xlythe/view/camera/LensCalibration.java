package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * What the lens did to one frame, in that frame's own pixels: where a ray lands in it, how the
 * lens bends rays away from that, where the lens sits on the device, and how long the frame's
 * rows were exposed and read out. It is what an app that fuses the camera with the gyroscope and
 * accelerometer, for visual-inertial odometry or its own steadying, needs beside each frame.
 *
 * <p>The frame's axes are those of the frame as delivered: x to the right, y down and z out of the
 * lens, as {@link MotionStream}'s samples have them. The frame's crop and zoom are taken into
 * account: the frame is the part of the sensor the camera cut it from, cropped about its centre to
 * the frame's shape and scaled to its size.</p>
 *
 * @see FrameStream.Frame#getLensCalibration()
 */
public final class LensCalibration {
    /** fx, fy, cx, cy and skew, in the frame's pixels. */
    @NonNull private final float[] mIntrinsics;

    /** k1, k2, k3, p1 and p2, or null where the camera does not say. */
    @Nullable private final float[] mDistortion;

    /** The lens's orientation as a quaternion x, y, z, w, or null where the camera does not say. */
    @Nullable private final float[] mPoseRotation;

    /** Where the lens is from the gyroscope, in metres, or null where the camera does not say. */
    @Nullable private final float[] mPoseTranslation;

    /** How long the rolling shutter took from the first row to the last, in ns, or 0. */
    private final long mRollingShutterSkewNs;

    /** How long each row was exposed, in ns, or 0. */
    private final long mExposureTimeNs;

    LensCalibration(@NonNull float[] intrinsics, @Nullable float[] distortion,
            @Nullable float[] poseRotation, @Nullable float[] poseTranslation,
            long rollingShutterSkewNs, long exposureTimeNs) {
        mIntrinsics = intrinsics;
        mDistortion = distortion;
        mPoseRotation = poseRotation;
        mPoseTranslation = poseTranslation;
        mRollingShutterSkewNs = rollingShutterSkewNs;
        mExposureTimeNs = exposureTimeNs;
    }

    /**
     * Where a ray lands in the frame, as the five values of the pinhole camera matrix K in the
     * frame's pixels: the focal lengths fx and fy, the optical centre cx and cy, and the skew s.
     * A ray along (x, y, z) in the camera's axes lands at (fx·x/z + s·y/z + cx, fy·y/z + cy),
     * before distortion.
     *
     * <p>The camera's own calibration where it reports one, and otherwise worked out from its
     * focal length and sensor size, with the optical centre in the middle of the sensor.</p>
     */
    @NonNull
    public float[] getIntrinsics() {
        return mIntrinsics.clone();
    }

    /**
     * How the lens bends rays away from where {@link #getIntrinsics} puts them, as the radial
     * coefficients k1, k2 and k3 and the tangential p1 and p2 of the Brown–Conrady model, over
     * coordinates normalised by the intrinsics. All 0 where the camera already took the
     * distortion out of the frame, and null where it does not say.
     */
    @Nullable
    public float[] getDistortion() {
        return mDistortion == null ? null : mDistortion.clone();
    }

    /**
     * Which way the lens faces on the device, as the camera reports it: a unit quaternion x, y,
     * z, w, the rotation from the device's sensor axes, which the gyroscope and accelerometer
     * read in, to the camera's. Null where the camera does not say.
     */
    @Nullable
    public float[] getPoseRotation() {
        return mPoseRotation == null ? null : mPoseRotation.clone();
    }

    /**
     * Where the lens's optical centre is from the device's gyroscope, in metres along the
     * device's sensor axes, as the camera reports it. Null where the camera does not say, or
     * measures it from something other than the gyroscope.
     */
    @Nullable
    public float[] getPoseTranslation() {
        return mPoseTranslation == null ? null : mPoseTranslation.clone();
    }

    /**
     * How long the sensor took to read the frame out, from the start of its first row to the
     * start of its last, in the given unit, or 0 where the camera does not say.
     */
    public long getRollingShutterSkew(@NonNull TimeUnit unit) {
        return unit.convert(mRollingShutterSkewNs, TimeUnit.NANOSECONDS);
    }

    /** How long each row of the frame was exposed, in the given unit, or 0 where not said. */
    public long getExposureTime(@NonNull TimeUnit unit) {
        return unit.convert(mExposureTimeNs, TimeUnit.NANOSECONDS);
    }

    @NonNull
    @Override
    public String toString() {
        return "LensCalibration{intrinsics=" + Arrays.toString(mIntrinsics)
                + ", distortion=" + Arrays.toString(mDistortion)
                + ", poseRotation=" + Arrays.toString(mPoseRotation)
                + ", poseTranslation=" + Arrays.toString(mPoseTranslation)
                + ", skewNs=" + mRollingShutterSkewNs + ", exposureNs=" + mExposureTimeNs + "}";
    }
}
