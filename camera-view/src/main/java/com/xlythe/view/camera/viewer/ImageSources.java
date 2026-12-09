package com.xlythe.view.camera.viewer;

import static com.xlythe.view.camera.ICameraModule.TAG;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorSpace;
import android.graphics.Rect;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.exifinterface.media.ExifInterface;

import com.xlythe.view.camera.JpegXl;
import com.xlythe.view.camera.MediaTags;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Opens a picture for the viewers: how big it is, which way up, where it sits on the sphere, and
 * a source to decode it from a piece at a time.
 *
 * <p>Most pictures are decoded in pieces straight from the file. One the platform cannot decode
 * in pieces, a DNG above all, is decoded whole once and written to the app's cache as a JPEG
 * that can be; after that it is viewed the same way, and opening it again finds the copy. The
 * whole decode is the most memory a viewer ever uses, and it is held only while the copy is
 * written.</p>
 *
 * <p>A camera's raw file that this release cannot decode at all shows the largest JPEG the
 * camera embedded in it instead, copied out to the cache the same way.</p>
 *
 * <p>A DNG whose best image is a tiled JPEG XL raw is developed a region at a time by
 * {@link RawRegionSource} instead, with only an overview of it kept in the cache, so no more than
 * that overview is ever held whole.</p>
 */
final class ImageSources {
    /** Where the copies go, under the app's cache. */
    @VisibleForTesting
    static final String CACHE_DIRECTORY = "cameraview-viewer";

    /** How many copies to keep. Each is a few megabytes; the oldest go first. */
    @VisibleForTesting
    static final int MAX_COPIES = 4;

    /**
     * The most pixels a picture is decoded whole at to make a copy: 50 MP, 200 MB. A larger
     * picture is decoded at half the size, or a quarter, until it fits. 50 MP is the most a phone
     * writes as RAW, so a DNG from one is copied at full detail.
     */
    @VisibleForTesting
    static final long MAX_COPY_PIXELS = 50_000_000L;

    /** How hard to compress a copy. High: it stands in for the picture at full detail. */
    private static final int COPY_QUALITY = 95;

    /** The end of a copy's name while it is being written. */
    private static final String PARTIAL = ".partial";

    /**
     * How long since a half-written copy was last written to before it counts as abandoned, by a
     * view that stopped or an app that was killed, and is deleted.
     */
    private static final long ABANDONED_MILLIS = 10 * 60 * 1000L;

    /** The TIFF tag of which way up the picture is, as an Exif orientation. */
    private static final int TAG_ORIENTATION = 0x0112;

    /** The largest sample size worth trying before deciding a picture cannot be decoded. */
    private static final int MAX_SAMPLE_SIZE = 64;

    /**
     * The most pixels a raw's overview is developed at: 8 MP, 32 MB while it is written. Enough
     * that a phone's or tablet's screen shows a whole 50 MP raw from the overview; zoomed in
     * further, the raw develops a tile at a time.
     */
    @VisibleForTesting
    static final long MAX_OVERVIEW_PIXELS = 8_000_000L;

    /**
     * The longest side a raw's tiles may have for it to develop a region at a time. A raw in
     * strips across a wide picture, or in one piece, would decode all of each strip for every
     * region, so it is developed whole and copied, as other raws are.
     */
    @VisibleForTesting
    static final int MAX_TILE_SIDE = 2048;

    /** A raw file's preview to show, and how to develop it if it is a raw. */
    private static final class Chosen {
        /** The preview, or the raw. */
        @NonNull
        final RawPreview.Found found;

        /** How to develop it, for a linear raw; null otherwise. */
        @Nullable
        final LinearRaws.Recipe recipe;

        /** How to develop it, for a CFA raw; null otherwise. */
        @Nullable
        final CfaRaws.Recipe cfaRecipe;

