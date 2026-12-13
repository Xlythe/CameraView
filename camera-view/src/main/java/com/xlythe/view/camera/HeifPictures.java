package com.xlythe.view.camera;

import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Rewrites a picture the camera wrote as a JPEG as a HEIF, in place, with the same pixels and
 * every tag the JPEG had. The pixels are encoded as they are stored and the orientation goes
 * into the HEIF's own rotation, so the picture turns exactly as the JPEG did.
 *
 * <p>Public for the camera2 backend, which tags the camera's own HEIC; not part of the API.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class HeifPictures {
    /** The tag this logs under. */
    private static final String TAG = "HeifPictures";

    /** What the HEIF is first written to, beside the picture, until it replaces it. */
    private static final String PARTIAL_SUFFIX = ".heif-partial";

    /** Encodes a JPEG into a HEIF. A seam for the tests, since only a device has an encoder. */
    @VisibleForTesting
    interface Encoder {
        void encode(@NonNull File jpeg, int quality, @NonNull File heif) throws IOException;
    }

    /** The device's own encoder, used for every picture outside the tests; null before API 28. */
    @VisibleForTesting
    @Nullable
    static Encoder sEncoder = Build.VERSION.SDK_INT >= 28 ? HeifEncoder::encodeJpeg : null;

    /** Encodes part of a JPEG or a HEIF into a HEIF: a seam for the tests, as Encoder is. */
    @VisibleForTesting
    interface RegionEncoder {
        void encode(@NonNull File picture, @NonNull Rect region, int quality, @NonNull File heif)
                throws IOException;
    }

    /** The device's own region encoder, used outside the tests; null before API 28. */
    @VisibleForTesting
    @Nullable
    static RegionEncoder sRegionEncoder =
            Build.VERSION.SDK_INT >= 28 ? HeifEncoder::encodeRegion : null;

    /** Whether HEIF is supported, once asked, or null before. */
    @VisibleForTesting
    @Nullable
    static volatile Boolean sSupported;

    /** The smallest JPEG Exif can be written into, which a HEIF's Exif is edited in. */
    private static final byte[] EMPTY_JPEG = {
            (byte) 0xFF, (byte) 0xD8, // SOI
            (byte) 0xFF, (byte) 0xD9, // EOI
    };

    /** What a HEIF's Exif is edited in, beside it, until it is copied back. */
    private static final String EXIF_SUFFIX = ".exif-partial";

    /** Changes a picture's Exif. */
    public interface ExifEdit {
        void edit(@NonNull Exif exif) throws IOException;
    }

    private HeifPictures() {}

    /**
     * Edits a HEIF's Exif through {@link Exif}, which writes JPEG only: the HEIF's Exif and
     * orientation are copied into an empty JPEG, edited there, and copied back with everything
     * the edit added, so a HEIF the camera wrote is tagged exactly as its JPEG would be.
     */
    @WorkerThread
    public static void editExif(@NonNull File heif, @NonNull ExifEdit edit) throws IOException {
        File scratch = new File(heif.getPath() + EXIF_SUFFIX);
        try {
            try (FileOutputStream out = new FileOutputStream(scratch)) {
                out.write(EMPTY_JPEG);
            }
            MediaTags jpeg = MediaTags.open(scratch);
            MediaTags.open(heif).copyTo(jpeg);
            jpeg.save();
            Exif exif = new Exif(scratch);
            edit.edit(exif);
            ExifNoRoomException leftOut = null;
            try {
                exif.save();
            } catch (ExifNoRoomException e) {
                // Saved with everything else, so that is still carried back.
                leftOut = e;
            }
            MediaTags tags = MediaTags.open(heif);
            if (!MediaTags.open(scratch).copyTo(tags)) {
                Log.w(TAG, "Some of " + heif + "'s tags couldn't be written");
            }
            tags.save();
            if (leftOut != null) {
                throw leftOut;
            }
        } finally {
            if (scratch.exists() && !scratch.delete()) {
                Log.w(TAG, "Unable to delete " + scratch);
            }
        }
    }

    /**
     * Whether this device can write HEIF pictures: Android 9 and up, with an HEVC encoder.
     * The answer is kept, since the device's encoders don't change.
     */
    static boolean isSupported() {
        Boolean supported = sSupported;
        if (supported == null) {
            supported = Build.VERSION.SDK_INT >= 28 && sEncoder != null && hasEncoder();
            sSupported = supported;
        }
        return supported;
    }

    @RequiresApi(28)
    private static boolean hasEncoder() {
        return HeifEncoder.isSupported(false);
    }

    /**
     * Rewrites a JPEG as a HEIF at a quality, leaving a file that is no JPEG as it is. A picture
     * that can't be rewritten stays the JPEG it was taken as, and is logged: the picture is
     * never lost over its format.
     *
     * @param quality 0 to 100, as the JPEG's quality is given
     * @return whether the file is now a HEIF
     */
    @RequiresApi(28)
    @WorkerThread
    static boolean rewrite(@NonNull File file, int quality) {
        return rewrite(file, quality, false);
    }

    /**
     * {@link #rewrite(File, int)}, keeping only the picture's centre square when asked. A square
     * is encoded straight from the stored pixels, a JPEG's or a HEIF the camera wrote, so it
     * costs no second lossy generation; the centre square of the stored pixels is the centre
     * square however the picture turns. A HEIF that is square already is left as it is.
     *
     * @param square whether to keep only the centre square
     * @return whether the file is now a HEIF, of the shape asked for
     */
    @RequiresApi(28)
    @WorkerThread
    static boolean rewrite(@NonNull File file, int quality, boolean square) {
        Encoder encoder = sEncoder;
        RegionEncoder regionEncoder = sRegionEncoder;
        File partial = new File(file.getPath() + PARTIAL_SUFFIX);
        try {
            int format = MediaTags.open(file).getFormat();
            if (format == MediaTags.FORMAT_HEIF && !square) {
                return true;
            }
            if ((format != MediaTags.FORMAT_JPEG && format != MediaTags.FORMAT_HEIF)
                    || (square ? regionEncoder == null : encoder == null)) {
                Log.w(TAG, "Left " + file + " as it is: it isn't a JPEG this device can rewrite");
                return false;
            }
            if (square) {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(file.getPath(), bounds);
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    throw new IOException("Cannot read picture dimensions");
                }
                if (format == MediaTags.FORMAT_HEIF && bounds.outWidth == bounds.outHeight) {
                    return true;
                }
                regionEncoder.encode(file,
                        SquareCrop.centreSquare(bounds.outWidth, bounds.outHeight), quality,
                        partial);
            } else {
                encoder.encode(file, quality, partial);
            }
            MediaTags heif = MediaTags.open(partial);
            if (!MediaTags.open(file).copyTo(heif)) {
                Log.w(TAG, "Some of " + file + "'s tags couldn't be carried into its HEIF");
            }
            heif.save();
            // In one step, so the picture is always there, as one format or the other.
            Files.move(partial.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            // OutOfMemoryError too: a picture too large to encode is still a picture.
            Log.w(TAG, "Kept original picture " + file, e);
            if (partial.exists() && !partial.delete()) {
                Log.w(TAG, "Unable to delete " + partial);
            }
            return false;
        }
    }
}
