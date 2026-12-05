package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;

import java.util.Arrays;
import java.util.List;

/**
 * Stands in for the JPEG XL add-on, whose decoder is native code that a JVM cannot load. It
 * reads a picture's size and orientation from its real header, as libjxl does, and decodes it
 * as four coloured quarters of its upright size: red, green, blue and yellow, from the top left.
 * It develops a linear raw's tile as four quarters too: cyan, magenta, white and black. It
 * develops a CFA raw as its tiles, each in one colour by its place in the list, after checking
 * each is a JPEG XL of its tile's size; as the add-on, it asks only for the tiles under the part
 * shown and the two pixels around it, or at a sample size above 1 under the blocks it averages,
 * and colours each block by its top left pixel. It develops a corrected linear raw's part shown
 * the same way, by the tiles under it, noting its corrections. Its Brotli reads only stored
 * meta-blocks, which is what the tests write.
 */
public final class FakeJxlCodec {
    private FakeJxlCodec() {}

    public static boolean isAvailable() {
        return true;
    }

    public static int[] getInfo(byte[] file) {
        JxlContainer.Header header = JxlContainer.header(codestream(file));
        if (header == null) {
            return null;
        }
        boolean turned = header.orientation >= 5;
        return new int[] {(int) (turned ? header.height : header.width),
                (int) (turned ? header.width : header.height), 0};
    }

    public static Bitmap decode(byte[] file, int sampleSize, boolean hdr) {
        return quarters(file, sampleSize, Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW);
    }

    /** A picture's upright size at a sample size, in four quarters of the given colours. */
    private static Bitmap quarters(byte[] file, int sampleSize, int... colors) {
        int[] info = getInfo(file);
        if (info == null) {
            return null;
        }
        int width = (info[0] + sampleSize - 1) / sampleSize;
        int height = (info[1] + sampleSize - 1) / sampleSize;
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint();
        for (int i = 0; i < 4; i++) {
            paint.setColor(colors[i]);
            canvas.drawRect(i % 2 == 0 ? 0 : width / 2f, i < 2 ? 0 : height / 2f,
                    i % 2 == 0 ? width / 2f : width, i < 2 ? height / 2f : height, paint);
        }
        return bitmap;
    }

    /** How many linear raw tiles have been developed since the count was last set to 0. */
    public static int linearDevelopments;

    public static Bitmap developLinearRaw(byte[] tile, float[] recipe, int sampleSize) {
        if (recipe.length < 44) {
            return null;
        }
        linearDevelopments++;
        return quarters(tile, sampleSize, Color.CYAN, Color.MAGENTA, Color.WHITE, Color.BLACK);
    }

    /** The colours of a CFA raw's tiles, by their place in the list, over again. */
    public static final int[] CFA_TILE_COLORS = {Color.RED, Color.GREEN, Color.BLUE, Color.WHITE};

    /** How many times each CFA tile was asked for, the last time a CFA raw was developed. */
    public static int[] cfaTileReads = new int[0];

    /** How many CFA raws, or regions of them, have been developed since this was set to 0. */
    public static int cfaDevelopments;

    /** Whether developing a CFA raw fails, as a native development that refuses a tile does. */
    public static boolean failCfa;

    public static Bitmap developCfaRaw(List<byte[]> tiles, int[] layout, float[] recipe,
            int sampleSize) {
        if (failCfa || layout.length < 16 || recipe.length < 29) {
            return null;
        }
        int tileWidth = layout[2];
        int tileHeight = layout[3];
        int across = (layout[0] + tileWidth - 1) / tileWidth;
        int top = layout[8];
        int left = layout[9];
        int width = (layout[11] - left + sampleSize - 1) / sampleSize;
        int height = (layout[10] - top + sampleSize - 1) / sampleSize;
        cfaDevelopments++;
        // The image rows and columns the add-on reads: two either side of the part shown, or
        // the blocks it averages, inside the active area.
        int margin = sampleSize > 1 ? 0 : 2;
        int firstRow = Math.max(layout[4], top - margin);
        int endRow = Math.min(layout[6], sampleSize > 1 ? top + height * sampleSize
                : layout[10] + margin);
        int firstColumn = Math.max(layout[5], left - margin);
        int endColumn = Math.min(layout[7], sampleSize > 1 ? left + width * sampleSize
                : layout[11] + margin);
        cfaTileReads = new int[tiles.size()];
        for (int row = firstRow / tileHeight; row <= (endRow - 1) / tileHeight; row++) {
            for (int column = firstColumn / tileWidth; column <= (endColumn - 1) / tileWidth;
                    column++) {
                int i = row * across + column;
                int[] info = getInfo(tiles.get(i));
                cfaTileReads[i]++;
                if (info == null || info[0] != tileWidth || info[1] != tileHeight) {
                    return null;
                }
            }
        }
        int[] pixels = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int tile = ((top + y * sampleSize) / tileHeight) * across
                        + (left + x * sampleSize) / tileWidth;
                pixels[y * width + x] = CFA_TILE_COLORS[tile % CFA_TILE_COLORS.length];
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
    }

