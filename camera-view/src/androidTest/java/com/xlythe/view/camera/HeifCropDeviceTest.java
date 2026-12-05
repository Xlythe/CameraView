package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Rect;
import android.location.Location;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.test.CameraTestActivity;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
    /** The camera, for the picture taken through one. */
    @Rule
    public final GrantPermissionRule permissions =
            GrantPermissionRule.grant(Manifest.permission.CAMERA);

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
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        if (Build.VERSION.SDK_INT >= 28) {
            PictureCrop.sHeifEncoder = mOwnCropEncoder;
            HeifPictures.sEncoder = mOwnRewriteEncoder;
        }
        for (File file : mFiles) {
            assertTrue(!file.exists() || file.delete());
        }
    }

    /**
     * On a camera that writes HEIC itself, a HEIF picture taken through Camera2 in a view of a
     * shape the camera has no still of: cut once as a HEIF, to the view's shape upright, with the
     * Exif and XMP the camera wrote. Checked by numbers alone, and every picture deleted.
     */
    @Test
    public void aHeicTheCameraWritesIsCutOnceAsAHeifToTheView() throws Exception {
        Assume.assumeTrue("the camera's own HEIC needs API 29", Build.VERSION.SDK_INT >= 29);
        Assume.assumeTrue("no back camera here lists HEIC outputs", backListsHeic());
        Context context = ApplicationProvider.getApplicationContext();
        File original = file(context, "camera-original.heic");
        File picture = file(context, "taken.heic");
        AtomicInteger cutAsHeif = new AtomicInteger();
        AtomicInteger madeHeifFromJpeg = new AtomicInteger();
        PictureCrop.HeifRegionEncoder crop = mOwnCropEncoder;
        HeifPictures.Encoder rewrite = mOwnRewriteEncoder;
        PictureCrop.sHeifEncoder = (source, region, quality, heif) -> {
            // The camera's HEIC as it wrote it, before it's cut or tagged, to compare against.
            Files.copy(source.toPath(), original.toPath(), StandardCopyOption.REPLACE_EXISTING);
            cutAsHeif.incrementAndGet();
            crop.encode(source, region, quality, heif);
        };
        HeifPictures.sEncoder = (jpeg, quality, heif) -> {
            madeHeifFromJpeg.incrementAndGet();
            rewrite.encode(jpeg, quality, heif);
        };
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA2);
        AtomicInteger viewWidth = new AtomicInteger();
        AtomicInteger viewHeight = new AtomicInteger();
        CountDownLatch saved = new CountDownLatch(1);
        AtomicReference<String> failure = new AtomicReference<>();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CountDownLatch opened = new CountDownLatch(1);
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setFlash(CameraView.Flash.OFF);
                camera.setShutterSoundEnabled(false);
                camera.setImageConfirmationEnabled(false);
                camera.setMatchPreviewAspectRatio(true);
                camera.setPictureFormat(CameraView.PictureFormat.HEIF);
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override public void onCameraClosed() {}
                        });
                camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File file) {
                        saved.countDown();
                    }

                    @Override public void onFailure() {
                        failure.set("the picture failed");
                        saved.countDown();
                    }
                });
                camera.open();
            });
            assertTrue("the camera should open", opened.await(30, TimeUnit.SECONDS));
            // Settled, so the picture is the camera's own HEIC at the view's turn.
            SystemClock.sleep(2_000);
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                assertEquals(CameraView.PictureFormat.HEIF, camera.getPictureFormat());
                viewWidth.set(camera.getWidth());
                viewHeight.set(camera.getHeight());
                camera.takePicture(picture);
            });
            assertTrue("the picture should be saved", saved.await(30, TimeUnit.SECONDS));
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
        assertEquals(null, failure.get());

        BitmapFactory.Options originalBounds = bounds(original);
        BitmapFactory.Options cutBounds = bounds(picture);
        MediaTags tags = MediaTags.open(picture);
        int rotation = tags.getRotation();
        boolean quarter = rotation % 180 != 0;
        int uprightWidth = quarter ? cutBounds.outHeight : cutBounds.outWidth;
        int uprightHeight = quarter ? cutBounds.outWidth : cutBounds.outHeight;
        double viewShape = (double) viewWidth.get() / viewHeight.get();
        report("camera", String.format(Locale.US, "%s: the camera wrote %dx%d (%d bytes);"
                        + " cut once as a HEIF %d, from a JPEG %d; %dx%d stored, turned %d, shown"
                        + " %dx%d (%.4f)"
                        + " in a %dx%d view (%.4f); %d bytes", Build.MODEL,
                originalBounds.outWidth, originalBounds.outHeight, original.length(),
                cutAsHeif.get(), madeHeifFromJpeg.get(), cutBounds.outWidth,
                cutBounds.outHeight, rotation, uprightWidth, uprightHeight,
                (double) uprightWidth / uprightHeight, viewWidth.get(), viewHeight.get(),
                viewShape, picture.length()));
        assertEquals("cut once, as a HEIF", 1, cutAsHeif.get());
        assertEquals("and never made a HEIF from a JPEG", 0, madeHeifFromJpeg.get());
        assertEquals(MediaTags.FORMAT_HEIF, tags.getFormat());
        assertEquals("image/heif", cutBounds.outMimeType);
        assertTrue("cut along one side only", (cutBounds.outWidth == originalBounds.outWidth
                && cutBounds.outHeight < originalBounds.outHeight)
                || (cutBounds.outHeight == originalBounds.outHeight
                && cutBounds.outWidth < originalBounds.outWidth));
        assertEquals("the view's shape, upright", viewShape,
                (double) uprightWidth / uprightHeight, 0.01);

        ExifInterface before = new ExifInterface(original.getPath());
        ExifInterface after = new ExifInterface(picture.getPath());
        int compared = 0;
        for (String tag : new String[] {ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL,
                ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER,
                ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH,
                ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_APERTURE_VALUE,
                ExifInterface.TAG_METERING_MODE, ExifInterface.TAG_LENS_MODEL}) {
            String written = before.getAttribute(tag);
            if (written != null) {
                assertEquals("the camera's " + tag, written, after.getAttribute(tag));
                compared++;
            }
        }
        Set<String> cameraXmp = xmpNamespaces(MediaTags.open(original));
        Set<String> keptXmp = xmpNamespaces(tags);
        report("tags", "kept " + compared + " of the camera's Exif tags; its XMP namespaces "
                + cameraXmp + ", the cut's " + keptXmp);
        assertTrue("the camera wrote Exif to compare", compared > 0);
        for (String namespace : cameraXmp) {
            assertTrue("the camera's XMP " + namespace, keptXmp.contains(namespace));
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
        // The crop names its scratch file after the picture; the cache holds other tests' files.
        String scratchEnd = "-" + picture.getName();
        File[] left = picture.getParentFile().listFiles(
                (dir, name) -> name.startsWith("crop-") && name.endsWith(scratchEnd));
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

    /** Logs a measurement and puts it in the instrumentation output, where a run keeps it. */
    private static void report(@NonNull String key, @NonNull String value) {
        Log.i(TAG, key + ": " + value);
        Bundle bundle = new Bundle();
        bundle.putString(TAG + "." + key, value);
        InstrumentationRegistry.getInstrumentation().sendStatus(0, bundle);
    }

    /** A picture's stored size and type, decoded no further. */
    @NonNull
    private static BitmapFactory.Options bounds(@NonNull File file) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        return bounds;
    }

    /**
     * The namespaces a file's XMP declares, but those {@link MediaTags#copyTo} leaves out as
     * describing data a copy doesn't have.
     */
    @NonNull
    private static Set<String> xmpNamespaces(@NonNull MediaTags tags) throws Exception {
        Field container = MediaTags.class.getDeclaredField("mContainer");
        container.setAccessible(true);
        Set<String> namespaces = new HashSet<>(
                ((MediaContainer) container.get(tags)).xmp().namespaces());
        Field notCopied = MediaTags.class.getDeclaredField("NOT_COPIED");
        notCopied.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<String> excluded = (Set<String>) notCopied.get(null);
        namespaces.removeAll(excluded);
        return namespaces;
    }

    /** Whether the first back camera lists HEIC outputs, which Camera2 then writes itself. */
    private static boolean backListsHeic() throws Exception {
        CameraManager manager = ApplicationProvider.getApplicationContext()
                .getSystemService(CameraManager.class);
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) {
                continue;
            }
            StreamConfigurationMap map =
                    characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.HEIC);
            return sizes != null && sizes.length > 0;
        }
        return false;
    }

    /** A file in the app's cache, deleted after the test. */
    @NonNull
    private File file(@NonNull Context context, @NonNull String name) {
        File file = new File(context.getCacheDir(), name);
        mFiles.add(file);
        return file;
    }
}
