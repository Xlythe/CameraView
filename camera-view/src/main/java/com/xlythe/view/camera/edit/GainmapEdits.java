package com.xlythe.view.camera.edit;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Gainmap;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

/**
 * Carries an HDR picture's gain map through an edit: cropped, turned, flipped and straightened
 * exactly as the picture's own pixels are, and neutral wherever the edited picture shows
 * something the original did not have, so what is drawn over it and the corners straightening
 * leaves are shown at standard brightness rather than lit by the gain map beneath.
 */
@RequiresApi(34)
final class GainmapEdits {
    private GainmapEdits() {}

    /**
     * Gives the edited picture the gain map of the picture it was drawn from.
     *
     * @param decoded the picture as decoded, which carries the gain map
     * @param output the edited picture, which is given one to match
     * @param decodedToOutput where each pixel of {@code decoded} landed in {@code output}
     * @param overlay what was drawn over the picture, or null
     * @param overlayToOutput where each pixel of the overlay landed, or null
     */
    @WorkerThread
    static void carry(@NonNull Bitmap decoded, @NonNull Bitmap output,
            @NonNull Matrix decodedToOutput, @Nullable Bitmap overlay,
            @Nullable Matrix overlayToOutput) {
        Gainmap source = decoded.getGainmap();
        if (source == null) {
            return;
        }
        Bitmap contents = source.getGainmapContents();
        float scaleX = contents.getWidth() / (float) decoded.getWidth();
        float scaleY = contents.getHeight() / (float) decoded.getHeight();
        int width = Math.max(1, Math.round(output.getWidth() * scaleX));
        int height = Math.max(1, Math.round(output.getHeight() * scaleY));
        float toGainX = width / (float) output.getWidth();
        float toGainY = height / (float) output.getHeight();

        Matrix matrix = new Matrix();
        matrix.setScale(1 / scaleX, 1 / scaleY);
        matrix.postConcat(decodedToOutput);
        matrix.postScale(toGainX, toGainY);
        int[] neutral = neutral(source);
        Bitmap moved = move(contents, width, height, matrix, neutral);

        if (overlay != null && overlayToOutput != null) {
            Bitmap coverage = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8);
            Matrix toGain = new Matrix(overlayToOutput);
            toGain.postScale(toGainX, toGainY);
            new Canvas(coverage).drawBitmap(overlay, toGain, new Paint(Paint.FILTER_BITMAP_FLAG));
            neutralize(moved, coverage, neutral);
            coverage.recycle();
        }
        output.setGainmap(withContents(source, moved));
    }

    /**
     * {@code contents}, a gain map, drawn through {@code matrix} into a new one of {@code width}
     * by {@code height} pixels and of the same kind, holding {@code neutral} wherever it doesn't
     * reach.
     */
    @VisibleForTesting
    @NonNull
    static Bitmap move(@NonNull Bitmap contents, int width, int height, @NonNull Matrix matrix,
            @NonNull int[] neutral) {
        // A one-channel gain map is drawn as grey: an alpha-only bitmap can draw as a mask, its
        // values only saying how much of the paint covers the neutral ground.
        boolean single = contents.getConfig() == Bitmap.Config.ALPHA_8;
        Bitmap drawn = single ? grey(contents) : contents;
        Bitmap moved = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(moved);
        canvas.drawColor(single
                ? Color.rgb(neutral[0], neutral[0], neutral[0])
                : Color.rgb(neutral[0], neutral[1], neutral[2]), PorterDuff.Mode.SRC);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        // Replaced rather than blended: the gain map holds ratios, not colours over a ground.
        paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
        canvas.drawBitmap(drawn, matrix, paint);
        if (!single) {
            return moved;
        }
        drawn.recycle();
        Bitmap alpha = alphaOf(moved);
        moved.recycle();
        return alpha;
    }

    /** A one-channel gain map's values as the grey of an opaque colour bitmap. */
    @NonNull
    private static Bitmap grey(@NonNull Bitmap single) {
        int width = single.getWidth();
        int height = single.getHeight();
        Bitmap grey = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            single.getPixels(row, 0, width, 0, y, width, 1);
            for (int x = 0; x < width; x++) {
                int value = row[x] >>> 24;
                row[x] = Color.rgb(value, value, value);
            }
            grey.setPixels(row, 0, width, 0, y, width, 1);
        }
        return grey;
    }

    /** The grey of a colour bitmap as the values of a one-channel gain map. */
    @NonNull
    private static Bitmap alphaOf(@NonNull Bitmap grey) {
        int width = grey.getWidth();
        int height = grey.getHeight();
        Bitmap single = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8);
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            grey.getPixels(row, 0, width, 0, y, width, 1);
            for (int x = 0; x < width; x++) {
                row[x] = Color.argb(Color.red(row[x]), 0, 0, 0);
            }
            single.setPixels(row, 0, width, 0, y, width, 1);
        }
        return single;
    }

    /**
     * The value, for each channel, that leaves a pixel's brightness alone: a gain of one,
     * placed between the map's least and greatest gains on its log scale and raised to its
     * gamma, as a byte.
     */
    @VisibleForTesting
    @NonNull
    static int[] neutral(@NonNull Gainmap gainmap) {
        float[] min = gainmap.getRatioMin();
        float[] max = gainmap.getRatioMax();
        float[] gamma = gainmap.getGamma();
        int[] neutral = new int[3];
        for (int channel = 0; channel < 3; channel++) {
            neutral[channel] = neutral(min[channel], max[channel], gamma[channel]);
        }
        return neutral;
    }

    /** {@link #neutral(Gainmap)} for one channel. */
    @VisibleForTesting
    static int neutral(float ratioMin, float ratioMax, float gamma) {
        double low = Math.log(ratioMin) / Math.log(2);
        double high = Math.log(ratioMax) / Math.log(2);
        if (!(high > low)) {
            return 0;
        }
        double position = Math.max(0, Math.min(1, -low / (high - low)));
        return (int) Math.round(Math.pow(position, gamma) * 255);
    }

    /** Pulls a gain map towards neutral wherever something covers the picture, by how much. */
    @VisibleForTesting
    static void neutralize(@NonNull Bitmap gainmap, @NonNull Bitmap coverage,
            @NonNull int[] neutral) {
        int width = gainmap.getWidth();
        int height = gainmap.getHeight();
        int[] gains = new int[width];
        int[] covered = new int[width];
        boolean single = gainmap.getConfig() == Bitmap.Config.ALPHA_8;
        for (int y = 0; y < height; y++) {
            gainmap.getPixels(gains, 0, width, 0, y, width, 1);
            coverage.getPixels(covered, 0, width, 0, y, width, 1);
            boolean changed = false;
            for (int x = 0; x < width; x++) {
                int amount = covered[x] >>> 24;
                if (amount == 0) {
                    continue;
                }
                changed = true;
                int gain = gains[x];
                if (single) {
                    gains[x] = Color.argb(mix(gain >>> 24, neutral[0], amount), 0, 0, 0);
                } else {
                    gains[x] = Color.argb(gain >>> 24,
                            mix((gain >> 16) & 0xFF, neutral[0], amount),
                            mix((gain >> 8) & 0xFF, neutral[1], amount),
                            mix(gain & 0xFF, neutral[2], amount));
                }
            }
            if (changed) {
                gainmap.setPixels(gains, 0, width, 0, y, width, 1);
            }
        }
    }

    private static int mix(int from, int to, int amount) {
        return (from * (255 - amount) + to * amount + 127) / 255;
    }

    /** A gain map with another's metadata and new contents. */
    @NonNull
    private static Gainmap withContents(@NonNull Gainmap source, @NonNull Bitmap contents) {
        if (Build.VERSION.SDK_INT >= 35) {
            return new Gainmap(source, contents);
        }
        Gainmap gainmap = new Gainmap(contents);
        float[] min = source.getRatioMin();
        float[] max = source.getRatioMax();
        float[] gamma = source.getGamma();
        float[] epsilonSdr = source.getEpsilonSdr();
        float[] epsilonHdr = source.getEpsilonHdr();
        gainmap.setRatioMin(min[0], min[1], min[2]);
        gainmap.setRatioMax(max[0], max[1], max[2]);
        gainmap.setGamma(gamma[0], gamma[1], gamma[2]);
        gainmap.setEpsilonSdr(epsilonSdr[0], epsilonSdr[1], epsilonSdr[2]);
        gainmap.setEpsilonHdr(epsilonHdr[0], epsilonHdr[1], epsilonHdr[2]);
        gainmap.setDisplayRatioForFullHdr(source.getDisplayRatioForFullHdr());
        gainmap.setMinDisplayRatioForHdrTransition(source.getMinDisplayRatioForHdrTransition());
        return gainmap;
    }
}
