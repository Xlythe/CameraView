package com.xlythe.view.camera.viewer;

import static com.xlythe.view.camera.ICameraModule.TAG;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.exifinterface.media.ExifInterface;

import com.xlythe.view.camera.JpegXl;
import com.xlythe.view.camera.MediaTags;

import java.io.IOException;
import java.io.InputStream;

/**
 * JPEG XL pictures for the viewers, decoded by the add-on where the app includes it.
 *
 * <p>The add-on decodes a picture upright. An SDR picture is decoded whole once and copied to the
 * cache as a JPEG to decode in pieces, as a DNG is. An HDR one stays in memory as decoded, since
 * a JPEG copy would lose its range, at no more than {@link #MAX_HDR_PIXELS}.</p>
 */
final class JxlPictures {
    /** The most pixels an HDR picture is kept in memory at: 64 MB of RGBA_1010102. */
    @VisibleForTesting
    static final long MAX_HDR_PIXELS = 16_000_000L;

    private JxlPictures() {}

    /** Whether a file is JPEG XL, from its first bytes. */
    @WorkerThread
    static boolean isJpegXl(@NonNull Context context, @NonNull ImageLocation location) {
        byte[] head = new byte[12];
        int read = 0;
        try (InputStream input = location.open(context)) {
            for (int count; read < head.length
                    && (count = input.read(head, read, head.length - read)) > 0; ) {
                read += count;
            }
        } catch (IOException | RuntimeException e) {
            return false;
        }
        return (read >= 2 && (head[0] & 0xFF) == 0xFF && head[1] == 0x0A)
                || (read == 12 && head[3] == 0x0C && head[4] == 'J' && head[5] == 'X'
                && head[6] == 'L' && head[7] == ' ');
    }

    /** What a JPEG XL is: its upright width and height, and the add-on's flags. */
    @WorkerThread
    @NonNull
    static int[] info(@NonNull Context context, @NonNull ImageLocation location)
            throws IOException {
        int[] info = JpegXl.getInfo(read(context, location));
        if (info == null) {
            throw new IOException(location + " is not a JPEG XL this device can decode");
        }
        return info;
    }

    /** Whether a picture with these flags shows as HDR here. */
    static boolean isHdr(int flags) {
        return Build.VERSION.SDK_INT >= 34 && JpegXl.isHdr(flags);
    }

    /** Opens a JPEG XL for the viewers, upright. */
    @WorkerThread
    @NonNull
    static ImageSources.Opened open(@NonNull Context context, @NonNull ImageLocation location)
            throws IOException {
        int[] info = info(context, location);
        GPano gpano = null;
        try {
            MediaTags tags = location.openTags(context);
            gpano = GPano.from(tags.getPanorama(), info[0], info[1]);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to read the metadata of " + location, e);
        }
        RegionSource source;
        if (isHdr(info[2])) {
            int sample = Tiles.sampleSizeWithin(info[0], info[1], MAX_HDR_PIXELS);
            Bitmap bitmap = JpegXl.decode(read(context, location), sample, true);
            if (bitmap == null) {
                throw new IOException("Unable to decode " + location);
            }
            source = new ScaledRegionSource(new BitmapRegionSource(bitmap), info[0], info[1]);
        } else {
            source = ImageSources.copy(context, location, info[0], info[1],
                    ImageSources.MAX_COPY_PIXELS);
        }
        return new ImageSources.Opened(source, ExifInterface.ORIENTATION_NORMAL, gpano);
    }

    /** Decodes a JPEG XL whole into an SDR bitmap, or returns null if it cannot. */
    @WorkerThread
    @Nullable
    static Bitmap decodeWhole(@NonNull Context context, @NonNull ImageLocation location,
            int sampleSize) throws IOException {
        return JpegXl.decode(read(context, location), sampleSize, false);
    }

    @WorkerThread
    @NonNull
    private static byte[] read(@NonNull Context context, @NonNull ImageLocation location)
            throws IOException {
        if (!JpegXl.isAvailable()) {
            throw new IOException(location + " is JPEG XL, which needs the JPEG XL add-on");
        }
        try (InputStream input = location.open(context)) {
            return JpegXl.readAll(input);
        }
    }
}
