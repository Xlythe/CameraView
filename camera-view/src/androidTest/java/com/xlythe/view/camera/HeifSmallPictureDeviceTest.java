package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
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
 * still written as a HEIF, by an encoder that takes it, and decodes at its own size.
 *
 * <p>The pictures are drawn here rather than taken, so no camera is opened.</p>
 */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 28)
public final class HeifSmallPictureDeviceTest {
    /** The quality each picture is encoded at. */
    private static final int QUALITY = 90;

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

    /** Encodes a blue picture of a size as a HEIF, and asserts it decodes at that size, blue. */
    private static void assertEncodes(int width, int height) throws IOException {
        Context context = ApplicationProvider.getApplicationContext();
        File file = new File(context.getCacheDir(), "heif-small-" + width + "x" + height + ".heic");
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            bitmap.eraseColor(Color.BLUE);
            HeifEncoder.encode(bitmap, QUALITY, false, file);
            assertEquals(MediaTags.FORMAT_HEIF, MediaTags.open(file).getFormat());
            Bitmap decoded = BitmapFactory.decodeFile(file.getPath());
            assertNotNull("the HEIF decodes", decoded);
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
