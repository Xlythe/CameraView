package com.xlythe.view.camera;

import android.graphics.Rect;
import android.util.Size;
import android.util.SizeF;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;

/**
 * The lens a recording is made through, as its picture's 35 mm equivalent focal length is
 * worked out from: the lens's focal length, the size of the sensor area it covers, and the zoom.
 *
 * <p>A recorded frame shows the largest centred part of the zoomed sensor area that has the
 * frame's shape, as a camera crops every stream it outputs. A device's own video stabilization
 * may crop further, which nothing here can know.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class LensGeometry {
    /** The diagonal of the 36 by 24 mm frame 35 mm equivalents are measured against. */
    static final double FULL_FRAME_DIAGONAL_MM = Math.hypot(36, 24);

    /** The lens's focal length, in millimetres. */
    private final double mFocalLengthMm;

    /** The width of the sensor area the lens covers, along its longer side, in millimetres. */
    private final double mSensorWidthMm;

    /** The height of the sensor area the lens covers, along its shorter side, in millimetres. */
    private final double mSensorHeightMm;

    /** How far the picture is zoomed in on that area: 2 shows half its width. */
    private final double mZoom;

    /**
     * @param focalLengthMm the lens's focal length, in millimetres
     * @param sensorWidthMm the width of the sensor area the lens covers, in millimetres
     * @param sensorHeightMm the height of that area, in millimetres
     * @param zoom how far the picture is zoomed in on that area
     */
    public LensGeometry(double focalLengthMm, double sensorWidthMm, double sensorHeightMm,
            double zoom) {
        mFocalLengthMm = focalLengthMm;
        mSensorWidthMm = Math.max(sensorWidthMm, sensorHeightMm);
        mSensorHeightMm = Math.min(sensorWidthMm, sensorHeightMm);
        mZoom = zoom;
    }

    /**
     * The lens as Camera2 describes it, or null where it leaves out what this needs.
     *
     * @param focalLengths the lens's focal lengths, the first being the one it starts at
     * @param physicalSize the size of the whole pixel array, in millimetres
     * @param pixelArraySize the size of the whole pixel array, in pixels
     * @param activeArray the part of the pixel array that captures the picture
     */
    @RequiresApi(21)
    @Nullable
    public static LensGeometry ofCamera2(@Nullable float[] focalLengths,
            @Nullable SizeF physicalSize, @Nullable Size pixelArraySize,
            @Nullable Rect activeArray, double zoom) {
        if (focalLengths == null || focalLengths.length == 0 || physicalSize == null) {
            return null;
        }
        double width = physicalSize.getWidth();
        double height = physicalSize.getHeight();
        if (pixelArraySize != null && activeArray != null && pixelArraySize.getWidth() > 0
                && pixelArraySize.getHeight() > 0) {
            width *= activeArray.width() / (double) pixelArraySize.getWidth();
            height *= activeArray.height() / (double) pixelArraySize.getHeight();
        }
        return new LensGeometry(focalLengths[0], width, height, zoom);
    }

    /**
     * The lens as the old camera API describes it, by its focal length and the angles its whole
     * sensor sees, or null where those are not sound.
     *
     * @param horizontalDegrees the angle of view across the sensor's longer side
     * @param verticalDegrees the angle of view across its shorter side
     */
    @Nullable
    public static LensGeometry ofViewAngles(double focalLengthMm, double horizontalDegrees,
            double verticalDegrees, double zoom) {
        if (!(focalLengthMm > 0) || !(horizontalDegrees > 0) || !(horizontalDegrees < 180)
                || !(verticalDegrees > 0) || !(verticalDegrees < 180)) {
            return null;
        }
        return new LensGeometry(focalLengthMm,
                2 * focalLengthMm * Math.tan(Math.toRadians(horizontalDegrees) / 2),
                2 * focalLengthMm * Math.tan(Math.toRadians(verticalDegrees) / 2), zoom);
    }

    /**
     * The 35 mm equivalent focal length of a frame of the given size, to the nearest
     * millimetre: the lens's focal length scaled by how much smaller the diagonal of the sensor
     * area the frame shows is than a 36 by 24 mm frame's. 0 where the lens or the frame is not
     * sound.
     */
    public int focalLength35mm(int frameWidth, int frameHeight) {
        if (!(mFocalLengthMm > 0) || !(mSensorHeightMm > 0) || !(mZoom > 0) || frameWidth <= 0
                || frameHeight <= 0) {
            return 0;
        }
        double shape = Math.max(frameWidth, frameHeight)
                / (double) Math.min(frameWidth, frameHeight);
        double width = mSensorWidthMm / mZoom;
        double height = mSensorHeightMm / mZoom;
        if (width / height > shape) {
            width = height * shape;
        } else {
            height = width / shape;
        }
        return (int) Math.round(mFocalLengthMm * FULL_FRAME_DIAGONAL_MM
                / Math.hypot(width, height));
    }
}
