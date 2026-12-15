package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;

/**
 * A picture with a side smaller than the hardware HEVC encoder takes, as Qualcomm's 96x96 is, is
 * still written as a HEIF, by an encoder that takes it, and decodes at its own size. So does one
 * cut into a grid of tiles at least {@link HeifEncoder#MIN_GRID_TILE} each way, which Android
 * decodes where it decodes no grid of smaller tiles (#742), as an AVIF too where the device
 * writes one. A picture too small for such a grid with an odd side is refused, not written.
 *
 * <p>The pictures are drawn here rather than taken, so no camera is opened.</p>
 */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 28)
public final class HeifSmallPictureDeviceTest {
    /** The quality each picture is encoded at. */
    private static final int QUALITY = 90;
    /**
     * Sizes cut into grids whose tiles were under 64 pixels: short, narrow, and odd small sides,
     * which the grid crops its tiles to.
     */
    private static final int[][] SMALL_GRIDS = {
            {640, 60}, {640, 2}, {60, 640}, {101, 200}, {200, 101}, {33, 100}, {65, 65},
            {1000, 1},
    };

    @Before
    public void assumeAnHevcEncoder() {
        Assume.assumeTrue("no HEVC encoder here", HeifEncoder.isSupported(false));
    }

    @Test
    public void aNarrowPictureIsWritten() throws IOException {
        assertEncodes(90, 128);
    }

    @Test
    public void aShortPictureCutInTilesIsWritten() throws IOException {
        assertEncodes(1024, 80);
    }

    @Test
    public void aTinyPictureIsWritten() throws IOException {
        assertEncodes(16, 16);
    }

    /** Pictures whose grids had tiles under 64 pixels, which wrote files that didn't decode. */
    @Test
    public void gridsOfSmallPicturesDecode() throws IOException {
        for (boolean avif : new boolean[] {false, true}) {
            if (avif && !HeifEncoder.isSupported(true)) {
                continue;
            }
            for (int[] size : SMALL_GRIDS) {
                assertEncodes(size[0], size[1], avif);
            }
        }
    }

    @Test
    public void aTinyPictureWithAnOddSideIsRefused() {
        Context context = ApplicationProvider.getApplicationContext();
        File file = new File(context.getCacheDir(), "heif-small-refused.heic");
        Bitmap bitmap = Bitmap.createBitmap(33, 40, Bitmap.Config.ARGB_8888);
        try {
            assertThrows(IOException.class,
                    () -> HeifEncoder.encode(bitmap, QUALITY, false, file));
            assertFalse("nothing written", file.exists());
        } finally {
            bitmap.recycle();
        }
    }

    /** Encodes a blue picture of a size as a HEIF, and asserts it decodes at that size, blue. */
    private static void assertEncodes(int width, int height) throws IOException {
        assertEncodes(width, height, false /* avif */);
    }

    /**
     * Encodes a blue picture of a size as a HEIF or an AVIF, and asserts it decodes at that size,
     * blue.
     */
    private static void assertEncodes(int width, int height, boolean avif) throws IOException {
        Context context = ApplicationProvider.getApplicationContext();
        File file = new File(context.getCacheDir(),
                "heif-small-" + width + "x" + height + (avif ? ".avif" : ".heic"));
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            bitmap.eraseColor(Color.BLUE);
            HeifEncoder.encode(bitmap, QUALITY, avif, file);
            assertEquals(avif ? MediaTags.FORMAT_AVIF : MediaTags.FORMAT_HEIF,
                    MediaTags.open(file).getFormat());
            Bitmap decoded = BitmapFactory.decodeFile(file.getPath());
            assertNotNull(width + "x" + height + (avif ? " AVIF" : " HEIF") + " decodes",
                    decoded);
            try {
                assertEquals("width", width, decoded.getWidth());
                assertEquals("height", height, decoded.getHeight());
                int pixel = decoded.getPixel(width / 2, height / 2);
                assertTrue("blue in the middle: " + Integer.toHexString(pixel),
                        Color.blue(pixel) > 160 && Color.red(pixel) < 96
                                && Color.green(pixel) < 96);
            } finally {
                decoded.recycle();
            }
        } finally {
            bitmap.recycle();
            assertTrue(!file.exists() || file.delete());
        }
    }
}
