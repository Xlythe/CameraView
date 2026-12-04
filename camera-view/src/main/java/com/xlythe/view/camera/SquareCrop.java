package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Rect;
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
    static final Executor EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "CameraView-SquareCrop");
        thread.setDaemon(true);
        return thread;
    });

    private SquareCrop() {}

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
        File cropped = new File(file.getParentFile(), file.getName() + ".square");
        try {
            @SuppressWarnings("deprecation")
            BitmapRegionDecoder decoder = BitmapRegionDecoder.newInstance(file.getPath(), false);
            Rect square;
            try {
                square = centreSquare(decoder.getWidth(), decoder.getHeight());
                if (square.width() == decoder.getWidth() && square.height() == decoder.getHeight()) {
                    return true;
                }
                Bitmap bitmap = decoder.decodeRegion(square, null);
                try (OutputStream out = new FileOutputStream(cropped)) {
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                        throw new IOException("Could not encode the square");
                    }
                } finally {
                    bitmap.recycle();
                }
            } finally {
                decoder.recycle();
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
        // Where a rename cannot replace a file, as on some filesystems, it is made room for.
        if (!file.delete() || !cropped.renameTo(file)) {
            throw new IOException("Could not replace " + file + " with its square");
        }
    }
}
