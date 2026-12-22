package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Rect;
import android.os.Build;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.IntRange;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import static com.xlythe.view.camera.ICameraModule.TAG;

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
     * Cuts a JPEG down to a shape in place, encoded again with the camera's metadata copied
     * across as {@link MediaTags#copyTo} copies it: the whole Exif, with the exposure and white
     * balance the camera wrote, and the XMP. Only the part kept is decoded, which keeps the rest
     * of the sensor's pixels out of memory. From Android 14 the decoder crops an Ultra HDR
     * picture's gain map with it, and the encoder writes it back.
     *
     * @param rotation how far the JPEG is turned clockwise to stand upright
     * @param shapeWidth the shape's upright width, or 0 for no shape
     * @param shapeHeight its upright height, or 0 for no shape
     * @param quality the quality to encode the cropped picture at
     * @return whether the picture was cut, which it is not when it already has the shape
     * @throws IOException if the JPEG does not decode, or the crop does not encode or save, which
     *     leaves the picture whole
     */
    @WorkerThread
    public static boolean cropJpeg(@NonNull File file, int rotation, int shapeWidth,
            int shapeHeight, @IntRange(from = 0, to = 100) int quality) throws IOException {
        if (shapeWidth <= 0 || shapeHeight <= 0) {
            return false;
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        Rect crop = centerCrop(bounds.outWidth, bounds.outHeight, rotation, shapeWidth,
                shapeHeight);
        if (crop == null) {
            return false;
        }
        // Own the stream so a failed decode cannot keep the camera's cache file open
        // when a RAW+JPEG capture is filed or discarded.
        Bitmap bitmap;
        try (InputStream input = new FileInputStream(file)) {
            BitmapRegionDecoder decoder = newDecoder(input);
            if (decoder == null) {
                throw new IOException("The JPEG does not decode");
            }
            try {
                bitmap = decoder.decodeRegion(crop, null);
            } finally {
                decoder.recycle();
            }
        }
        if (bitmap == null) {
            throw new IOException("The JPEG does not decode");
        }
        // Beside the picture, so that a rename puts it in the picture's place.
        File cropped = File.createTempFile("crop-", "-" + file.getName(),
                file.getAbsoluteFile().getParentFile());
        try {
            try (OutputStream output = new FileOutputStream(cropped)) {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)) {
                    throw new IOException("The cropped JPEG does not encode");
                }
            } finally {
                bitmap.recycle();
            }
            MediaTags tags = MediaTags.open(cropped);
            if (!MediaTags.open(file).copyTo(tags)) {
                Log.w(TAG, "Some of the picture's metadata did not survive its crop");
            }
            tags.save();
            replace(cropped, file);
            return true;
        } finally {
            if (cropped.exists() && !cropped.delete()) {
                cropped.deleteOnExit();
            }
        }
    }

    /** Encodes part of a picture as a HEIF. A seam for the tests, which count the encodes. */
    @VisibleForTesting
    interface HeifRegionEncoder {
        void encode(@NonNull File picture, @NonNull Rect region, int quality,
                @NonNull File heif) throws IOException;
    }

    /** The device's own encoder, used for every crop outside the tests; null before API 28. */
    @VisibleForTesting
    @Nullable
    static HeifRegionEncoder sHeifEncoder =
            Build.VERSION.SDK_INT >= 28 ? HeifEncoder::encodeRegion : null;

    /**
     * Cuts a HEIF down to a shape in place, encoded once more as a HEIF rather than through a
     * JPEG that a HEIF is then made from again. As {@link #cropJpeg} does, it decodes only the
     * part kept, a row of tiles at a time, and copies the metadata across: the whole Exif and
     * the XMP, and the rotation, which the HEIF keeps as its own. The part is given the bytes a
     * HEIF made from a JPEG of it at the quality would be, which is how a camera's HEIC ends up
     * as one encode at the quality asked for.
     *
     * @param rotation how far the HEIF is turned clockwise to stand upright, as its pixels are
     *     stored
     * @param shapeWidth the shape's upright width, or 0 for no shape
     * @param shapeHeight its upright height, or 0 for no shape
     * @param quality the quality to encode the cropped picture at
     * @return whether the picture was cut, which it is not when it already has the shape
     * @throws IOException if the HEIF does not decode, or the crop does not encode or save,
     *     which leaves the picture whole
     */
    @WorkerThread
    public static boolean cropHeif(@NonNull File file, int rotation, int shapeWidth,
            int shapeHeight, @IntRange(from = 0, to = 100) int quality) throws IOException {
        HeifRegionEncoder encoder = sHeifEncoder;
        if (encoder == null) {
            throw new IOException("This device cannot write a HEIF");
        }
        if (shapeWidth <= 0 || shapeHeight <= 0) {
            return false;
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        Rect crop = centerCrop(bounds.outWidth, bounds.outHeight, rotation, shapeWidth,
                shapeHeight);
        if (crop == null) {
            return false;
        }
        // Beside the picture, so that a rename puts it in the picture's place.
        File cropped = File.createTempFile("crop-", "-" + file.getName(),
                file.getAbsoluteFile().getParentFile());
        try {
            encoder.encode(file, crop, quality, cropped);
            MediaTags tags = MediaTags.open(cropped);
            if (!MediaTags.open(file).copyTo(tags)) {
                Log.w(TAG, "Some of the picture's metadata did not survive its crop");
            }
            tags.save();
            replace(cropped, file);
            return true;
        } finally {
            if (cropped.exists() && !cropped.delete()) {
                cropped.deleteOnExit();
            }
        }
    }

    /** Puts the cropped picture where the whole one was. */
    @WorkerThread
    private static void replace(@NonNull File cropped, @NonNull File file) throws IOException {
        if (cropped.renameTo(file)) {
            return;
        }
        // Where a rename cannot replace a file, as on some filesystems, the crop is written over
        // it. Deleting it first could fail to free its name while another process has it open.
        try (InputStream input = new FileInputStream(cropped);
                OutputStream output = new FileOutputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                output.write(buffer, 0, read);
            }
        }
    }

    @Nullable
    private static BitmapRegionDecoder newDecoder(@NonNull InputStream input) throws IOException {
        return Build.VERSION.SDK_INT >= 31
                ? BitmapRegionDecoder.newInstance(input)
                : BitmapRegionDecoder.newInstance(input, false);
    }
}
