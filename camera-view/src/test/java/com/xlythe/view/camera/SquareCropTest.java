package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Rect;

import androidx.exifinterface.media.ExifInterface;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLog;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** The centre-square crop a 1:1 picture is made with. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class SquareCropTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    @Before
    public void showTheLog() {
        // A crop that fails says why only in the log.
        ShadowLog.stream = System.out;
    }

    @Test
    public void theSquareIsCentred() {
        assertEquals(new Rect(50, 0, 350, 300), SquareCrop.centreSquare(400, 300));
        assertEquals(new Rect(0, 50, 300, 350), SquareCrop.centreSquare(300, 400));
        assertEquals(new Rect(0, 0, 200, 200), SquareCrop.centreSquare(200, 200));
    }

    /** A square within 24 MP is read whole, and a full-resolution one halved until it fits. */
    @Test
    public void aHugeSquareIsHalvedUntilItFits() {
        assertEquals("a 12 MP picture's 9 MP square", 1, SquareCrop.sampleSize(3000));
        assertEquals("a 50 MP picture's 37.5 MP square", 2, SquareCrop.sampleSize(6120));
        assertEquals("a 200 MP picture's 150 MP square", 4, SquareCrop.sampleSize(12240));
    }

    /**
     * A 4:3 JPEG becomes its centre square, keeping its Exif: the orientation, which a centred
     * square needs no change to, and the camera's own fields.
     */
    @Test
    public void aPictureBecomesItsCentreSquareWithItsExif() throws IOException {
        File file = jpeg(400, 300);
        ExifInterface exif = new ExifInterface(file.getPath());
        exif.setAttribute(ExifInterface.TAG_ORIENTATION,
                Integer.toString(ExifInterface.ORIENTATION_ROTATE_90));
        exif.setAttribute(ExifInterface.TAG_MAKE, "Xlythe");
        exif.saveAttributes();

        assertTrue(SquareCrop.crop(file, 90));

        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        assertEquals(300, bounds.outWidth);
        assertEquals(300, bounds.outHeight);
        ExifInterface cropped = new ExifInterface(file.getPath());
        assertEquals(ExifInterface.ORIENTATION_ROTATE_90,
                cropped.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0));
        assertEquals("Xlythe", cropped.getAttribute(ExifInterface.TAG_MAKE));
        // The left and right eighths, painted red, are gone; the centre was green.
        Bitmap bitmap = BitmapFactory.decodeFile(file.getPath());
        int edge = bitmap.getPixel(12, 150);
        assertTrue("the centre is what is left", Color.green(edge) > Color.red(edge));
        assertFalse("nothing is left beside it",
                new File(file.getParentFile(), "square-" + file.getName()).exists());
    }

    /** A picture another reader still has open is cropped all the same. */
    @Test
    public void aPictureOpenElsewhereIsStillCropped() throws IOException {
        File file = jpeg(400, 300);

        try (InputStream reader = new FileInputStream(file)) {
            assertTrue(SquareCrop.crop(file, 90));
        }

        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        assertEquals(300, bounds.outWidth);
        assertEquals(300, bounds.outHeight);
    }

    @Test
    public void aSquarePictureIsLeftAsItIs() throws IOException {
        File file = jpeg(200, 200);
        long before = file.length();

        assertTrue(SquareCrop.crop(file, 90));

        assertEquals(before, file.length());
    }

    /** What a crop would lose is left uncropped, and so is a file that is not a JPEG. */
    @Test
    public void onlyAPlainJpegIsCropped() throws IOException {
        File file = jpeg(400, 300);
        assertTrue(SquareCrop.applies(file, CameraView.PictureFormat.JPEG, false));
        assertTrue("a RAW picture's JPEG is cropped; its DNG is never offered",
                SquareCrop.applies(file, CameraView.PictureFormat.RAW_JPEG, false));
        assertFalse("a gain map would be lost",
                SquareCrop.applies(file, CameraView.PictureFormat.ULTRA_HDR, false));
        assertFalse("a motion photo's clip would be lost",
                SquareCrop.applies(file, CameraView.PictureFormat.JPEG, true));
        File dng = folder.newFile("raw.dng");
        try (OutputStream out = new FileOutputStream(dng)) {
            out.write(new byte[] {'I', 'I', 42, 0});
        }
        assertFalse(SquareCrop.applies(dng, CameraView.PictureFormat.RAW_JPEG, false));
    }

    /** A JPEG green in the middle and red at the left and right eighths. */
    private File jpeg(int width, int height) throws IOException {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.GREEN);
        for (int x = 0; x < width / 8; x++) {
            for (int y = 0; y < height; y++) {
                bitmap.setPixel(x, y, Color.RED);
                bitmap.setPixel(width - 1 - x, y, Color.RED);
            }
        }
        File file = folder.newFile("picture-" + width + "x" + height + ".jpg");
        try (OutputStream out = new FileOutputStream(file)) {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out);
        }
        return file;
    }
}
