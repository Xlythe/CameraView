package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Rect;
import android.os.Build;

import androidx.annotation.AnyThread;
import androidx.annotation.IntRange;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * Cuts a picture down to the shape of the view that showed it, which is what matching the
 * preview's aspect ratio promises: the picture shows what the view showed. CameraX crops through
 * its view port. The other backends take a still of the preview's shape where the camera has
 * one, and this cuts away the rest where it has none, as for a landscape view on a TV while the
 * device is held upright.
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class PictureCrop {
    /**
     * The least a crop trims from a side, as a fraction of it. Cutting a sliver nobody would
     * notice costs a whole decode and encode, and the quality the encode loses.
     */
    @VisibleForTesting
    static final float MIN_TRIM = 0.01f;

    private PictureCrop() {}

    /**
     * The centred part of an image that has a shape once it is turned upright.
     *
     * @param width the image's width, as stored
     * @param height its height, as stored
     * @param rotation how far it is turned clockwise to stand upright: 0, 90, 180 or 270
     * @param shapeWidth the shape's upright width, or 0 for no shape
     * @param shapeHeight its upright height, or 0 for no shape
     * @return the part to keep, in stored coordinates, or null to keep it all
     */
    @AnyThread
    @Nullable
    public static Rect centerCrop(int width, int height, int rotation, int shapeWidth,
            int shapeHeight) {
        if (width <= 0 || height <= 0 || shapeWidth <= 0 || shapeHeight <= 0) {
            return null;
        }
        if (((rotation % 360 + 360) % 360) % 180 != 0) {
            // A quarter turn, so the stored image is the shape lying on its side.
            int upright = shapeWidth;
            shapeWidth = shapeHeight;
            shapeHeight = upright;
        }
        int cropWidth = width;
        int cropHeight = height;
        if ((long) width * shapeHeight > (long) height * shapeWidth) {
            cropWidth = (int) Math.round((double) height * shapeWidth / shapeHeight);
        } else {
            cropHeight = (int) Math.round((double) width * shapeHeight / shapeWidth);
        }
        if (width - cropWidth < width * MIN_TRIM && height - cropHeight < height * MIN_TRIM) {
            return null;
        }
        int left = (width - cropWidth) / 2;
        int top = (height - cropHeight) / 2;
        return new Rect(left, top, left + cropWidth, top + cropHeight);
    }

    /**
     * A JPEG cut down to a shape and encoded again. Only the part kept is decoded, which keeps
     * the rest of the sensor's pixels out of memory. From Android 14 the decoder crops an Ultra
     * HDR picture's gain map with it, and the encoder writes it back.
     *
     * @param rotation how far the JPEG is turned clockwise to stand upright
     * @param shapeWidth the shape's upright width, or 0 for no shape
     * @param shapeHeight its upright height, or 0 for no shape
     * @param quality the quality to encode the cropped picture at
     * @return the cropped JPEG, or the one given when there is nothing to cut
     * @throws IOException if the JPEG does not decode, or the crop does not encode
     */
    @WorkerThread
    @NonNull
    public static byte[] cropJpeg(@NonNull byte[] jpeg, int rotation, int shapeWidth,
            int shapeHeight, @IntRange(from = 0, to = 100) int quality) throws IOException {
        if (shapeWidth <= 0 || shapeHeight <= 0) {
            return jpeg;
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
        Rect crop = centerCrop(bounds.outWidth, bounds.outHeight, rotation, shapeWidth,
                shapeHeight);
        if (crop == null) {
            return jpeg;
        }
        BitmapRegionDecoder decoder = newDecoder(jpeg);
        if (decoder == null) {
            throw new IOException("The JPEG does not decode");
        }
        Bitmap bitmap;
        try {
            bitmap = decoder.decodeRegion(crop, null);
        } finally {
            decoder.recycle();
        }
        if (bitmap == null) {
            throw new IOException("The JPEG does not decode");
        }
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)) {
                throw new IOException("The cropped JPEG does not encode");
            }
            return output.toByteArray();
        } finally {
            bitmap.recycle();
        }
    }

    @Nullable
    private static BitmapRegionDecoder newDecoder(@NonNull byte[] jpeg) throws IOException {
        return Build.VERSION.SDK_INT >= 31
                ? BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.length)
                : BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.length, false);
    }
}
