package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.test.CameraTestActivity;
import com.xlythe.view.camera.test.DeviceState;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * A HEIF picture on each backend, through the device's own camera and encoder, beside a JPEG
 * taken just before it: the platform's decoders read the HEIF at the JPEG's size and with its
 * picture, and its Exif names the same camera and turn.
 *
 * <p>Both files are kept in the test app's external files, to be read by other tools.</p>
 */
@RunWith(Parameterized.class)
public final class HeifPictureDeviceTest {
    private static final String TAG = "HeifPictureDevice";

    /** How long to wait for the camera or a picture. */
    private static final long TIMEOUT_MILLIS = 30_000;

    /** How many pictures the burst takes. */
    private static final int BURST_COUNT = 3;

    /**
     * The widest the two pictures may differ, on average, in each channel out of 255. They are
     * two captures, which the camera may expose apart: on the API 37 emulator Camera2's differed
     * by up to 12.4 after matching their brightness, and the old API's, exposed alike, by 2.3. A
     * picture turned the wrong way differs by more than twice as much, which the test checks
     * too: by 83 to 95 on the emulator's scene, and by 2 to 11 in a dim room on a Pixel 6 Pro,
     * where the pictures differed by 0.6 to 1.3.
     */
    private static final double MAX_MEAN_DIFFERENCE = 20;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions =
            GrantPermissionRule.grant(Manifest.permission.CAMERA);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    public HeifPictureDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue("no camera on this device",
                context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY));
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void aHeifIsTheJpegsPicture() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setFlash(CameraView.Flash.OFF);
                camera.setShutterSoundEnabled(false);
                camera.setImageConfirmationEnabled(false);
                if (!camera.isOpen()) {
                    camera.open();
                }
            });
            assertTrue("the camera did not open on " + backend,
                    waitFor(scenario, activity -> activity.getCameraView().isOpen()));
            AtomicReference<Boolean> supported = new AtomicReference<>();
            scenario.onActivity(activity -> supported.set(activity.getCameraView()
                    .isPictureFormatSupported(CameraView.PictureFormat.HEIF)));
            boolean expected = Build.VERSION.SDK_INT >= 28 && HeifEncoder.isSupported(false);
            assertEquals("HEIF is offered where there's an HEVC encoder", expected,
                    supported.get());
            if (Build.VERSION.SDK_INT < 28 || !expected) {
                scenario.onActivity(activity -> {
                    CameraView camera = activity.getCameraView();
                    camera.setPictureFormat(CameraView.PictureFormat.HEIF);
                    assertEquals(CameraView.PictureFormat.JPEG, camera.getPictureFormat());
                });
                Log.i(TAG, backend + ": no HEVC encoder, so HEIF isn't offered");
                return;
            }

            File jpeg = take(scenario, CameraView.PictureFormat.JPEG, "picture-%s.jpg");
            // Counts the JPEGs encoded as HEIF, to tell the camera's own HEIC from ours.
            HeifPictures.Encoder own = HeifPictures.sEncoder;
            AtomicInteger encoded = new AtomicInteger();
            HeifPictures.sEncoder = (source, quality, output) -> {
                encoded.incrementAndGet();
                own.encode(source, quality, output);
            };
            File heif;
            try {
                heif = take(scenario, CameraView.PictureFormat.HEIF, "picture-%s.heic");
            } finally {
                HeifPictures.sEncoder = own;
            }
            boolean camerasOwn = backend == CameraView.Backend.CAMERA2 && backListsHeic();
            Log.i(TAG, backend + (camerasOwn ? ": the camera's own HEIC" : ": transcoded")
                    + ", " + encoded.get() + " encoded");
            assertEquals(backend + "'s HEIF is " + (camerasOwn ? "the camera's own" : "ours"),
                    camerasOwn ? 0 : 1, encoded.get());
            if (!camerasOwn) {
                assertTrue(backend + "'s HEIF of " + heif.length() + " bytes is no smaller than"
                        + " its JPEG's " + jpeg.length(), heif.length() < jpeg.length());
            }

            MediaTags jpegTags = MediaTags.open(jpeg);
            MediaTags heifTags = MediaTags.open(heif);
            assertEquals(MediaTags.FORMAT_JPEG, jpegTags.getFormat());
            assertEquals(MediaTags.FORMAT_HEIF, heifTags.getFormat());

            BitmapFactory.Options jpegSize = bounds(jpeg);
            BitmapFactory.Options heifSize = bounds(heif);
            assertEquals("image/heif", heifSize.outMimeType);
            assertEquals(jpegSize.outWidth, heifSize.outWidth);
            assertEquals(jpegSize.outHeight, heifSize.outHeight);

            ExifInterface jpegExif = new ExifInterface(jpeg.getPath());
            ExifInterface heifExif = new ExifInterface(heif.getPath());
            for (String tag : new String[] {ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL,
                    ExifInterface.TAG_ORIENTATION, ExifInterface.TAG_SOFTWARE}) {
                assertEquals(backend + "'s " + tag, jpegExif.getAttribute(tag),
                        heifExif.getAttribute(tag));
            }
            assertEquals("the HEIF says when it was taken wherever the JPEG does",
                    jpegExif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) != null,
                    heifExif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) != null);
            assertEquals(jpegTags.getRotation(), heifTags.getRotation());
            assertEquals(jpegTags.isMirrored(), heifTags.isMirrored());

            // The platform's decoder turns each as it says, and the two show the same scene.
            Bitmap jpegShown = shown(jpeg);
            Bitmap heifShown = shown(heif);
            assertEquals(jpegShown.getWidth(), heifShown.getWidth());
            assertEquals(jpegShown.getHeight(), heifShown.getHeight());
            // Two pictures, so the camera may have exposed them differently: each channel of the
            // HEIF is scaled to the JPEG's mean before they are compared.
            double difference = meanDifference(jpegShown, heifShown);
            Log.i(TAG, String.format(Locale.US, "%s: %dx%d turned %d; JPEG %d bytes, HEIF %d"
                            + " bytes (%.0f%%); exposed %s s and %s s; mean difference %.1f"
                            + " after matching brightness", backend,
                    heifSize.outWidth, heifSize.outHeight, heifTags.getRotation(),
                    jpeg.length(), heif.length(), 100.0 * heif.length() / jpeg.length(),
                    jpegExif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME),
                    heifExif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME), difference));
            assertTrue(backend + "'s HEIF differs from its JPEG by " + difference,
                    difference < MAX_MEAN_DIFFERENCE);
            // The comparison would see a picture turned the wrong way.
            double turned = meanDifference(jpegShown, turned(heifShown));
            Log.i(TAG, String.format(Locale.US, "%s: the HEIF turned half way differs by %.1f",
                    backend, turned));
            assertTrue(backend + "'s check misses a turned picture: " + turned,
                    turned > 2 * difference);
            save(jpegShown, String.format(Locale.US, "shown-%s-jpeg.png", name()));
            save(heifShown, String.format(Locale.US, "shown-%s-heif.png", name()));
            assertFalse("the partial HEIF was moved into place",
                    new File(heif.getPath() + ".heif-partial").exists());
        }
    }

    /** A burst in HEIF writes a HEIF for each picture, reported once each is one. */
    @Test
    public void aHeifBurstWritesHeifs() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setFlash(CameraView.Flash.OFF);
                camera.setShutterSoundEnabled(false);
                if (!camera.isOpen()) {
                    camera.open();
                }
            });
            assertTrue("the camera did not open on " + backend,
                    waitFor(scenario, activity -> activity.getCameraView().isOpen()));
            AtomicReference<Boolean> supported = new AtomicReference<>();
            scenario.onActivity(activity -> supported.set(activity.getCameraView()
                    .isPictureFormatSupported(CameraView.PictureFormat.HEIF)));
            Assume.assumeTrue("no HEVC encoder here", supported.get());

            File directory = new File(InstrumentationRegistry.getInstrumentation()
                    .getTargetContext().getExternalFilesDir(null),
                    "burst-" + backend.name().toLowerCase(Locale.US));
            assertTrue(directory.isDirectory() || directory.mkdirs());
            List<File> pictures = new CopyOnWriteArrayList<>();
            CountDownLatch finished = new CountDownLatch(1);
            AtomicReference<Integer> count = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setPictureFormat(CameraView.PictureFormat.HEIF);
                camera.startBurst(directory, BURST_COUNT, new CameraView.OnBurstListener() {
                    @Override public void onBurstImageCaptured(@NonNull File file) {
                        pictures.add(file);
                    }

                    @Override public void onBurstFinished(int taken) {
                        count.set(taken);
                        finished.countDown();
                    }
                });
            });
            assertTrue("the burst never finished",
                    finished.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
            Log.i(TAG, backend + ": burst of " + count.get() + ", " + pictures);
            assertEquals(BURST_COUNT, (int) count.get());
            assertEquals(BURST_COUNT, pictures.size());
            for (File picture : pictures) {
                assertTrue(picture.getName(), picture.getName().endsWith(".heic"));
                assertEquals(picture.getName(), MediaTags.FORMAT_HEIF,
                        MediaTags.open(picture).getFormat());
                assertEquals("image/heif", bounds(picture).outMimeType);
            }
        }
    }

    /** Takes a picture in a format into the test app's external files. */
    @NonNull
    private File take(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull CameraView.PictureFormat format, @NonNull String name) throws Exception {
        File file = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getExternalFilesDir(null),
                String.format(Locale.US, name, backend.name().toLowerCase(Locale.US)));
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> saved = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            camera.setPictureFormat(format);
            assertEquals(format, camera.getPictureFormat());
            camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                @Override public void onImageConfirmation() {}

                @Override public void onImageCaptured(File captured) {
                    saved.set(captured);
                    finished.countDown();
                }

                @Override public void onFailure() {
                    finished.countDown();
                }
            });
            camera.takePicture(file);
        });
        assertTrue("the picture never arrived",
                finished.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
        assertNotNull(backend + " failed to take a " + format + " picture", saved.get());
        return saved.get();
    }

    /** A picture's stored size and type, without decoding it. */
    @NonNull
    private static BitmapFactory.Options bounds(@NonNull File file) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), options);
        assertTrue("the platform can't read " + file, options.outWidth > 0);
        return options;
    }

    /**
     * A picture as the platform shows it, turned as it says, at a size small enough to compare:
     * ImageDecoder from API 28, which reads a HEIF's rotation and a JPEG's Exif alike.
     */
    @RequiresApi(28)
    @NonNull
    private static Bitmap shown(@NonNull File file) throws Exception {
        Bitmap bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file),
                (decoder, info, source) -> {
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    decoder.setTargetSampleSize(8);
                });
        return bitmap.copy(Bitmap.Config.ARGB_8888, false);
    }

    /** Whether the first back camera lists HEIC outputs, which Camera2 then writes itself. */
    private static boolean backListsHeic() throws Exception {
        if (Build.VERSION.SDK_INT < 29) {
            return false;
        }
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
            Log.i(TAG, "camera " + id + " lists HEIC at " + Arrays.toString(sizes));
            return sizes != null && sizes.length > 0;
        }
        return false;
    }

    /** The backend's name, as files are named. */
    @NonNull
    private String name() {
        return backend.name().toLowerCase(Locale.US);
    }

    /** A picture turned half way round. */
    @NonNull
    private static Bitmap turned(@NonNull Bitmap bitmap) {
        Matrix matrix = new Matrix();
        matrix.postRotate(180);
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix,
                false);
    }

    /** Keeps a picture as the platform showed it, beside the files, to be looked at. */
    private static void save(@NonNull Bitmap bitmap, @NonNull String name) throws Exception {
        File file = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getExternalFilesDir(null), name);
        try (FileOutputStream out = new FileOutputStream(file)) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }

    /**
     * How far apart two pictures' channels are, on average, out of 255, once each channel of the
     * second is scaled to the first's mean.
     */
    private static double meanDifference(@NonNull Bitmap a, @NonNull Bitmap b) {
        int width = a.getWidth();
        int height = a.getHeight();
        int[] pixelsA = new int[width * height];
        int[] pixelsB = new int[width * height];
        a.getPixels(pixelsA, 0, width, 0, 0, width, height);
        b.getPixels(pixelsB, 0, width, 0, 0, width, height);
        double total = 0;
        for (int shift = 0; shift <= 16; shift += 8) {
            double sumA = 0;
            double sumB = 0;
            for (int i = 0; i < pixelsA.length; i++) {
                sumA += (pixelsA[i] >> shift) & 0xFF;
                sumB += (pixelsB[i] >> shift) & 0xFF;
            }
            double gain = sumB == 0 ? 1 : sumA / sumB;
            for (int i = 0; i < pixelsA.length; i++) {
                total += Math.abs(((pixelsA[i] >> shift) & 0xFF)
                        - Math.min(255, ((pixelsB[i] >> shift) & 0xFF) * gain));
            }
        }
        return total / (3.0 * pixelsA.length);
    }

    private static boolean waitFor(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull Predicate<CameraTestActivity> condition) throws InterruptedException {
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS;
        while (SystemClock.uptimeMillis() < deadline) {
            AtomicReference<Boolean> met = new AtomicReference<>(false);
            scenario.onActivity(activity -> met.set(condition.test(activity)));
            if (met.get()) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }
}