    /** The corrections the last corrected CFA development was given, or null. */
    public static float[] lastCorrections;

    /** How many corrected CFA developments there have been since this was set to 0. */
    public static int correctedDevelopments;

    /** Develops a CFA raw as the uncorrected development does, noting the corrections. */
    public static Bitmap developCfaRaw(List<byte[]> tiles, int[] layout, float[] recipe,
            float[] corrections, int sampleSize) {
        lastCorrections = corrections;
        correctedDevelopments++;
        return developCfaRaw(tiles, layout, recipe, sampleSize);
    }

    /** The corrections the last corrected linear development was given, or null. */
    public static float[] lastLinearCorrections;

    /** The layout the last corrected linear development was given, or null. */
    public static int[] lastLinearLayout;

    /** How many corrected linear developments there have been since this was set to 0. */
    public static int correctedLinearDevelopments;

    /** Which tiles the last corrected linear development asked for, a count each. */
    public static int[] linearTileReads = new int[0];

    /**
     * Develops the part of a linear raw its layout shows, each pixel in the colour of the tile
     * under it, after checking each tile under the part is a JPEG XL of three channels at most
     * the tile's size; and notes the corrections.
     */
    public static Bitmap developLinearRaw(List<byte[]> tiles, int[] layout, float[] recipe,
            float[] linearization, float[] corrections, int sampleSize) {
        if (layout.length != 12 || recipe.length < 44) {
            return null;
        }
        lastLinearCorrections = corrections;
        lastLinearLayout = layout;
        correctedLinearDevelopments++;
        int tileWidth = layout[2];
        int tileHeight = layout[3];
        int across = (layout[0] + tileWidth - 1) / tileWidth;
        int top = layout[8];
        int left = layout[9];
        int width = (layout[11] - left + sampleSize - 1) / sampleSize;
        int height = (layout[10] - top + sampleSize - 1) / sampleSize;
        linearTileReads = new int[tiles.size()];
        for (int row = top / tileHeight; row <= (layout[10] - 1) / tileHeight; row++) {
            for (int column = left / tileWidth; column <= (layout[11] - 1) / tileWidth;
                    column++) {
                int i = row * across + column;
                int[] info = getInfo(tiles.get(i));
                linearTileReads[i]++;
                if (info == null || info[0] > tileWidth || info[1] > tileHeight) {
                    return null;
                }
            }
        }
        int[] pixels = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int tile = ((top + y * sampleSize) / tileHeight) * across
                        + (left + x * sampleSize) / tileWidth;
                pixels[y * width + x] = CFA_TILE_COLORS[tile % CFA_TILE_COLORS.length];
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
    }

    public static byte[] decompress(byte[] brotli) {
        // One stored meta-block of up to 64 KB after a 16-bit window, then an empty last one.
        if (brotli.length < 4 || (brotli[0] & 0x0F) != 0 || ((brotli[2] >> 4) & 1) != 1) {
            return null;
        }
        long bits = (brotli[0] & 0xFF) | (brotli[1] & 0xFF) << 8 | (brotli[2] & 0xFFL) << 16;
        int length = (int) ((bits >> 4) & 0xFFFF) + 1;
        if (brotli.length != 3 + length + 1 || brotli[brotli.length - 1] != 0x03) {
            return null;
        }
        return Arrays.copyOfRange(brotli, 3, 3 + length);
    }

    /** The codestream of either form of file. */
    private static byte[] codestream(byte[] file) {
        if (JxlContainer.isCodestream(file)) {
            return file;
        }
        IsoBoxes.Box box = IsoBoxes.find(IsoBoxes.children(file, 0, file.length), "jxlc");
        return box == null ? new byte[0] : IsoBoxes.data(file, box);
    }
}
