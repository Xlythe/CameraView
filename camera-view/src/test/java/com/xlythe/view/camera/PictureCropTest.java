package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * A picture cut down to the shape of the view that showed it, as CameraX's view port cuts it:
 * the middle of the frame, the view's shape once the frame is turned upright.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 37)
public class PictureCropTest {
    /**
     * A landscape view on a TV, with the device held upright: the sensor's landscape frame
     * stands portrait, 720 by 1280, so the picture is its middle, 720 by 405, as CameraX's is.
     */
    @Test
    public void aLandscapeViewCutsAnUprightFrameToLandscape() {
        Rect crop = PictureCrop.centerCrop(1280, 720, 90, 1280, 720);

        assertEquals("the sensor's width is the picture's height", new Rect(437, 0, 842, 720),
                crop);
    }

    /** Held sideways the frame is already the view's shape, so nothing is cut. */
    @Test
    public void aFrameOfTheViewsShapeIsKeptWhole() {
        assertNull(PictureCrop.centerCrop(1280, 720, 0, 1280, 720));
        assertNull("turned half round, it is still that shape",
                PictureCrop.centerCrop(1280, 720, 180, 1280, 720));
        assertNull("nor turned a quarter, by a portrait view",
                PictureCrop.centerCrop(1280, 720, 270, 720, 1280));
    }

    /** A view squarer than the frame cuts its sides, in the frame's own orientation. */
    @Test
    public void aSquareViewCutsTheFramesLongSide() {
        assertEquals(new Rect(500, 0, 3500, 3000), PictureCrop.centerCrop(4000, 3000, 0, 1, 1));
        assertEquals(new Rect(500, 0, 3500, 3000), PictureCrop.centerCrop(4000, 3000, 90, 1, 1));
    }

    /** A sliver nobody would see is left, rather than costing a decode and an encode. */
    @Test
    public void aSliverIsNotCut() {
        // 3:4.04, a view a few pixels taller than the frame's shape.
        assertNull(PictureCrop.centerCrop(4000, 3000, 90, 1080, 1454));
        assertEquals("a real difference is", new Rect(0, 296, 4000, 2703),
                PictureCrop.centerCrop(4000, 3000, 0, 1080, 650));
    }

    /** No shape, or no image, cuts nothing. */
    @Test
    public void noShapeCutsNothing() {
        assertNull(PictureCrop.centerCrop(4000, 3000, 90, 0, 0));
        assertNull(PictureCrop.centerCrop(0, 0, 90, 1080, 1920));
    }

    /**
     * A JPEG is cut to the middle of the frame and encoded again: three bands across a frame
     * that stands upright when turned a quarter, cut by a landscape view, keep the middle band.
     */
    @Test
    public void aJpegIsCutToTheMiddleOfTheFrame() throws IOException {
        byte[] jpeg = bands(96, 54);

        byte[] cropped = PictureCrop.cropJpeg(jpeg, 90, 16, 9, 95);

        Bitmap picture = BitmapFactory.decodeByteArray(cropped, 0, cropped.length);
        // Stored as the sensor sees it: 30 wide by 54 tall, which is 54 by 30 upright.
        assertEquals(30, picture.getWidth());
        assertEquals(54, picture.getHeight());
        int middle = picture.getPixel(15, 27);
        assertEquals("the middle band", 255, Color.green(middle), 24);
        assertEquals(0, Color.red(middle), 24);
        assertEquals(0, Color.blue(middle), 24);
    }

    /** A JPEG already the view's shape is handed back untouched, without encoding it again. */
    @Test
    public void aJpegOfTheViewsShapeIsNotEncodedAgain() throws IOException {
        byte[] jpeg = bands(96, 54);

        assertSame(jpeg, PictureCrop.cropJpeg(jpeg, 0, 16, 9, 95));
        assertSame("nor without a shape", jpeg, PictureCrop.cropJpeg(jpeg, 90, 0, 0, 95));
    }

    /**
     * A JPEG of three vertical bands: red, green and blue, left to right. The other backends'
     * capture tests hand it over as the camera's frame.
     */
    public static byte[] bands(int width, int height) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint();
        int[] colors = {Color.RED, Color.GREEN, Color.BLUE};
        for (int band = 0; band < colors.length; band++) {
            paint.setColor(colors[band]);
            canvas.drawRect(band * width / 3f, 0, (band + 1) * width / 3f, height, paint);
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.JPEG, 100, output);
        bitmap.recycle();
        return output.toByteArray();
    }
}
