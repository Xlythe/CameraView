package com.xlythe.view.camera.viewer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;

import androidx.exifinterface.media.ExifInterface;

import com.xlythe.view.camera.JpegXl;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;

/**
 * Reaches the viewer's region-at-a-time raw development for the add-on's device tests, which live
 * in another package: a raw opened as the viewers open it, regions of it developed, and a
 * LargeImageView that opens raws either way, the old whole copy or tiles, to compare.
 */
public final class TiledRawProbe {
    private TiledRawProbe() {}

    /** A raw file opened as the viewers open it. */
    public static final class Opened implements Closeable {
        /** What the viewers would hold. */
        private final ImageSources.Opened mOpened;

        Opened(ImageSources.Opened opened) {
            mOpened = opened;
        }

        public int getWidth() {
            return mOpened.source.getWidth();
        }

        public int getHeight() {
            return mOpened.source.getHeight();
        }

        /** The sample size from which the overview answers, or 0 if there is no raw behind it. */
        public int getOverviewSampleSize() {
            return mOpened.source instanceof RawRegionSource
                    ? ((RawRegionSource) mOpened.source).getOverviewSampleSize() : 0;
        }

        /** A region at a sample size, as a viewer's tile asks for it. */
        public Bitmap decode(int left, int top, int right, int bottom, int sampleSize) {
            return mOpened.source.decode(new Rect(left, top, right, bottom), sampleSize);
        }

        @Override
        public void close() {
            mOpened.source.close();
        }
    }

    /** The most pixels a raw's overview is developed at, as the viewers develop it. */
    public static long maxOverviewPixels() {
        return ImageSources.MAX_OVERVIEW_PIXELS;
    }

    /** Opens a raw file as the viewers do, with its overview capped. */
    public static Opened open(Context context, File dng, long maxOverviewPixels)
            throws IOException {
        ImageSources.Opened opened = ImageSources.openRaw(context, ImageLocation.of(dng),
                maxOverviewPixels);
        if (opened == null) {
            throw new IOException("Nothing to show in " + dng);
        }
        return new Opened(opened);
    }

    /** Deletes the viewers' copies and overviews, so the next open makes them again. */
    public static void clearCache(Context context) {
        File[] files = new File(context.getCacheDir(), ImageSources.CACHE_DIRECTORY).listFiles();
        if (files != null) {
            for (File file : files) {
                if (!file.delete()) {
                    throw new IllegalStateException("Unable to delete " + file);
                }
            }
        }
    }

    /** A region of a DNG's JPEG XL CFA raw's part shown, developed as a viewer's tile is. */
    public static Bitmap developCfaRegion(File dng, int left, int top, int right, int bottom,
            int sampleSize) throws IOException {
        try (FileInputStream in = new FileInputStream(dng)) {
            FileChannel channel = in.getChannel();
            for (RawPreview.Found raw : RawPreview.candidates(channel, true, false, true)) {
                if (raw.cfaRaw) {
                    return JxlTiles.developCfaRegion(channel, raw, CfaRaws.recipe(channel, raw),
                            new Rect(left, top, right, bottom), sampleSize);
                }
            }
        }
        throw new IOException("No JPEG XL CFA raw");
    }

    /**
     * A DNG's JPEG XL CFA raw developed whole as an add-on that doesn't correct would: optional
     * opcodes skipped; or null where such an add-on refuses it, as for interleaving.
     */
    public static Bitmap developCfaUncorrected(File dng, int sampleSize) throws IOException {
        try (FileInputStream in = new FileInputStream(dng)) {
            FileChannel channel = in.getChannel();
            for (RawPreview.Found raw : RawPreview.candidates(channel, true, false, true)) {
                if (raw.cfaRaw) {
                    CfaRaws.Recipe recipe;
                    try {
                        recipe = CfaRaws.recipe(channel, raw, false);
                    } catch (IOException refused) {
                        return null;
                    }
                    return JxlTiles.developCfa(channel, raw, recipe, sampleSize);
                }
            }
        }
        throw new IOException("No JPEG XL CFA raw");
    }

    /** Whether a DNG's JPEG XL CFA raw develops with corrections. */
    public static boolean isCorrected(File dng) throws IOException {
        try (FileInputStream in = new FileInputStream(dng)) {
            FileChannel channel = in.getChannel();
            for (RawPreview.Found raw : RawPreview.candidates(channel, true, false, true)) {
                if (raw.cfaRaw) {
                    return CfaRaws.recipe(channel, raw).corrections != null;
                }
            }
        }
        throw new IOException("No JPEG XL CFA raw");
    }

