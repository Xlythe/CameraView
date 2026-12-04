package com.xlythe.view.camera;

import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.Size;
import android.util.SizeF;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;

/**
 * The center-crop mapping every consumer of a camera buffer in this library shares.
 *
 * <p>A camera hands out buffers in sensor orientation at whatever aspect ratio it was asked for,
 * which is rarely the shape of the view showing them. Everything that draws or measures against
 * those buffers - the preview, a video stream being played back, and anything analysing frames -
 * needs the same answer: where does a pixel of the buffer land in the view, once the buffer has
 * been turned upright, mirrored if the lens faces the user, and scaled up until it covers the view
 * without being distorted.</p>
 *
 * <p>Keeping that in one place matters because the mapping is easy to get subtly wrong and hard to
 * notice: a preview that is rotated twice, or stretched by the difference between two aspect
 * ratios, still looks like a camera.</p>
 *
 * <p>Media played back rather than previewed is placed by {@link ImageView}'s scale types
 * instead, through {@link #place} and {@link #scaleType}.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class TransformMath {
    /** How far a focus or metering area reaches either side of center, in both axes. */
    private static final int METERING_RANGE = 1000;

    /** The side of a metering area at a coefficient of one: a sixth of the frame. */
    private static final int DEFAULT_METERING_SIZE = 300;

    private TransformMath() {}

    /**
     * Maps a point on a view onto the area a camera should focus or meter on.
     *
     * <p>Every backend here takes those areas in the same space - -1000 to 1000 across the
     * sensor, in the sensor's own orientation - so the point has to be turned to match the sensor
     * before it is normalized, which is what {@code relativeCameraOrientation} is for. The result
     * is an area rather than a point because a camera meters over a region, and the region is
     * clamped into range, so a tap near an edge produces a smaller area rather than one the
     * camera will reject.</p>
     *
     * @param relativeCameraOrientation degrees the camera's frame is turned relative to the view
     * @param coefficient scales the area; a metering area is conventionally larger than the focus
     *     area inside it
     * @return the area, or an empty one when the view has no size
     */
    @NonNull
    public static Rect meteringArea(float x, float y, int viewWidth, int viewHeight,
            int relativeCameraOrientation, float coefficient) {
        return meteringArea(x, y, viewWidth, viewHeight, relativeCameraOrientation,
                null /* the view shows the whole frame */, coefficient);
    }

    /**
     * {@link #meteringArea(float, float, int, int, int, float)} for a view that shows a frame of
     * this shape center-cropped, as the preview does. The point is placed on the part of the
     * frame the view shows, through the same {@link #centerCrop} the preview and the faces use,
     * rather than spread over the whole frame as if the view showed all of it.
     *
     * @param frame the frame the camera's areas span, in the camera's own orientation, or null
     *     when the view shows all of it
     */
    @NonNull
    public static Rect meteringArea(float x, float y, int viewWidth, int viewHeight,
            int relativeCameraOrientation, @Nullable RectF frame, float coefficient) {
        if (viewWidth <= 0 || viewHeight <= 0) {
            return new Rect();
        }

        int rotation = within360(relativeCameraOrientation);
        // Where the whole frame lies on the view: past its edges where the view crops it.
        RectF shown = shownFrame(viewWidth, viewHeight, rotation, frame);
        x -= shown.left;
        y -= shown.top;
        float width = shown.width();
        float height = shown.height();
        if (rotation == 90 || rotation == 270) {
            // Sideways relative to the view, so the sensor's axes are the view's transposed.
            float swapped = width;
            width = height;
            height = swapped;
            swapped = x;
            x = y;
            y = swapped;
        }
        if (rotation == 180 || rotation == 270) {
            x = width - x;
            y = height - y;
        }

        float centerX = -METERING_RANGE + 2 * METERING_RANGE * (x / width);
        float centerY = -METERING_RANGE + 2 * METERING_RANGE * (y / height);
        int size = (int) (DEFAULT_METERING_SIZE * coefficient);

        Rect area = new Rect();
        area.left = (int) centerX - size / 2;
        area.top = (int) centerY - size / 2;
        area.right = area.left + size;
        area.bottom = area.top + size;

        area.left = clampToMeteringRange(area.left);
        area.top = clampToMeteringRange(area.top);
        area.right = clampToMeteringRange(area.right);
        area.bottom = clampToMeteringRange(area.bottom);
        return area;
    }

    /**
     * The region of a view a focus or metering area covers: the inverse of {@link #meteringArea}.
     *
     * <p>This is what an app drawing over the preview needs, and it is a truer answer than the
     * point that was touched: an area near an edge has been clamped into the camera's range, and
     * this reports where the camera is actually looking rather than where the finger was.</p>
     *
     * @return the region in view coordinates, or an empty one when the view has no size
     */
    @NonNull
    public static RectF viewArea(@NonNull Rect meteringArea, int viewWidth, int viewHeight,
            int relativeCameraOrientation) {
        return viewArea(meteringArea, viewWidth, viewHeight, relativeCameraOrientation,
                null /* the view shows the whole frame */);
    }

    /**
     * {@link #viewArea(Rect, int, int, int)} for a view that shows a frame of this shape
     * center-cropped: the inverse of
     * {@link #meteringArea(float, float, int, int, int, RectF, float)}.
     *
     * @param frame the frame the camera's areas span, in the camera's own orientation, or null
     *     when the view shows all of it
     */
    @NonNull
    public static RectF viewArea(@NonNull Rect meteringArea, int viewWidth, int viewHeight,
            int relativeCameraOrientation, @Nullable RectF frame) {
        if (viewWidth <= 0 || viewHeight <= 0) {
            return new RectF();
        }

        int rotation = within360(relativeCameraOrientation);
        boolean transposed = rotation == 90 || rotation == 270;
        RectF shown = shownFrame(viewWidth, viewHeight, rotation, frame);
        float width = transposed ? shown.height() : shown.width();
        float height = transposed ? shown.width() : shown.height();

        float left = denormalize(meteringArea.left, width);
        float right = denormalize(meteringArea.right, width);
        float top = denormalize(meteringArea.top, height);
        float bottom = denormalize(meteringArea.bottom, height);
        if (rotation == 180 || rotation == 270) {
            left = width - left;
            right = width - right;
            top = height - top;
            bottom = height - bottom;
        }

        // Undoing the transposition swaps which axis each pair belongs to, and either flip above
        // reverses a pair's order, so the corners are sorted back into a rectangle at the end.
        RectF area = transposed
                ? new RectF(top, left, bottom, right)
                : new RectF(left, top, right, bottom);
        area.sort();
        area.offset(shown.left, shown.top);
        return area;
    }

    /**
     * Where a whole frame lies on a view that shows it turned and center-cropped, in view
     * coordinates: the view itself when there is no frame to crop.
     */
    @NonNull
    private static RectF shownFrame(int viewWidth, int viewHeight, int rotation,
            @Nullable RectF frame) {
        if (frame == null || frame.isEmpty()) {
            return new RectF(0, 0, viewWidth, viewHeight);
        }
        RectF shown = new RectF(frame);
        centerCrop(frame, rotation, false /* areas are never mirrored here */,
                viewWidth, viewHeight).mapRect(shown);
        return shown;
    }

    private static float denormalize(int metering, float viewSize) {
        return viewSize * (metering + METERING_RANGE) / (2 * METERING_RANGE);
    }

    private static int clampToMeteringRange(int value) {
        return Math.min(Math.max(value, -METERING_RANGE), METERING_RANGE);
    }

    /**
     * The angle of view a lens of this focal length sees across a sensor of this size.
     *
     * <p>Both arguments are in the same unit - millimetres, as a camera reports them - and which
     * dimension of the sensor is passed in decides whether the answer is the horizontal or the
     * vertical angle.</p>
     *
     * @return the angle in degrees, or 0 when either measurement is missing
     */
    public static float fieldOfViewDegrees(float sensorSizeMm, float focalLengthMm) {
        if (sensorSizeMm <= 0f || focalLengthMm <= 0f) {
            return 0f;
        }
        return (float) Math.toDegrees(2 * Math.atan(sensorSizeMm / (2 * focalLengthMm)));
    }

    /**
     * The angle of view of a camera2 camera's frames, from what it publishes.
     *
     * <p>A frame is the largest rectangle of its shape that fits the active array, so the angle is
     * the active array's. The lens's own calibration says it best, as a focal length in the
     * array's pixels, and is used where the camera publishes one. Otherwise the focal length in
     * millimetres is taken over the active array's share of the physical sensor: the physical
     * size covers every pixel, including the margin round the active array that frames never
     * show.</p>
     *
     * @param horizontal across the sensor's width, or else down its height
     * @param intrinsics {@code LENS_INTRINSIC_CALIBRATION}: the focal lengths across and down in
     *     pixels, then the principal point and skew; or null
     * @param activeArray {@code SENSOR_INFO_ACTIVE_ARRAY_SIZE}, or null
     * @param pixelArray {@code SENSOR_INFO_PIXEL_ARRAY_SIZE}, or null
     * @param physicalSize {@code SENSOR_INFO_PHYSICAL_SIZE}, in millimetres, or null
     * @param focalLengthMm the focal length the camera uses at a zoom ratio of one
     * @return the angle in degrees, or 0 when the camera does not publish enough
     */
    @RequiresApi(21)
    public static float fieldOfViewDegrees(boolean horizontal, @Nullable float[] intrinsics,
            @Nullable Rect activeArray, @Nullable Size pixelArray, @Nullable SizeF physicalSize,
            float focalLengthMm) {
        int activePixels = activeArray == null ? 0
                : horizontal ? activeArray.width() : activeArray.height();
        if (intrinsics != null && intrinsics.length >= 2 && activePixels > 0) {
            float focalPixels = horizontal ? intrinsics[0] : intrinsics[1];
            if (focalPixels > 0f) {
                float degrees = (float) Math.toDegrees(
                        2 * Math.atan(activePixels / (2.0 * focalPixels)));
                // A calibration that puts the angle somewhere no lens is was never filled in.
                if (degrees >= 5f && degrees <= 170f) {
                    return degrees;
                }
            }
        }
        if (physicalSize == null) {
            return 0f;
        }
        float sensorMm = horizontal ? physicalSize.getWidth() : physicalSize.getHeight();
        int allPixels = pixelArray == null ? 0
                : horizontal ? pixelArray.getWidth() : pixelArray.getHeight();
        if (activePixels > 0 && allPixels >= activePixels) {
            sensorMm *= (float) activePixels / allPixels;
        }
        return fieldOfViewDegrees(sensorMm, focalLengthMm);
    }

    /**
     * The angle of view that is left after zooming in.
     *
     * <p>Zoom is a crop, so it narrows what the camera sees. It does not narrow it in proportion
     * to the zoom ratio, though - halving the visible width halves the tangent of the half-angle,
     * not the angle - which is why anything drawn over the preview by bearing has to go through
     * this rather than dividing.</p>
     *
     * @return the angle in degrees, or 0 when either argument is missing
     */
    public static float zoomedFieldOfViewDegrees(float fieldOfViewDegrees, float zoomRatio) {
        if (fieldOfViewDegrees <= 0f || zoomRatio <= 0f) {
            return 0f;
        }
        if (zoomRatio == 1f) {
            return fieldOfViewDegrees;
        }
        double halfAngle = Math.toRadians(fieldOfViewDegrees) / 2;
        return (float) Math.toDegrees(2 * Math.atan(Math.tan(halfAngle) / zoomRatio));
    }

    /** Normalizes any rotation, including negative ones, into [0, 360). */
    public static int within360(int rotationDegrees) {
        return ((rotationDegrees % 360) + 360) % 360;
    }

    /** Swaps a size's dimensions for the quarter turns that transpose them. */
    @RequiresApi(21)
    @NonNull
    public static Size rotateSize(@NonNull Size size, int rotationDegrees) {
        int rotation = within360(rotationDegrees);
        return rotation == 90 || rotation == 270
                ? new Size(size.getHeight(), size.getWidth())
                : size;
    }

    /**
     * Maps a region of a camera buffer onto a view, upright and filling it.
     *
     * <p>The region is rotated by {@code rotationDegrees}, flipped horizontally when
     * {@code mirrored}, then scaled by the larger of the two axis ratios so the view is covered
     * and the overflow is split evenly on both sides. Pixels outside the view are the crop.</p>
     *
     * @param crop the region of the buffer to show, in buffer pixels
     * @return the mapping, or an identity matrix when the crop or the view is empty
     */
    @NonNull
    public static Matrix centerCrop(
            @NonNull RectF crop, int rotationDegrees, boolean mirrored,
            int viewWidth, int viewHeight) {
        return center(crop, rotationDegrees, mirrored, viewWidth, viewHeight, true);
    }

    /**
     * Maps a region of a buffer into a view the way {@link #centerCrop} does, except that it is
     * scaled by the smaller of the two axis ratios, so all of it shows and the view is
     * letterboxed instead.
     *
     * @return the mapping, or an identity matrix when the crop or the view is empty
     */
    @NonNull
    public static Matrix centerInside(
            @NonNull RectF crop, int rotationDegrees, boolean mirrored,
            int viewWidth, int viewHeight) {
        return center(crop, rotationDegrees, mirrored, viewWidth, viewHeight, false);
    }

    @NonNull
    private static Matrix center(@NonNull RectF crop, int rotationDegrees, boolean mirrored,
            int viewWidth, int viewHeight, boolean cover) {
        Matrix bufferToView = new Matrix();
        if (crop.isEmpty() || viewWidth <= 0 || viewHeight <= 0) {
            return bufferToView;
        }
        RectF oriented = orient(bufferToView, crop, rotationDegrees, mirrored);

        float scaleX = viewWidth / oriented.width();
        float scaleY = viewHeight / oriented.height();
        float scale = cover ? Math.max(scaleX, scaleY) : Math.min(scaleX, scaleY);
        bufferToView.postScale(scale, scale);
        bufferToView.postTranslate(
                (viewWidth - oriented.width() * scale) / 2f,
                (viewHeight - oriented.height() * scale) / 2f);
        return bufferToView;
    }

    /**
     * Maps a region of a buffer into a view upright, then places it as {@link ImageView} places a
     * drawable of the upright region's size for a scale type. See {@link #scaleType}.
     *
     * @param crop the region of the buffer to show, in buffer pixels
     * @return the mapping, or an identity matrix when the crop or the view is empty
     */
    @NonNull
    public static Matrix place(@NonNull RectF crop, int rotationDegrees, boolean mirrored,
            int viewWidth, int viewHeight, @NonNull ImageView.ScaleType scaleType) {
        Matrix bufferToView = new Matrix();
        if (crop.isEmpty() || viewWidth <= 0 || viewHeight <= 0) {
            return bufferToView;
        }
        RectF oriented = orient(bufferToView, crop, rotationDegrees, mirrored);
        bufferToView.postConcat(scaleType(scaleType, oriented.width(), oriented.height(),
                viewWidth, viewHeight));
        return bufferToView;
    }

    /**
     * Turns a buffer's region upright, its top left corner at the origin.
     *
     * @param bufferToView takes the rotation, the mirroring and the move to the origin
     * @return the upright region's bounds before the move, whose size is the upright size
     */
    @NonNull
    private static RectF orient(@NonNull Matrix bufferToView, @NonNull RectF crop,
            int rotationDegrees, boolean mirrored) {
        bufferToView.postTranslate(-crop.centerX(), -crop.centerY());
        bufferToView.postRotate(rotationDegrees);
        if (mirrored) {
            bufferToView.postScale(-1f, 1f);
        }

        // The crop is now centered on the origin, so this rectangle is the crop's size after
        // rotation: the shape that has to be placed in the view.
        RectF oriented = new RectF(crop);
        bufferToView.mapRect(oriented);
        bufferToView.postTranslate(-oriented.left, -oriented.top);
        return oriented;
    }

    /**
     * Places content of a size in a view as {@link ImageView} places a drawable of that size,
     * with no padding and no image matrix of its own:
     *
     * <ul>
     *   <li>{@link ImageView.ScaleType#MATRIX} leaves it unscaled in the top left corner;</li>
     *   <li>{@link ImageView.ScaleType#FIT_XY}, {@link ImageView.ScaleType#FIT_START},
     *       {@link ImageView.ScaleType#FIT_CENTER} and {@link ImageView.ScaleType#FIT_END} are
     *       {@link Matrix.ScaleToFit}'s FILL, START, CENTER and END;</li>
     *   <li>{@link ImageView.ScaleType#CENTER} centres it unscaled,
     *       {@link ImageView.ScaleType#CENTER_CROP} scales it to cover the view and
     *       {@link ImageView.ScaleType#CENTER_INSIDE} scales it down, never up, to fit inside;
     *       these three round the offset to whole pixels, as ImageView does.</li>
     * </ul>
     *
     * <p>ImageView stretches FIT_XY through the drawable's bounds rather than its matrix; here
     * the stretch is in the matrix, which lands the content in the same place.</p>
     *
     * @return the mapping from content pixels to view pixels, or an identity matrix when the
     *     content or the view is empty
     */
    @NonNull
    public static Matrix scaleType(@NonNull ImageView.ScaleType scaleType, float contentWidth,
            float contentHeight, int viewWidth, int viewHeight) {
        Matrix matrix = new Matrix();
        if (contentWidth <= 0 || contentHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) {
            return matrix;
        }
        switch (scaleType) {
            case MATRIX:
                break;
            case CENTER:
                matrix.setTranslate(Math.round((viewWidth - contentWidth) * 0.5f),
                        Math.round((viewHeight - contentHeight) * 0.5f));
                break;
            case CENTER_CROP: {
                float scale;
                float dx = 0;
                float dy = 0;
                if (contentWidth * viewHeight > viewWidth * contentHeight) {
                    scale = viewHeight / contentHeight;
                    dx = (viewWidth - contentWidth * scale) * 0.5f;
                } else {
                    scale = viewWidth / contentWidth;
                    dy = (viewHeight - contentHeight * scale) * 0.5f;
                }
                matrix.setScale(scale, scale);
                matrix.postTranslate(Math.round(dx), Math.round(dy));
                break;
            }
            case CENTER_INSIDE: {
                float scale = contentWidth <= viewWidth && contentHeight <= viewHeight
                        ? 1f
                        : Math.min(viewWidth / contentWidth, viewHeight / contentHeight);
                matrix.setScale(scale, scale);
                matrix.postTranslate(Math.round((viewWidth - contentWidth * scale) * 0.5f),
                        Math.round((viewHeight - contentHeight * scale) * 0.5f));
                break;
            }
            default:
                matrix.setRectToRect(new RectF(0, 0, contentWidth, contentHeight),
                        new RectF(0, 0, viewWidth, viewHeight), scaleToFit(scaleType));
                break;
        }
        return matrix;
    }

    /** The {@link Matrix.ScaleToFit} a FIT_ scale type is. */
    @NonNull
    private static Matrix.ScaleToFit scaleToFit(@NonNull ImageView.ScaleType scaleType) {
        switch (scaleType) {
            case FIT_XY:
                return Matrix.ScaleToFit.FILL;
            case FIT_START:
                return Matrix.ScaleToFit.START;
            case FIT_END:
                return Matrix.ScaleToFit.END;
            default:
                return Matrix.ScaleToFit.CENTER;
        }
    }

    /**
     * Re-expresses a buffer-to-view mapping as a TextureView transform.
     *
     * <p>A TextureView has already stretched the whole buffer over its own bounds by the time its
     * transform is applied, so a transform is relative to that stretch rather than to the buffer.
     * Undoing the stretch first turns a mapping stated in buffer pixels into one TextureView can
     * use.</p>
     *
     * @return the transform, or an identity matrix when the buffer or the view is empty
     */
    @NonNull
    public static Matrix asTextureTransform(
            @NonNull Matrix bufferToView, int bufferWidth, int bufferHeight,
            int viewWidth, int viewHeight) {
        Matrix identity = new Matrix();
        if (bufferWidth <= 0 || bufferHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) {
            return identity;
        }

        Matrix defaultBufferToView = new Matrix();
        defaultBufferToView.setRectToRect(
                new RectF(0f, 0f, bufferWidth, bufferHeight),
                new RectF(0f, 0f, viewWidth, viewHeight),
                Matrix.ScaleToFit.FILL);
        Matrix viewToBuffer = new Matrix();
        if (!defaultBufferToView.invert(viewToBuffer)) {
            return identity;
        }

        Matrix textureTransform = new Matrix();
        textureTransform.setConcat(bufferToView, viewToBuffer);
        return textureTransform;
    }
}
