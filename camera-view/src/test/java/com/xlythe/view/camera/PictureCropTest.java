package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;

import androidx.exifinterface.media.ExifInterface;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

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
        File jpeg = write(bands(96, 54));

        assertTrue(PictureCrop.cropJpeg(jpeg, 90, 16, 9, 95));

        Bitmap picture = BitmapFactory.decodeFile(jpeg.getPath());
        // Stored as the sensor sees it: 30 wide by 54 tall, which is 54 by 30 upright.
        assertEquals(30, picture.getWidth());
        assertEquals(54, picture.getHeight());
        int middle = picture.getPixel(15, 27);
        assertEquals("the middle band", 255, Color.green(middle), 24);
        assertEquals(0, Color.red(middle), 24);
        assertEquals(0, Color.blue(middle), 24);
    }

    /** A JPEG already the view's shape is left untouched, without encoding it again. */
    @Test
    public void aJpegOfTheViewsShapeIsNotEncodedAgain() throws IOException {
        byte[] bytes = bands(96, 54);
        File jpeg = write(bytes);

        assertFalse(PictureCrop.cropJpeg(jpeg, 0, 16, 9, 95));
        assertFalse("nor without a shape", PictureCrop.cropJpeg(jpeg, 90, 0, 0, 95));
        assertArrayEquals(bytes, Files.readAllBytes(jpeg.toPath()));
    }

    /**
     * A cut picture keeps what the camera wrote about it: the exposure and white balance the
     * camera reports only in its own Exif, its make and its XMP. Its size is the cut's, not the
     * frame's.
     */
    @Test
    public void aCutJpegKeepsTheCamerasMetadata() throws IOException {
        File jpeg = write(cameraJpeg(96, 54));

        assertTrue(PictureCrop.cropJpeg(jpeg, 90, 16, 9, 95));

        ExifInterface exif = new ExifInterface(jpeg.getPath());
        assertEquals(0.2, exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0), 1e-9);
        assertEquals(ExifInterface.WHITE_BALANCE_MANUAL,
                exif.getAttributeInt(ExifInterface.TAG_WHITE_BALANCE, -1));
        assertEquals("Camera maker", exif.getAttribute(ExifInterface.TAG_MAKE));
        assertEquals(30, exif.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 30));
        assertEquals(54, exif.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, 54));
        assertEquals("the camera's XMP", "Camera title",
                MediaTags.open(jpeg).getTitle());
        File[] left = jpeg.getParentFile().listFiles((dir, name) -> name.startsWith("crop-"));
        assertEquals("no scratch file is left beside it", 0, left == null ? 0 : left.length);
    }

    /**
     * {@link #bands} as a camera writes it: tagged with an exposure, a white balance set by hand,
     * a make, its size, and a title in its XMP.
     */
    public static byte[] cameraJpeg(int width, int height) throws IOException {
        File file = write(bands(width, height));
        ExifInterface exif = new ExifInterface(file.getPath());
        exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, "0.2");
        exif.setAttribute(ExifInterface.TAG_WHITE_BALANCE,
                Integer.toString(ExifInterface.WHITE_BALANCE_MANUAL));
        exif.setAttribute(ExifInterface.TAG_MAKE, "Camera maker");
        exif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, Integer.toString(width));
        exif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, Integer.toString(height));
        exif.saveAttributes();
        MediaTags tags = MediaTags.open(file);
        tags.setTitle("Camera title");
        tags.save();
        return Files.readAllBytes(file.toPath());
    }

    /** A JPEG in a folder of its own, so a scratch file left beside it can be seen. */
    private static File write(byte[] jpeg) throws IOException {
        File folder = Files.createTempDirectory("picture-crop").toFile();
        folder.deleteOnExit();
        File file = new File(folder, "picture.jpg");
        file.deleteOnExit();
        Files.write(file.toPath(), jpeg);
        return file;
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