    /**
     * A region of the largest JPEG XL linear raw in a DNG, chosen over its previews, developed as
     * a viewer's tile is.
     */
    public static Bitmap developRegion(File dng, int left, int top, int right, int bottom,
            int sampleSize) throws IOException {
        try (FileInputStream in = new FileInputStream(dng)) {
            FileChannel channel = in.getChannel();
            RawPreview.Found raw = RawPreview.find(channel, true, true, false);
            if (raw == null || !raw.linearRaw) {
                throw new IOException("No JPEG XL linear raw larger than the previews");
            }
            return JxlTiles.developRegion(channel, raw, LinearRaws.of(channel, raw),
                    new Rect(left, top, right, bottom), sampleSize);
        }
    }

    /**
     * The largest JPEG XL linear raw in a DNG developed whole as an add-on that doesn't correct
     * would: optional opcodes skipped, rendered with the profile's look where this add-on renders
     * looks, so it compares with a corrected development; or null where such an add-on refuses
     * it, as for interleaving.
     */
    public static Bitmap developLinearUncorrected(File dng, int sampleSize) throws IOException {
        try (FileInputStream in = new FileInputStream(dng)) {
            FileChannel channel = in.getChannel();
            RawPreview.Found raw = linearRaw(channel);
            LinearRaws.Recipe recipe;
            try {
                recipe = LinearRaws.of(channel, raw, true, false, JpegXl.canRenderLooks());
            } catch (IOException refused) {
                return null;
            }
            return JxlTiles.develop(channel, raw, recipe, sampleSize);
        }
    }

    /** Whether the largest JPEG XL linear raw in a DNG develops with corrections. */
    public static boolean isLinearCorrected(File dng) throws IOException {
        try (FileInputStream in = new FileInputStream(dng)) {
            FileChannel channel = in.getChannel();
            return LinearRaws.of(channel, linearRaw(channel)).corrections != null;
        }
    }

    private static RawPreview.Found linearRaw(FileChannel channel) throws IOException {
        RawPreview.Found raw = RawPreview.find(channel, true, true, false);
        if (raw == null || !raw.linearRaw) {
            throw new IOException("No JPEG XL linear raw larger than the previews");
        }
        return raw;
    }

    /**
     * A LargeImageView that opens a raw a tile at a time, as the viewers now do, or as they did
     * before: developed whole, copied to the cache as a JPEG and decoded from that.
     */
    public static LargeImageView newView(Context context, boolean tiles) {
        LargeImageView view = new LargeImageView(context);
        if (!tiles) {
            view.setOpener((c, location) -> {
                File copy = ImageSources.rawPreview(c, location);
                if (copy == null) {
                    throw new IOException("Nothing to show in " + location);
                }
                return new ImageSources.Opened(DecoderRegionSource.open(
                        ImageLocation.of(copy).openDescriptor(c)),
                        ExifInterface.ORIENTATION_NORMAL, null);
            });
        }
        return view;
    }

    /** The scale that fits the whole picture in the view. Call on the main thread. */
    public static float fitScale(LargeImageView view) {
        return view.mViewport.fitScale();
    }

    /**
     * Zooms to a scale with a picture's pixel, in upright pixels, in the middle of the view.
     * Call on the main thread.
     */
    public static void zoom(LargeImageView view, float scale, float pictureX, float pictureY) {
        Viewport viewport = view.mViewport;
        viewport.scaleTo(scale, view.getWidth() / 2f, view.getHeight() / 2f);
        viewport.moveTo(view.getWidth() / 2f - pictureX * viewport.getScale(),
                view.getHeight() / 2f - pictureY * viewport.getScale());
        view.invalidate();
    }

    /** Moves the picture by some view pixels, as a drag does. Call on the main thread. */
    public static void pan(LargeImageView view, float dx, float dy) {
        Viewport viewport = view.mViewport;
        viewport.moveTo(viewport.getX() + dx, viewport.getY() + dy);
        view.invalidate();
    }

    /** How many tiles on screen are still missing at the detail shown. Main thread. */
    public static int missingTiles(LargeImageView view) {
        return view.getMissingTileCount();
    }

    /** The detail what is on screen is shown at, or 0 while the copy is enough. Main thread. */
    public static int shownSampleSize(LargeImageView view) {
        TilePlan plan = view.getPlan();
        return plan == null ? -1 : plan.sampleSize;
    }

    /** How many tiles are held at a sample size. Main thread. */
    public static int tileCount(LargeImageView view, int sampleSize) {
        return view.getTileCount(sampleSize);
    }

    /** The most decoded pixels the view has held at once. Main thread. */
    public static long peakPixels(LargeImageView view) {
        return view.getPeakPixels();
    }
}
