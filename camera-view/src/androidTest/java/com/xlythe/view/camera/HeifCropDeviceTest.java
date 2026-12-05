package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Rect;
import android.location.Location;
import android.os.Build;
import android.util.Log;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The camera's own HEIC cut to the view's shape (#449): encoded once, as a HEIF, keeping the tags
 * the camera wrote, at the view's shape and the picture's turn.
 *
 * <p>It used to be cut through a JPEG, which the picture then had made a HEIF again from: two
 * lossy encodes. No emulator camera lists HEIC outputs, so the HEIC here is one this device
 * writes the way a camera does, sensor-side up and tagged, and it goes through the Camera2
 * backend's own picture saver, as a frame from a camera that writes HEIC would. The device's real
 * decoder and HEVC encoder do the work.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class HeifCropDeviceTest {
    /** The tag this logs what it measured under. */
    private static final String TAG = "HeifCropDeviceTest";
    /** The frame as the sensor writes it: landscape. */
    private static final int WIDTH = 1600;
    private static final int HEIGHT = 1200;
    /** Rows of red along its top and of blue along its bottom, which a cut to the view loses. */
    private static final int EDGE = 150;
    /** The picture's turn to stand upright, as a back camera's is held upright. */
    private static final int ORIENTATION = 90;
    /** The view's shape: a tall phone screen, which no sensor frame is. */
    private static final Size VIEW = new Size(1080, 1920);
    /** The quality asked for. */
    private static final int QUALITY = 90;

    /** The device's encoders, put back after each test counts what they encode. */
    private PictureCrop.HeifRegionEncoder mOwnCropEncoder;
    private HeifPictures.Encoder mOwnRewriteEncoder;
    /** The files the test writes, deleted after it. */
    private final List<File> mFiles = new CopyOnWriteArrayList<>();

    @Before
    public void assumeAnHevcEncoder() {
        Assume.assumeTrue("HEIF needs API 28", Build.VERSION.SDK_INT >= 28);
        Assume.assumeTrue("no HEVC encoder here", HeifEncoder.isSupported(false));
        mOwnCropEncoder = PictureCrop.sHeifEncoder;
        mOwnRewriteEncoder = HeifPictures.sEncoder;
    }

    @After
    public void restoreTheEncoders() {
        if (Build.VERSION.SDK_INT >= 28) {
            PictureCrop.sHeifEncoder = mOwnCropEncoder;
            HeifPictures.sEncoder = mOwnRewriteEncoder;
        }
        for (File file : mFiles) {
            assertTrue(!file.exists() || file.delete());
        }
    }

    @Test
    public void aCamerasHeicCutToTheViewIsEncodedOnceAsAHeif() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        byte[] heic = cameraHeic(context);
        AtomicInteger cutAsHeif = new AtomicInteger();
        AtomicInteger madeHeifFromJpeg = new AtomicInteger();
        PictureCrop.HeifRegionEncoder crop = mOwnCropEncoder;
        HeifPictures.Encoder rewrite = mOwnRewriteEncoder;
        PictureCrop.sHeifEncoder = (picture, region, quality, heif) -> {
            cutAsHeif.incrementAndGet();
            crop.encode(picture, region, quality, heif);
        };
        HeifPictures.sEncoder = (jpeg, quality, heif) -> {
            madeHeifFromJpeg.incrementAndGet();
            rewrite.encode(jpeg, quality, heif);
        };
        File picture = file(context, "cut.heic");

        assertTrue("the picture is saved", save(context, heic, picture));
        int savedFormat = MediaTags.open(picture).getFormat();
        Log.i(TAG, "the saver left format " + savedFormat);
        // As the backend does next with a picture taken as HEIF.
        assertTrue(HeifPictures.rewrite(picture, QUALITY));

        Log.i(TAG, "encoded " + cutAsHeif.get() + " time(s) as a HEIF cut, "
                + madeHeifFromJpeg.get() + " from a JPEG; " + heic.length + " bytes whole, "
                + picture.length() + " cut");
        assertEquals("the saver leaves a HEIF", MediaTags.FORMAT_HEIF, savedFormat);
        assertEquals("cut once, as a HEIF", 1, cutAsHeif.get());
        assertEquals("and never made a HEIF again from a JPEG", 0, madeHeifFromJpeg.get());

        MediaTags tags = MediaTags.open(picture);
        assertEquals(MediaTags.FORMAT_HEIF, tags.getFormat());
        assertEquals("turned as the picture is", ORIENTATION, tags.getRotation());
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(picture.getPath(), bounds);
        assertEquals("image/heif", bounds.outMimeType);
        // Stored sensor-side up: the full width, and the middle 900 rows, which stand 900 by
        // 1600 once turned: the view's shape.
        assertEquals(WIDTH, bounds.outWidth);
        assertEquals(900, bounds.outHeight);
        Bitmap shown = ImageDecoder.decodeBitmap(ImageDecoder.createSource(picture),
                (decoder, info, source) -> decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE));
        assertEquals(900, shown.getWidth());
        assertEquals(1600, shown.getHeight());
        assertEquals((double) VIEW.getWidth() / VIEW.getHeight(),
                (double) shown.getWidth() / shown.getHeight(), 0.01);

        Bitmap stored = BitmapFactory.decodeFile(picture.getPath());
        for (int y : new int[] {2, stored.getHeight() / 2, stored.getHeight() - 3}) {
            int color = stored.getPixel(WIDTH / 2, y);
            assertTrue(String.format(Locale.US, "row %d is the frame's middle, green, not its"
                            + " red or blue edge: #%06x", y, color & 0xFFFFFF),
                    Color.green(color) > 2 * Math.max(Color.red(color), Color.blue(color)));
        }

        ExifInterface exif = new ExifInterface(picture.getPath());
        assertEquals("the camera's exposure", 0.02,
                exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0), 1e-9);
        assertEquals("the camera's sensitivity", 400,
                exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0));
        assertEquals("the camera's make", "Camera maker",
                exif.getAttribute(ExifInterface.TAG_MAKE));
        assertEquals("the camera's XMP", "Camera title", tags.getTitle());

        // At the bit budget the quality asks for, as a HEIF made from a JPEG gets: the same
        // part, cut as a JPEG at the quality and encoded as a HEIF, as it was before. How close
        // either lands to its budget is the device's encoder's.
        @SuppressWarnings("deprecation") // The only form before API 31, which this runs on too.
        BitmapRegionDecoder decoder = BitmapRegionDecoder.newInstance(
                file(context, "camera.heic").getPath(), false);
        Bitmap kept = decoder.decodeRegion(new Rect(0, EDGE, WIDTH, HEIGHT - EDGE), null);
        decoder.recycle();
        File asJpeg = file(context, "kept.jpg");
        try (FileOutputStream output = new FileOutputStream(asJpeg)) {
            assertTrue(kept.compress(Bitmap.CompressFormat.JPEG, QUALITY, output));
        }
        File viaJpeg = file(context, "via-jpeg.heic");
        HeifEncoder.encodeJpeg(asJpeg, QUALITY, viaJpeg);
        Log.i(TAG, String.format(Locale.US, "the part kept: %d bytes as a JPEG at %d, %d as a"
                        + " HEIF made from it, %d as this cut", asJpeg.length(), QUALITY,
                viaJpeg.length(), picture.length()));
        assertTrue("the cut's " + picture.length() + " bytes against the " + viaJpeg.length()
                        + " of a HEIF made from a JPEG of it",
                picture.length() <= viaJpeg.length() * 3 / 2);
        File[] left = picture.getParentFile().listFiles((dir, name) -> name.startsWith("crop-"));
        assertFalse("no scratch file is left beside it", left != null && left.length > 0);
    }

    /**
     * A HEIC as a camera that writes them hands one over: the sensor's landscape frame, no turn
     * of its own, and tags only the camera knows. Its middle is green, shaded across and with a
     * little grain, as a photo is, with red along the top and blue along the bottom.
     */
    @NonNull
    private byte[] cameraHeic(@NonNull Context context) throws Exception {
        Bitmap frame = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Random random = new Random(449);
        int[] row = new int[WIDTH];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                int grain = random.nextInt(8);
                int shade = x * 60 / WIDTH + grain;
                row[x] = y < EDGE ? Color.rgb(180 + shade, grain, grain)
                        : y >= HEIGHT - EDGE ? Color.rgb(grain, grain, 180 + shade)
                        : Color.rgb(shade, 120 + shade, shade);
            }
            frame.setPixels(row, 0, WIDTH, 0, y, WIDTH, 1);
        }
        File file = file(context, "camera.heic");
        try (FileOutputStream output = new FileOutputStream(file)) {
            assertTrue(frame.compress(Bitmap.CompressFormat.JPEG, 100, output));
        }
        ExifInterface exif = new ExifInterface(file.getPath());
        exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, "0.02");
        exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, "400");
        exif.setAttribute(ExifInterface.TAG_MAKE, "Camera maker");
        exif.saveAttributes();
        MediaTags tags = MediaTags.open(file);
        tags.setTitle("Camera title");
        tags.save();
        // Made a HEIF the way a JPEG taken as one is, before the counting starts.
        assertTrue(HeifPictures.rewrite(file, 95));
        assertEquals(MediaTags.FORMAT_HEIF, MediaTags.open(file).getFormat());
        return Files.readAllBytes(file.toPath());
    }

    /**
     * Saves a picture the camera handed over as the Camera2 backend's picture saver does, cut to
     * the view, turned as a back camera held upright turns it.
     */
    private static boolean save(@NonNull Context context, @NonNull byte[] picture,
            @NonNull File file) throws Exception {
        Class<?> saver = Class.forName("com.xlythe.view.camera.v2.PictureSession$ImageSaver");
        Constructor<?> constructor = saver.getDeclaredConstructor(Context.class, Location.class,
                byte[].class, int.class, boolean.class, File.class,
                ExifCaptureParameters.class, Size.class, int.class);
        constructor.setAccessible(true);
        Object task = constructor.newInstance(context, null, picture, ORIENTATION, false, file,
                new ExifCaptureParameters(), VIEW, QUALITY);
        Method run = saver.getDeclaredMethod("doInBackground", Void[].class);
        run.setAccessible(true);
        return (Boolean) run.invoke(task, (Object) new Void[0]);
    }

    /** A file in the app's cache, deleted after the test. */
    @NonNull
    private File file(@NonNull Context context, @NonNull String name) {
        File file = new File(context.getCacheDir(), name);
        mFiles.add(file);
        return file;
    }
}
