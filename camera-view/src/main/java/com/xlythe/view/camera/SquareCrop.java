package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Rect;
import android.os.Handler;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import static com.xlythe.view.camera.ICameraModule.TAG;

/**
 * Crops a picture to its centre square, for {@link CameraView.AspectRatio#RATIO_1_1}: the picture
 * is taken at 4:3 and cut down afterwards, so every backend gives the same square. The crop is
 * taken from the stored pixels, before any Exif turn, and a centred square is the same square
 * however the picture is turned, so the orientation tag still holds.
 */
final class SquareCrop {
    /** One thread for every crop, so pictures reach the app in the order they were taken. */
    private static final Executor EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "CameraView-SquareCrop");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * The most pixels a square is read at, 96 MB as ARGB: a 4:3 picture up to 32 MP is cropped
     * whole, and a larger one, as a full-resolution sensor takes, is halved in each side to fit.
     */
    @VisibleForTesting
    static final long MAX_SQUARE_PIXELS = 24_000_000L;

    private SquareCrop() {}

    /**
     * Crops a picture on the crop thread, then runs {@code then} on a handler's thread, once the
     * picture is square or has kept its shape.
     */
    @AnyThread
    static void cropThen(@NonNull File file, int quality, @NonNull Handler handler,
            @NonNull Runnable then) {
        EXECUTOR.execute(() -> {
            crop(file, quality);
            handler.post(then);
        });
    }

    /**
     * Whether a picture is one this crops: a JPEG, other than one whose crop would lose what it
     * carries beyond its pixels, an Ultra HDR gain map or a motion photo's clip.
     */
    @AnyThread
    static boolean applies(@NonNull File file, @NonNull CameraView.PictureFormat format,
            boolean motionPhoto) {
        if (format == CameraView.PictureFormat.ULTRA_HDR || motionPhoto) {
            return false;
        }
        return isJpeg(file);
    }

    /**
     * Crops a JPEG to its centre square in place, written at a quality, with its metadata kept.
     * A picture already square is left as it is.
     *
     * @return whether the picture is now square
     */
    @WorkerThread
    static boolean crop(@NonNull File file, int quality) {
        // Named with the picture's own extension, which is how its metadata's format is told.
        File cropped = new File(file.getParentFile(), "square-" + file.getName());
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getPath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                throw new IOException("Could not read the picture's size");
            }
            if (bounds.outWidth == bounds.outHeight) {
                return true;
            }
            Bitmap bitmap = decodeSquare(file, bounds.outWidth, bounds.outHeight);
            try (OutputStream out = new FileOutputStream(cropped)) {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                    throw new IOException("Could not encode the square");
                }
            } finally {
                bitmap.recycle();
            }
            MediaTags original = MediaTags.open(file);
            MediaTags squared = MediaTags.open(cropped);
            if (!original.copyTo(squared)) {
                Log.w(TAG, "Some of the picture's metadata did not survive the square crop");
            }
            squared.save();
            replace(cropped, file);
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Could not crop " + file + " to a square; it keeps its shape", e);
            if (cropped.exists() && !cropped.delete()) {
                cropped.deleteOnExit();
            }
            return false;
        }
    }

    /**
     * The picture's centre square, read alone where the decoder can, and halved in each side
     * until it is within {@link #MAX_SQUARE_PIXELS}.
     */
    @NonNull
    private static Bitmap decodeSquare(@NonNull File file, int width, int height)
            throws IOException {
        Rect square = centreSquare(width, height);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sampleSize(square.width());
        try {
            @SuppressWarnings("deprecation")
            BitmapRegionDecoder decoder = BitmapRegionDecoder.newInstance(file.getPath(), false);
            try {
                Bitmap region = decoder.decodeRegion(square, options);
                if (region != null) {
                    return region;
                }
            } finally {
                decoder.recycle();
            }
        } catch (IOException | RuntimeException e) {
            Log.d(TAG, "The picture's square cannot be read alone; reading it whole", e);
        }
        Bitmap whole = BitmapFactory.decodeFile(file.getPath(), options);
        if (whole == null) {
            throw new IOException("Could not decode the picture");
        }
        Rect scaled = centreSquare(whole.getWidth(), whole.getHeight());
        Bitmap cropped = Bitmap.createBitmap(
                whole, scaled.left, scaled.top, scaled.width(), scaled.height());
        if (cropped != whole) {
            whole.recycle();
        }
        return cropped;
    }

    /**
     * How much a square is shrunk to be read: by halves, until it is within
     * {@link #MAX_SQUARE_PIXELS}, as a full-resolution picture's can be past.
     */
    @VisibleForTesting
    static int sampleSize(int side) {
        int sample = 1;
        while ((long) (side / sample) * (side / sample) > MAX_SQUARE_PIXELS) {
            sample *= 2;
        }
        return sample;
    }

    /** The centred square of a picture's stored pixels. */
    @VisibleForTesting
    @NonNull
    static Rect centreSquare(int width, int height) {
        int side = Math.min(width, height);
        int left = (width - side) / 2;
        int top = (height - side) / 2;
        return new Rect(left, top, left + side, top + side);
    }

    /** Whether a file starts as a JPEG does. */
    private static boolean isJpeg(@NonNull File file) {
        try (InputStream in = new FileInputStream(file)) {
            return in.read() == 0xFF && in.read() == 0xD8;
        } catch (IOException e) {
            return false;
        }
    }

    /** Puts the cropped picture where the original was. */
    private static void replace(@NonNull File cropped, @NonNull File file) throws IOException {
        if (cropped.renameTo(file)) {
            return;
        }
        // Where a rename cannot replace a file, as on some filesystems, the square is written over
        // it. Deleting it first could fail to free its name while another process has it open.
        try (InputStream in = new FileInputStream(cropped);
                OutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
        }
        if (!cropped.delete()) {
            cropped.deleteOnExit();
        }
    }
}
