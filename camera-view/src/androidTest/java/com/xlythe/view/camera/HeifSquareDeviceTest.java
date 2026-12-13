package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * A square HEIF is encoded from the centre square of a 4:3 picture by the device's own HEVC
 * encoder, whether the picture is the camera's JPEG or a HEIF already (#517).
 *
 * <p>The pictures are drawn here rather than taken, so no camera is opened: blue in the centre
 * square, red and green in the strips either side of it, which a square cut anywhere but the
 * centre would keep.</p>
 */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 28)
@RequiresApi(28)
public final class HeifSquareDeviceTest {
    /** The drawn picture's width, 4:3 with its height. */
    private static final int WIDTH = 640;
    /** The drawn picture's height, and so the side of its centre square. */
    private static final int HEIGHT = 480;
    /** The quality each picture is encoded at. */
    private static final int QUALITY = 90;

    @Before
    public void assumeAnHevcEncoder() {
        Assume.assumeTrue("no HEVC encoder here", HeifEncoder.isSupported(false));
    }

    @Test
    public void aJpegIsEncodedAsItsCentreSquare() throws IOException {
        File picture = drawnJpeg("heif-square-from-jpeg.jpg");
        try {
            assertTrue("the JPEG was rewritten", HeifPictures.rewrite(picture, QUALITY, true));
            assertIsTheCentreSquare(picture);
        } finally {
            assertTrue(picture.delete());
        }
    }

    @Test
    public void aHeifIsEncodedAsItsCentreSquare() throws IOException {
        File picture = drawnJpeg("heif-square-from-heif.heic");
        try {
            assertTrue("the JPEG was encoded whole", HeifPictures.rewrite(picture, QUALITY, false));
            assertEquals(MediaTags.FORMAT_HEIF, MediaTags.open(picture).getFormat());
            assertEquals("and kept its shape", WIDTH, bounds(picture).outWidth);

            assertTrue("the HEIF was rewritten", HeifPictures.rewrite(picture, QUALITY, true));
            assertIsTheCentreSquare(picture);
        } finally {
            assertTrue(picture.delete());
        }
    }

    /** Asserts a file is a HEIF of the drawn picture's centre square, and nothing either side. */
    private static void assertIsTheCentreSquare(@NonNull File picture) throws IOException {
        assertEquals(MediaTags.FORMAT_HEIF, MediaTags.open(picture).getFormat());
        BitmapFactory.Options bounds = bounds(picture);
        assertEquals("square", bounds.outWidth, bounds.outHeight);
        assertEquals("as tall as the picture", HEIGHT, bounds.outHeight);
        Bitmap square = BitmapFactory.decodeFile(picture.getPath());
        assertNotNull("the HEIF decodes", square);
        try {
            // A few pixels in from each edge, clear of the encoder's blur across the boundary.
            for (int x : new int[] {8, HEIGHT / 2, HEIGHT - 9}) {
                int pixel = square.getPixel(x, HEIGHT / 2);
                assertTrue("blue at x=" + x + ", not a strip beside the centre: "
                                + Integer.toHexString(pixel),
                        Color.blue(pixel) > 160 && Color.red(pixel) < 96
                                && Color.green(pixel) < 96);
            }
        } finally {
            square.recycle();
        }
    }

    @NonNull
    private static BitmapFactory.Options bounds(@NonNull File picture) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(picture.getPath(), bounds);
        return bounds;
    }

    /** A 4:3 JPEG, blue in its centre square, red to the left of it and green to the right. */
    @NonNull
    private static File drawnJpeg(@NonNull String name) throws IOException {
        Context context = ApplicationProvider.getApplicationContext();
        File file = new File(context.getCacheDir(), name);
        Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            Paint paint = new Paint();
            int strip = (WIDTH - HEIGHT) / 2;
            paint.setColor(Color.RED);
            canvas.drawRect(0, 0, strip, HEIGHT, paint);
            paint.setColor(Color.BLUE);
            canvas.drawRect(strip, 0, WIDTH - strip, HEIGHT, paint);
            paint.setColor(Color.GREEN);
            canvas.drawRect(WIDTH - strip, 0, WIDTH, HEIGHT, paint);
            try (OutputStream out = new FileOutputStream(file)) {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, out));
            }
        } finally {
            bitmap.recycle();
        }
        return file;
    }
}
