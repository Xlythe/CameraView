package com.xlythe.view.camera;

import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.os.Build;
import android.util.Size;
import android.util.SizeF;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

/**
 * Works out a frame's {@link LensCalibration} from what a Camera2 camera says of its lens once
 * and of each frame as it captures it. The Camera2 and CameraX backends both read through here.
 *
 * <p>The lens's values are in the lens's own pixels: the pre-correction active array from
 * Android 9, which the intrinsics and distortion are measured on, and the active array before.
 * A frame is the part of the sensor its crop region and zoom ratio say, cropped about its centre
 * to the frame's shape and scaled to its size, as the camera's own streams are. Where the camera
 * took the distortion out of the frame, the crop region is in the active array, which sits inside
 * the pre-correction one, and the frame has no distortion left.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@RequiresApi(21)
public final class FrameCalibration {
    private FrameCalibration() {}

    /** A camera's static values, read through whichever backend has the camera. */
    public interface Characteristics {
        /** The camera's value for a key, or null where it has none. */
        @Nullable
        <T> T get(@NonNull CameraCharacteristics.Key<T> key);
    }

    /** What a camera says of its lens once, in the lens's own pixels. */
    public static final class Lens {
        /** fx, fy, cx, cy and skew. */
        @NonNull final float[] intrinsics;

        /** k1, k2, k3, p1 and p2, or null where the camera does not say. */
        @Nullable final float[] distortion;

        /** The lens's orientation, a quaternion x, y, z, w, or null. */
        @Nullable final float[] poseRotation;

        /** Where the lens is from the gyroscope, in metres, or null. */
        @Nullable final float[] poseTranslation;

        /** Where the active array's left edge is, in the lens's pixels. */
        final int activeLeft;

        /** Where the active array's top edge is, in the lens's pixels. */
        final int activeTop;

        Lens(@NonNull float[] intrinsics, @Nullable float[] distortion,
                @Nullable float[] poseRotation, @Nullable float[] poseTranslation, int activeLeft,
                int activeTop) {
            this.intrinsics = intrinsics;
            this.distortion = distortion;
            this.poseRotation = poseRotation;
            this.poseTranslation = poseTranslation;
            this.activeLeft = activeLeft;
            this.activeTop = activeTop;
        }

        /** The focal length along x, in the lens's pixels. */
        float focalX() {
            return intrinsics[0];
        }

        /** The focal length along y, in the lens's pixels. */
        float focalY() {
            return intrinsics[1];
        }
    }

    /** What a camera says of one frame as it captures it. */
    public static final class Frame {
        /** When the frame's exposure started, on the camera's clock, which stamps its image. */
        final long timestampNs;

        /** The crop region, in the active array, or the pre-correction one where uncorrected. */
        @NonNull final Rect cropRegion;

        /** How far the zoom ratio narrows the crop region about its centre, or 1. */
        final float zoomRatio;

        /** Whether the camera took the distortion out of the frame. */
        final boolean corrected;

        /** How long each row was exposed, in ns, or 0. */
        final long exposureNs;

        /** How long the rolling shutter took from the first row to the last, in ns, or 0. */
        final long skewNs;

        /** The frame's own intrinsics, where the camera reports them for each frame, or null. */
        @Nullable final float[] intrinsics;

        /** The frame's own distortion, or null. */
        @Nullable final float[] distortion;

        /** The frame's own lens orientation, or null. */
        @Nullable final float[] poseRotation;

        /** The frame's own lens position from the gyroscope, or null. */
        @Nullable final float[] poseTranslation;

        /**
         * The frame's ISO: the sensor's sensitivity times any boost after it, as a JPEG's Exif
         * gives it, or 0 where the camera does not say.
         */
        final int iso;

        /** Where the lens was focused, in diopters, or NaN where the camera does not say. */
        final float focusDiopters;

        Frame(long timestampNs, @NonNull Rect cropRegion, float zoomRatio, boolean corrected,
                long exposureNs, long skewNs, @Nullable float[] intrinsics,
                @Nullable float[] distortion, @Nullable float[] poseRotation,
                @Nullable float[] poseTranslation) {
            this(timestampNs, cropRegion, zoomRatio, corrected, exposureNs, skewNs, intrinsics,
                    distortion, poseRotation, poseTranslation, 0, Float.NaN);
        }

        Frame(long timestampNs, @NonNull Rect cropRegion, float zoomRatio, boolean corrected,
                long exposureNs, long skewNs, @Nullable float[] intrinsics,
                @Nullable float[] distortion, @Nullable float[] poseRotation,
                @Nullable float[] poseTranslation, int iso, float focusDiopters) {
            this.timestampNs = timestampNs;
            this.cropRegion = cropRegion;
            this.zoomRatio = zoomRatio;
            this.corrected = corrected;
            this.exposureNs = exposureNs;
            this.skewNs = skewNs;
            this.intrinsics = intrinsics;
            this.distortion = distortion;
            this.poseRotation = poseRotation;
            this.poseTranslation = poseTranslation;
            this.iso = iso;
            this.focusDiopters = focusDiopters;
        }
    }

    /**
     * What a camera says of its lens, or null where it says too little to place a ray: no
     * active array, or neither a calibration nor a focal length and sensor size to work one out
     * from.
     */
    @AnyThread
    @Nullable
    public static Lens lens(@NonNull Characteristics characteristics) {
        Rect active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (active == null || active.isEmpty()) {
            return null;
        }
        Rect lensArea = active;
        if (Build.VERSION.SDK_INT >= 28) {
            Rect preCorrection = characteristics.get(
                    CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE);
            if (preCorrection != null && !preCorrection.isEmpty()) {
                lensArea = preCorrection;
            }
        }
        float[] intrinsics = Build.VERSION.SDK_INT >= 28 ? values(characteristics.get(
                CameraCharacteristics.LENS_INTRINSIC_CALIBRATION), 5) : null;
        if (intrinsics == null || !(intrinsics[0] > 0) || !(intrinsics[1] > 0)) {
            intrinsics = estimatedIntrinsics(characteristics, lensArea);
        }
        if (intrinsics == null) {
            return null;
        }
        float[] distortion = Build.VERSION.SDK_INT >= 28 ? values(characteristics.get(
                CameraCharacteristics.LENS_DISTORTION), 5) : null;
        float[] rotation = null;
        float[] translation = null;
        if (Build.VERSION.SDK_INT >= 23) {
            rotation = values(characteristics.get(CameraCharacteristics.LENS_POSE_ROTATION), 4);
            translation = fromGyroscope(characteristics)
                    ? values(characteristics.get(CameraCharacteristics.LENS_POSE_TRANSLATION), 3)
                    : null;
        }
        return new Lens(intrinsics, distortion, rotation, translation,
                active.left - lensArea.left, active.top - lensArea.top);
    }

    /**
     * Intrinsics worked out from the focal length and the sensor's size: as many pixels to the
     * millimetre as the pixel array has across the sensor, with the optical centre in the middle
     * of the lens's pixels and no skew. A camera that does not say its pixel array is taken to be
     * all lens. Null where the camera does not say its focal length or sensor size.
     */
    @Nullable
    private static float[] estimatedIntrinsics(@NonNull Characteristics characteristics,
            @NonNull Rect lensArea) {
        float[] focalLengths = characteristics.get(
                CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF physical = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        Size pixels = characteristics.get(
                CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        if (pixels == null) {
            pixels = new Size(lensArea.width(), lensArea.height());
        }
        if (focalLengths == null || focalLengths.length == 0 || !(focalLengths[0] > 0)
                || physical == null || !(physical.getWidth() > 0) || !(physical.getHeight() > 0)
                || pixels == null || pixels.getWidth() <= 0 || pixels.getHeight() <= 0) {
            return null;
        }
        return new float[] {
                focalLengths[0] * pixels.getWidth() / physical.getWidth(),
                focalLengths[0] * pixels.getHeight() / physical.getHeight(),
                lensArea.width() / 2f, lensArea.height() / 2f, 0};
    }

    /** Whether the camera measures where its lens is from the device's gyroscope. */
    @RequiresApi(23)
    private static boolean fromGyroscope(@NonNull Characteristics characteristics) {
        if (Build.VERSION.SDK_INT < 28) {
            // Before Android 9 the position is from the main camera facing the same way.
            return false;
        }
        Integer reference = characteristics.get(CameraCharacteristics.LENS_POSE_REFERENCE);
        return reference != null
                && reference == CameraCharacteristics.LENS_POSE_REFERENCE_GYROSCOPE;
    }

    /** Hands the module what a capture result says of its frame, where it says enough. */
    @AnyThread
    public static void report(@NonNull ICameraModule module, @NonNull CaptureResult result) {
        Frame frame = frame(result);
        if (frame != null) {
            module.onFrameDetails(frame);
        }
    }

    /**
     * What a capture result says of its frame, or null where it does not say when the frame
     * was exposed or what part of the sensor it shows.
     */
    @AnyThread
    @Nullable
    static Frame frame(@NonNull CaptureResult result) {
        Long timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP);
        Rect crop = result.get(CaptureResult.SCALER_CROP_REGION);
        if (timestamp == null || crop == null || crop.isEmpty()) {
            return null;
        }
        float zoom = 1;
        if (Build.VERSION.SDK_INT >= 30) {
            Float ratio = result.get(CaptureResult.CONTROL_ZOOM_RATIO);
            if (ratio != null && ratio > 0) {
                zoom = ratio;
            }
        }
        boolean corrected = false;
        float[] intrinsics = null;
        float[] distortion = null;
        if (Build.VERSION.SDK_INT >= 28) {
            Integer mode = result.get(CaptureResult.DISTORTION_CORRECTION_MODE);
            corrected = mode != null && mode != CaptureResult.DISTORTION_CORRECTION_MODE_OFF;
            intrinsics = values(result.get(CaptureResult.LENS_INTRINSIC_CALIBRATION), 5);
            if (intrinsics != null && (!(intrinsics[0] > 0) || !(intrinsics[1] > 0))) {
                intrinsics = null;
            }
            distortion = values(result.get(CaptureResult.LENS_DISTORTION), 5);
        }
        float[] rotation = null;
        float[] translation = null;
        if (Build.VERSION.SDK_INT >= 23) {
            rotation = values(result.get(CaptureResult.LENS_POSE_ROTATION), 4);
            translation = values(result.get(CaptureResult.LENS_POSE_TRANSLATION), 3);
        }
        Long exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Long skew = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
        Float focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE);
        return new Frame(timestamp, crop, zoom, corrected, exposure == null ? 0 : exposure,
                skew == null ? 0 : skew, intrinsics, distortion, rotation, translation,
                iso(result), focus == null || focus < 0 ? Float.NaN : focus);
    }

    /**
     * A frame's ISO, or 0 where the camera does not say: the sensor's sensitivity, times the
     * boost applied after the raw image from Android 7, as Camera2 defines the output's ISO and
     * a JPEG's Exif records it.
     */
    @AnyThread
    static int iso(@NonNull CaptureResult result) {
        Integer sensitivity = result.get(CaptureResult.SENSOR_SENSITIVITY);
        if (sensitivity == null || sensitivity <= 0) {
            return 0;
        }
        Integer boost = Build.VERSION.SDK_INT >= 24
                ? result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) : null;
        return boost == null || boost <= 0 ? sensitivity : sensitivity * boost / 100;
    }

    /**
     * A frame's calibration, in its own pixels.
     *
     * @param width the frame's width, in its pixels
     * @param height the frame's height
     */
    @AnyThread
    @NonNull
    static LensCalibration calibrate(@NonNull Lens lens, @NonNull Frame frame, int width,
            int height) {
        float[] region = region(lens, frame, width, height);
        float left = region[0];
        float top = region[1];
        float scale = region[2];
        float[] k = frame.intrinsics != null ? frame.intrinsics : lens.intrinsics;
        float[] intrinsics = {k[0] * scale, k[1] * scale, (k[2] - left) * scale,
                (k[3] - top) * scale, k[4] * scale};
        float[] distortion = frame.corrected ? new float[5]
                : frame.distortion != null ? frame.distortion.clone()
                : lens.distortion == null ? null : lens.distortion.clone();
        float[] rotation = frame.poseRotation != null ? frame.poseRotation.clone()
                : lens.poseRotation == null ? null : lens.poseRotation.clone();
        // A frame's own position is only taken where the lens is measured from the gyroscope.
        float[] translation = lens.poseTranslation == null ? null
                : frame.poseTranslation != null ? frame.poseTranslation.clone()
                : lens.poseTranslation.clone();
        return new LensCalibration(intrinsics, distortion, rotation, translation, frame.skewNs,
                frame.exposureNs);
    }

    /**
     * Where a frame's top left corner is in the lens's pixels, and how many of its pixels span
     * one of the lens's: {left, top, scale}. The crop region, narrowed about its centre by the
     * zoom ratio, then cropped about its centre to the frame's shape.
     */
    @VisibleForTesting
    @NonNull
    static float[] region(@NonNull Lens lens, @NonNull Frame frame, int width, int height) {
        Rect crop = frame.cropRegion;
        float regionWidth = crop.width() / frame.zoomRatio;
        float regionHeight = crop.height() / frame.zoomRatio;
        float regionLeft = crop.left + (crop.width() - regionWidth) / 2;
        float regionTop = crop.top + (crop.height() - regionHeight) / 2;
        if (frame.corrected) {
            regionLeft += lens.activeLeft;
            regionTop += lens.activeTop;
        }
        float scale = Math.max(width / regionWidth, height / regionHeight);
        float shownWidth = width / scale;
        float shownHeight = height / scale;
        return new float[] {regionLeft + (regionWidth - shownWidth) / 2,
                regionTop + (regionHeight - shownHeight) / 2, scale};
    }

    /** A copy of exactly as many values as given, or null for none or the wrong number. */
    @Nullable
    private static float[] values(@Nullable float[] values, int count) {
        return values == null || values.length != count ? null : values.clone();
    }
}