        Chosen(@NonNull RawPreview.Found found, @Nullable LinearRaws.Recipe recipe,
                @Nullable CfaRaws.Recipe cfaRecipe) {
            this.found = found;
            this.recipe = recipe;
            this.cfaRecipe = cfaRecipe;
        }
    }

    /** Opens pictures; the viewers take another in tests, to stand in for huge ones. */
    interface Opener {
        /** As {@link ImageSources#open}. */
        @WorkerThread
        @NonNull
        Opened open(@NonNull Context context, @NonNull ImageLocation location) throws IOException;
    }

    /** What an opened picture is. */
    static final class Opened {
        /** Decodes the picture in pieces, in its stored pixels. */
        @NonNull
        final RegionSource source;

        /** Which way up it is, as an Exif orientation. */
        final int orientation;

        /** Where it sits on the sphere, or null if it does not say. */
        @Nullable
        final GPano gpano;

        Opened(@NonNull RegionSource source, int orientation, @Nullable GPano gpano) {
            this.source = source;
            this.orientation = orientation;
            this.gpano = gpano;
        }
    }

    private ImageSources() {}

    /**
     * Opens a picture.
     *
     * @throws IOException if it is not a picture this release can decode, or cannot be read
     */
    @WorkerThread
    @NonNull
    static Opened open(@NonNull Context context, @NonNull ImageLocation location)
            throws IOException {
        if (JxlPictures.isJpegXl(context, location)) {
            return JxlPictures.open(context, location);
        }
        if (isJpegXlRaw(context, location)) {
            // No release of Android decodes a DNG's JPEG XL raw image, so its preview stands
            // in for it, or the add-on develops it. Said here rather than left to the platform's
            // decoders, which some test environments let decode anything.
            Opened raw = openRaw(context, location, MAX_OVERVIEW_PIXELS);
            if (raw == null) {
                throw new IOException(location + " has no preview this device can decode");
            }
            return raw;
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream input = location.open(context)) {
            BitmapFactory.decodeStream(input, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            Opened raw = openRaw(context, location, MAX_OVERVIEW_PIXELS);
            if (raw == null) {
                throw new IOException(location + " is not a picture this device can decode");
            }
            return raw;
        }
        int orientation = ExifInterface.ORIENTATION_NORMAL;
        GPano gpano = null;
        try {
            MediaTags tags = location.openTags(context);
            orientation = Orientation.exifOrientation(tags.getRotation(), tags.isMirrored());
            gpano = GPano.from(tags.getPanorama(), bounds.outWidth, bounds.outHeight);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to read the metadata of " + location, e);
        }
        RegionSource source;
        try {
            ColorSpace declared = declaredHdrColorSpace(context, location, bounds);
            source = DecoderRegionSource.open(location.openDescriptor(context),
                    HdrStills.config(bounds, declared), declared);
            if (Build.VERSION.SDK_INT < 24 && !decodesAPiece(source)) {
                source.close();
                throw new IOException("The region decoder opened it but decodes nothing");
            }
        } catch (IOException e) {
            Log.d(TAG, location + " cannot be decoded in pieces, so it is copied", e);
            source = copy(context, location, bounds.outWidth, bounds.outHeight, MAX_COPY_PIXELS);
        }
        return new Opened(source, orientation, gpano);
    }

    /**
     * Whether a region decoder decodes anything at all, tried on the picture's corner. Android
     * 5's opens some small PNGs and then decodes none of them. Asked only before Android 7.0:
     * Android 9's HEIF decoder crashes the app on some small regions, so later releases are
     * trusted as they are.
     */
    @WorkerThread
    private static boolean decodesAPiece(@NonNull RegionSource source) {
        Rect corner = new Rect(0, 0, Math.min(source.getWidth(), 16),
                Math.min(source.getHeight(), 16));
        Bitmap piece = source.decode(corner, 1);
        if (piece == null) {
            return false;
        }
        piece.recycle();
        return true;
    }

    /**
     * Opens a raw file: its JPEG XL raw developed a region at a time where that is the best image
     * the file holds and is tiled, or else its best image copied to the cache whole. A raw that
     * fails to develop gives way to the next best image.
     *
     * @param maxOverviewPixels the most pixels a raw's overview is developed at
     * @return the picture, or null if the file holds no image this device can show, or is not a
     *     raw file
     */
    @VisibleForTesting
    @WorkerThread
    @Nullable
    static Opened openRaw(@NonNull Context context, @NonNull ImageLocation location,
            long maxOverviewPixels) throws IOException {
        ParcelFileDescriptor descriptor = location.openDescriptor(context);
        FileInputStream input = new FileInputStream(descriptor.getFileDescriptor());
        boolean kept = false;
        try {
            FileChannel channel = input.getChannel();
            List<Chosen> choices = choose(channel);
            for (int i = 0; i < choices.size(); i++) {
                Chosen chosen = choices.get(i);
                if (!isTiledRaw(chosen.found)) {
                    File preview = previewCopy(context, location, channel,
                            choices.subList(i, choices.size()));
                    return openPreview(context, channel, preview);
                }
                DecoderRegionSource overview;
                try {
                    overview = overview(context, location, channel, chosen, maxOverviewPixels);
                } catch (IOException e) {
                    if (i == choices.size() - 1) {
                        throw e;
                    }
                    Log.w(TAG, "Unable to develop a raw in " + location
                            + ", so the next largest image stands in", e);
                    continue;
                }
                RawPreview.Found raw = chosen.found;
                int orientation = orientation(channel, null);
                RegionSource scaled = new ScaledRegionSource(overview, raw.width, raw.height);
                int sampleSize = Tiles.floorPowerOfTwo(
                        Math.round((double) raw.width / overview.getWidth()));
                if (sampleSize <= 1) {
                    // The overview is the whole raw, so it's all there is to decode.
                    return new Opened(scaled, orientation, null);
                }
                kept = true;
                return new Opened(new RawRegionSource(descriptor, input, raw, chosen.recipe,
                        chosen.cfaRecipe, scaled, sampleSize),
                        orientation, null);
            }
            return null;
        } finally {
            if (!kept) {
                closeQuietly(input);
                closeQuietly(descriptor);
            }
        }
    }

    /**
     * Whether a raw file's image is a JPEG XL raw whose tiles are small enough to develop a
     * region at a time.
     */
    private static boolean isTiledRaw(@NonNull RawPreview.Found found) {
        return found.jpegXl && found.isRaw() && found.pieceWidth <= MAX_TILE_SIDE
                && found.pieceHeight <= MAX_TILE_SIDE;
    }

    /**
     * A raw's overview: developed at no more than a number of pixels, each pixel the mean of the
     * block it stands for, and kept in the cache as a JPEG; or found there from an earlier time.
     */
    @WorkerThread
    @NonNull
    private static DecoderRegionSource overview(@NonNull Context context,
            @NonNull ImageLocation location, @NonNull FileChannel channel,
            @NonNull Chosen chosen, long maxPixels) throws IOException {
        File directory = cacheDirectory(context);
        File copy = new File(directory, digest(location.fingerprint(context)) + ".overview.jpg");
        if (copy.isFile()) {
            try {
                return DecoderRegionSource.open(ImageLocation.of(copy).openDescriptor(context));
            } catch (IOException e) {
                Log.w(TAG, "The overview of " + location + " is unreadable; making it again", e);
            }
        }
        File partial = partialFor(copy);
        try {
            writeJpegXl(channel, chosen, partial, location, maxPixels);
        } catch (IOException | RuntimeException e) {
            delete(partial);
            throw e;
        }
        keep(partial, copy, "Unable to keep the overview of " + location);
        trim(directory);
        return DecoderRegionSource.open(ImageLocation.of(copy).openDescriptor(context));
    }

    /**
     * Opens the JPEG a raw file embeds, turned as the raw file says, or as the JPEG itself says
     * when the raw file does not.
     */
    @WorkerThread
    @NonNull
    private static Opened openPreview(@NonNull Context context, @NonNull FileChannel channel,
            @NonNull File preview) throws IOException {
        return new Opened(DecoderRegionSource.open(ImageLocation.of(preview)
                .openDescriptor(context)), orientation(channel, preview), null);
    }

    /**
     * Which way up a raw file is, as an Exif orientation: as IFD0's Orientation says, or as its
     * embedded JPEG says when it says nothing. IFD0 is read here rather than by the platform's
     * Exif reader, which buffers its way through a large file to reach IFDs written after its
     * image data, and runs out of memory doing so.
     */
    @WorkerThread
    private static int orientation(@NonNull FileChannel channel, @Nullable File preview) {
        try {
            double[] orientation = LinearRaws.ifd0(channel).numbers(TAG_ORIENTATION);
            if (orientation != null && orientation.length == 1 && orientation[0] >= 1
                    && orientation[0] <= 8 && orientation[0] != ExifInterface.ORIENTATION_NORMAL) {
                return (int) orientation[0];
            }
            if (preview != null) {
                MediaTags tags = MediaTags.open(preview);
                return Orientation.exifOrientation(tags.getRotation(), tags.isMirrored());
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to read a raw file's orientation", e);
        }
        return ExifInterface.ORIENTATION_NORMAL;
    }

    /** Whether a picture is a DNG whose raw image is JPEG XL compressed. */
    @WorkerThread
    static boolean isJpegXlRaw(@NonNull Context context, @NonNull ImageLocation location) {
        try (ParcelFileDescriptor descriptor = location.openDescriptor(context);
                FileInputStream input = new FileInputStream(descriptor.getFileDescriptor())) {
            return RawPreview.isJpegXlRaw(input.getChannel());
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * The width and height of the largest preview a raw file embeds that this device can decode,
     * or null if it has none.
     */
    @WorkerThread
    @Nullable
    static int[] previewSize(@NonNull Context context, @NonNull ImageLocation location)
            throws IOException {
        try (ParcelFileDescriptor descriptor = location.openDescriptor(context);
                FileInputStream input = new FileInputStream(descriptor.getFileDescriptor())) {
            List<Chosen> choices = choose(input.getChannel());
            return choices.isEmpty() ? null
                    : new int[] {choices.get(0).found.width, choices.get(0).found.height, 0};
        }
    }

    /**
     * What a raw file can show, best first: its JPEG XL raws that are larger than every preview
     * this device can decode and that the add-on develops, a CFA raw demosaiced or a linear raw,
     * the largest first; and then its largest preview. A raw whose tags ask for something the
     * development doesn't do is left out.
     */
    @WorkerThread
    @NonNull
    private static List<Chosen> choose(@NonNull FileChannel channel) throws IOException {
        boolean jpegXl = JpegXl.isAvailable();
        List<Chosen> choices = new ArrayList<>();
        for (RawPreview.Found found : RawPreview.choices(channel, jpegXl,
                jpegXl && JpegXl.canDevelopLinearRaws(), jpegXl && JpegXl.canDevelopCfaRaws())) {
            try {
                if (found.cfaRaw) {
                    choices.add(new Chosen(found, null, CfaRaws.recipe(channel, found)));
                } else if (found.linearRaw) {
                    choices.add(new Chosen(found, LinearRaws.of(channel, found), null));
                } else {
                    choices.add(new Chosen(found, null, null));
                }
            } catch (IOException e) {
                Log.d(TAG, "A raw isn't developed, so the next largest image stands in", e);
            }
        }
        return choices;
    }

    /**
     * The largest preview a raw file embeds, copied to the cache as a JPEG, or null if it embeds
     * none this device can decode or is not a raw file. A JPEG is copied as it is. A DNG's JPEG
     * XL preview is decoded by the add-on, where the app includes it, and written as a JPEG; so
     * is a JPEG XL CFA or linear raw, developed, where it is larger than every preview.
     */
    @VisibleForTesting
    @WorkerThread
    @Nullable
    static File rawPreview(@NonNull Context context, @NonNull ImageLocation location)
            throws IOException {
        File copy = new File(cacheDirectory(context),
                digest(location.fingerprint(context)) + ".raw.jpg");
        if (copy.isFile()) {
            return copy;
        }
        try (ParcelFileDescriptor descriptor = location.openDescriptor(context);
                FileInputStream input = new FileInputStream(descriptor.getFileDescriptor())) {
            FileChannel channel = input.getChannel();
            List<Chosen> choices = choose(channel);
            return choices.isEmpty() ? null : previewCopy(context, location, channel, choices);
        }
    }

    /**
     * The first of a raw file's choices that can be written, copied to the cache as a JPEG, or
     * the copy from an earlier time; a raw is developed whole, at no more than
     * {@link #MAX_COPY_PIXELS}.
     *
     * @param choices what the file can show, best first; not empty
     */
    @WorkerThread
    @NonNull
    private static File previewCopy(@NonNull Context context, @NonNull ImageLocation location,
            @NonNull FileChannel channel, @NonNull List<Chosen> choices) throws IOException {
        File directory = cacheDirectory(context);
        File copy = new File(directory, digest(location.fingerprint(context)) + ".raw.jpg");
        if (copy.isFile()) {
            return copy;
        }
        File partial = partialFor(copy);
        for (int i = 0; i < choices.size(); i++) {
            Chosen chosen = choices.get(i);
            try {
                if (chosen.found.jpegXl) {
                    writeJpegXl(channel, chosen, partial, location, MAX_COPY_PIXELS);
                } else {
                    copyJpeg(channel, chosen.found, partial, location);
                }
                break;
            } catch (IOException e) {
                // A raw the add-on can't develop after all gives way to the next choice.
                if (i == choices.size() - 1) {
                    delete(partial);
                    throw e;
                }
                Log.w(TAG, "Unable to develop a raw in " + location
                        + ", so the next largest image stands in", e);
            } catch (RuntimeException e) {
                delete(partial);
                throw e;
            }
        }
        keep(partial, copy, "Unable to keep the preview of " + location);
        trim(directory);
        return copy;
    }

    /** The cache folder the copies go in, made if it isn't there. */
    @WorkerThread
    @NonNull
    private static File cacheDirectory(@NonNull Context context) throws IOException {
        File directory = new File(context.getCacheDir(), CACHE_DIRECTORY);
        // Made before asking whether it is there: another view may make it in between.
        if (!directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Unable to make " + directory);
        }
        return directory;
    }

    /** Copies an embedded JPEG as it is. */
    @WorkerThread
    private static void copyJpeg(@NonNull FileChannel channel, @NonNull RawPreview.Found preview,
            @NonNull File partial, @NonNull ImageLocation location) throws IOException {
        try (FileOutputStream output = new FileOutputStream(partial)) {
            FileChannel out = output.getChannel();
            long done = 0;
            while (done < preview.length) {
                long moved = channel.transferTo(preview.offset + done, preview.length - done,
                        out);
                if (moved <= 0) {
                    throw new IOException("The preview in " + location + " ends early");
                }
                done += moved;
            }
        }
    }

    /**
     * Writes a JPEG XL preview, or a developed raw, as a JPEG, at full size if it is no more than
     * a number of pixels, and otherwise at the largest power-of-two fraction that is. A decode
     * that runs out of memory is tried again at half the size.
     */
    @WorkerThread
    private static void writeJpegXl(@NonNull FileChannel channel, @NonNull Chosen chosen,
            @NonNull File partial, @NonNull ImageLocation location, long maxPixels)
            throws IOException {
        RawPreview.Found preview = chosen.found;
        int sampleSize = Tiles.sampleSizeWithin(preview.width, preview.height, maxPixels);
        for (; sampleSize <= MAX_SAMPLE_SIZE; sampleSize *= 2) {
            Bitmap whole;
            try {
                if (chosen.cfaRecipe != null) {
                    whole = JxlTiles.developCfa(channel, preview, chosen.cfaRecipe, sampleSize);
                } else if (chosen.recipe != null) {
                    whole = JxlTiles.develop(channel, preview, chosen.recipe, sampleSize);
                } else {
                    whole = JxlTiles.decode(channel, preview, sampleSize);
                }
            } catch (OutOfMemoryError e) {
                Log.w(TAG, "Out of memory decoding the preview of " + location + " at 1/"
                        + sampleSize, e);
                continue;
            }
            try (FileOutputStream output = new FileOutputStream(partial)) {
                if (!whole.compress(Bitmap.CompressFormat.JPEG, COPY_QUALITY, output)) {
                    throw new IOException("Unable to write the preview of " + location);
                }
            } finally {
                whole.recycle();
            }
            return;
        }
        throw new IOException("Unable to decode the preview of " + location);
    }

    /**
     * The HDR colour space a picture names that the platform does not decode it into, or null.
     */
    @WorkerThread
    @Nullable
    private static ColorSpace declaredHdrColorSpace(@NonNull Context context,
            @NonNull ImageLocation location, @NonNull BitmapFactory.Options bounds) {
        if (Build.VERSION.SDK_INT < 34 || HdrStills.isHdr(bounds)) {
            return null;
        }
        try (InputStream input = location.open(context)) {
            return HdrStills.declaredHdrColorSpace(input);
        } catch (IOException | RuntimeException e) {
            Log.d(TAG, "Unable to read the colour of " + location, e);
            return null;
        }
    }

    /**
     * A copy of the picture that can be decoded in pieces, made by decoding it whole once, or
     * found from an earlier time.
     */
    @VisibleForTesting
    @WorkerThread
    @NonNull
    static RegionSource copy(@NonNull Context context, @NonNull ImageLocation location,
            int width, int height, long maxPixels) throws IOException {
        File directory = cacheDirectory(context);
        File copy = new File(directory, digest(location.fingerprint(context)) + ".jpg");
        if (copy.isFile()) {
            try {
                return scaled(context, copy, width, height);
            } catch (IOException e) {
                Log.w(TAG, "The copy of " + location + " is unreadable; making it again", e);
            }
        }
        Bitmap whole = decodeWhole(context, location, width, height, maxPixels);
        File partial = partialFor(copy);
        try {
            try (FileOutputStream output = new FileOutputStream(partial)) {
                if (!whole.compress(Bitmap.CompressFormat.JPEG, COPY_QUALITY, output)) {
                    throw new IOException("Unable to write a copy of " + location);
                }
            }
        } catch (IOException | RuntimeException e) {
            delete(partial);
            throw e;
        } finally {
            whole.recycle();
        }
        keep(partial, copy, "Unable to keep the copy of " + location);
        trim(directory);
        return scaled(context, copy, width, height);
    }

    @WorkerThread
    @NonNull
    private static RegionSource scaled(@NonNull Context context, @NonNull File copy, int width,
            int height) throws IOException {
        return new ScaledRegionSource(DecoderRegionSource.open(
                ImageLocation.of(copy).openDescriptor(context)), width, height);
    }

    /**
     * The picture decoded whole, at full size if it is no more than a number of pixels, and
     * otherwise at the largest power-of-two fraction that is. A decode that runs out of memory is
     * tried again at half the size.
     */
    @WorkerThread
    @NonNull
    private static Bitmap decodeWhole(@NonNull Context context, @NonNull ImageLocation location,
            int width, int height, long maxPixels) throws IOException {
        int sampleSize = Tiles.sampleSizeWithin(width, height, maxPixels);
        boolean jpegXl = JxlPictures.isJpegXl(context, location);
        for (; sampleSize <= MAX_SAMPLE_SIZE; sampleSize *= 2) {
            if (jpegXl) {
                try {
                    Bitmap bitmap = JxlPictures.decodeWhole(context, location, sampleSize);
                    if (bitmap != null) {
                        return bitmap;
                    }
                } catch (OutOfMemoryError e) {
                    Log.w(TAG, "Out of memory decoding " + location + " at 1/" + sampleSize, e);
                }
                continue;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sampleSize;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            try (InputStream input = location.open(context)) {
                Bitmap bitmap = BitmapFactory.decodeStream(input, null, options);
                if (bitmap != null) {
                    return bitmap;
                }
            } catch (OutOfMemoryError e) {
                Log.w(TAG, "Out of memory decoding " + location + " at 1/" + sampleSize, e);
            }
        }
        throw new IOException("Unable to decode " + location);
    }

    /**
     * A file of its own to write a copy into before it is put in place. Views that show one
     * picture make its copy at the same time, and one shared file would be cut short or moved by
     * one view while another still writes it.
     */
    @WorkerThread
    @NonNull
    static File partialFor(@NonNull File copy) throws IOException {
        return File.createTempFile(copy.getName(), PARTIAL, copy.getParentFile());
    }

    /**
     * Puts a written copy in place. A rename replaces a copy another view put there first, except
     * on a file system that won't, where that copy is kept instead.
     */
    @WorkerThread
    static void keep(@NonNull File partial, @NonNull File copy, @NonNull String failure)
            throws IOException {
        if (partial.renameTo(copy)) {
            return;
        }
        delete(partial);
        if (!copy.isFile()) {
            throw new IOException(failure);
        }
    }

    @WorkerThread
    static void delete(@NonNull File file) {
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Unable to delete " + file);
        }
    }

    private static void closeQuietly(@NonNull FileInputStream input) {
        try {
            input.close();
        } catch (IOException e) {
            Log.w(TAG, "Unable to close a raw file", e);
        }
    }

    private static void closeQuietly(@NonNull ParcelFileDescriptor descriptor) {
        try {
            descriptor.close();
        } catch (IOException e) {
            Log.w(TAG, "Unable to close a raw file", e);
        }
    }

    /**
     * Deletes all but the newest copies, and copies left half-written long enough ago that no
     * view is still writing them. One another view is writing now is left alone.
     */
    @WorkerThread
    static void trim(@NonNull File directory) {
        File[] files = directory.listFiles();
        if (files == null) {
            return;
        }
        List<File> finished = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (File file : files) {
            if (!file.getName().endsWith(PARTIAL)) {
                finished.add(file);
            } else if (now - file.lastModified() > ABANDONED_MILLIS) {
                delete(file);
            }
        }
        if (finished.size() <= MAX_COPIES) {
            return;
        }
        File[] copies = finished.toArray(new File[0]);
        Arrays.sort(copies, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                long difference = b.lastModified() - a.lastModified();
                return difference > 0 ? 1 : difference < 0 ? -1 : 0;
            }
        });
        for (int i = MAX_COPIES; i < copies.length; i++) {
            if (!copies[i].delete()) {
                Log.w(TAG, "Unable to delete " + copies[i]);
            }
        }
    }

    /** A file name for a fingerprint. */
    @NonNull
    static String digest(@NonNull String fingerprint) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-1").digest(fingerprint.getBytes("UTF-8"));
            StringBuilder name = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                name.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return name.toString();
        } catch (NoSuchAlgorithmException | IOException impossible) {
            // Every Android release has SHA-1 and UTF-8; fall back to something unique anyway.
            return Integer.toHexString(fingerprint.hashCode());
        }
    }
}
