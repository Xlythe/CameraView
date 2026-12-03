package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;

import java.util.Arrays;

/**
 * Stands in for the JPEG XL add-on, whose decoder is native code that a JVM cannot load. It
 * reads a picture's size and orientation from its real header, as libjxl does, and decodes it
 * as four coloured quarters of its upright size: red, green, blue and yellow, from the top left.
 * It develops a linear raw's tile as four quarters too: cyan, magenta, white and black. Its
 * Brotli reads only stored meta-blocks, which is what the tests write.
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

    public static Bitmap developLinearRaw(byte[] tile, float[] recipe, int sampleSize) {
        if (recipe.length < 44) {
            return null;
        }
        return quarters(tile, sampleSize, Color.CYAN, Color.MAGENTA, Color.WHITE, Color.BLACK);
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
