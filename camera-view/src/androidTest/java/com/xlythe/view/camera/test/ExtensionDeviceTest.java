package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraExtensionCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.media.ExifInterface;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.PhotoModeTesting;
import com.xlythe.view.camera.gl.BackgroundBlur;
import com.xlythe.view.camera.gl.BackgroundReplacer;
import com.xlythe.view.camera.gl.SegmentationMask;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Every photo mode, on every backend, on a real camera: through the phone maker's own processing
 * where the camera has it, and through the library's where it does not.
 *
 * <p>Only the device can say which modes the camera has. The emulator has none, so there this
 * proves the library's: night, HDR and auto merging a burst, face retouch, and background blur,
 * live or on each picture, and the refusals. On a phone with modes of its own, it proves those
 * run through the camera rather than the library.</p>
 *
 * <p>Pictures are measured and deleted. With the instrumentation argument
 * {@code keepPictures=true} each is also copied to the app's external files, under
 * {@code extensions/}, so that what a mode did can be looked at; that is for an emulator's
 * scene only.</p>
 */
@RunWith(Parameterized.class)
public final class ExtensionDeviceTest {
    private static final String TAG = "ExtensionDeviceTest";
    /**
     * Long enough for a mode that stacks frames, which can take several seconds, and for an
     * emulator drawing a full-size still through its software GL, which takes up to half a
     * minute.
     */
    private static final long TIMEOUT_SECONDS = 60;
    /** Long enough for a session to reconfigure, and for exposure, focus and masks to settle. */
    private static final long SETTLE_MILLIS = 3_000;
    /** Every photo mode but NONE, in the order they are tried. */
    private static final int[] PHOTO_MODES = {
            CameraView.PhotoMode.BACKGROUND_BLUR,
            CameraView.PhotoMode.HDR,
            CameraView.PhotoMode.NIGHT,
            CameraView.PhotoMode.FACE_RETOUCH,
            CameraView.PhotoMode.AUTO,
    };

    /** Every photo mode, NONE first, as {@link CameraView#getSupportedPhotoModes} lists them. */
    private static final List<Integer> ALL_PHOTO_MODES = Arrays.asList(
            CameraView.PhotoMode.NONE,
            CameraView.PhotoMode.BACKGROUND_BLUR,
            CameraView.PhotoMode.HDR,
            CameraView.PhotoMode.NIGHT,
            CameraView.PhotoMode.FACE_RETOUCH,
            CameraView.PhotoMode.AUTO);

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(
                CameraView.Backend.CAMERA2,
                CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
    );

    /** A failure the emulator's stalling camera HAL caused is a skip, as across the suite. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    /** The activity the camera is in, while a test has it open. */
    @Nullable
    private ActivityScenario<CameraTestActivity> scenario;

    /** The picture {@link #takeAndDescribePicture} last took. */
    @Nullable
    private File lastPicture;

    /** Every picture taken, deleted after each test. */
    private final List<File> pictures = new ArrayList<>();

    /** How many shutters the last picture had. */
    private final AtomicInteger shutters = new AtomicInteger();

    public ExtensionDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefaults() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        PhotoModeTesting.forceBlurFallback(false);
        for (File picture : pictures) {
            if (picture.exists() && !picture.delete()) {
                Log.w(TAG, "Failed to delete " + picture);
            }
        }
        pictures.clear();
    }

    /**
     * Every backend offers every mode on every lens: the camera's own where it has them, and the
     * library's otherwise. On the camera2 backend, the modes it runs through the camera are
     * exactly those the platform lists with a preview and a still.
     */
    @Test
    public void offersEveryModeTheCamerasOwnWhereItHasThem() throws Exception {
        withOpenCamera(camera -> {
            // The first question reaches the phone maker's extension service, on this thread.
            long asked = SystemClock.elapsedRealtime();
            camera.isPhotoModeSupported(CameraView.PhotoMode.NIGHT);
            Log.i(TAG, backend + " answered its first photo mode question in "
                    + (SystemClock.elapsedRealtime() - asked) + " ms");
            for (CameraView.LensFacing lens : lenses(camera)) {
                useLens(lens);
                List<Integer> supported = camera.getSupportedPhotoModes();
                Log.i(TAG, backend + " " + lens + " offers " + names(supported));
                assertEquals("every mode, on every backend and lens", ALL_PHOTO_MODES,
                        supported);
                Set<String> own = new TreeSet<>();
                own.add(name(CameraView.PhotoMode.NONE));
                for (int photoMode : photoModes()) {
                    onMain(() -> camera.setPhotoMode(photoMode));
                    if (PhotoModeTesting.ownPhotoMode(camera) == photoMode) {
                        own.add(name(photoMode));
                    }
                }
                onMain(() -> camera.setPhotoMode(CameraView.PhotoMode.NONE));
                Log.i(TAG, backend + " " + lens + " runs " + own + " through the camera");
                if (backend == CameraView.Backend.LEGACY) {
                    assertEquals("the old API has no modes of its own",
                            names(Collections.singletonList(CameraView.PhotoMode.NONE)), own);
                } else if (backend == CameraView.Backend.CAMERA2) {
                    String cameraId = cameraIdFor(lens);
                    logWhatThePlatformSays(cameraId);
                    assertEquals("the platform's list for camera " + cameraId,
                            platformOffers(cameraId), own);
                }
            }
        });
    }

    /**
     * A picture comes back through every mode on each lens, and through none, so the two can be
     * compared: each with one shutter, as a JPEG, tagged with its scene. A mode the library
     * processes is tagged as processed, and changes the picture as it should: night brightens a
     * dim scene, HDR lifts its shadows and brightens a dim scene, and background blur with no
     * one in the frame softens it.
     * While a mode is on the zoom is held to the mode's own range.
     */
    @Test
    public void everyPhotoModeTakesAPicture() throws Exception {
        withOpenCamera(camera -> {
            for (CameraView.LensFacing lens : lenses(camera)) {
                useLens(lens);
                double plainDetail = takeAndDescribePicture(camera, lens,
                        CameraView.PhotoMode.NONE, "");
                File plain = lastPicture;
                double plainMean = meanLuma(plain);
                double plainShadows = shadowLuma(plain);
                for (int photoMode : photoModes()) {
                    camera.setPhotoMode(photoMode);
                    sleep(SETTLE_MILLIS);
                    assertEquals(photoMode, camera.getPhotoMode());
                    int own = PhotoModeTesting.ownPhotoMode(camera);
                    int processed = PhotoModeTesting.processedPhotoMode(camera);
                    boolean live = PhotoModeTesting.isBlurringLive(camera);
                    String how = own == photoMode ? "the camera's own"
                            : processed == photoMode ? "the library's, on the picture"
                            : live ? "the library's, live" : "nothing";
                    Log.i(TAG, String.format(Locale.US, "%s %s %s runs through %s, zooms %.2f"
                                    + " to %.2f", backend, lens, name(photoMode), how,
                            camera.getMinZoomRatio(), camera.getMaxZoomRatio()));
                    assertTrue(name(photoMode) + " runs through something",
                            own == photoMode || processed == photoMode || live);
                    assertFalse("pictures are JPEGs while a mode is on",
                            camera.isPictureFormatSupported(CameraView.PictureFormat.RAW));
                    double detail = takeAndDescribePicture(camera, lens, photoMode, "");
                    assertEquals("one shutter, however many frames", 1, shutters.get());
                    ExifInterface exif = new ExifInterface(lastPicture.getAbsolutePath());
                    String scene = exif.getAttribute(ExifInterface.TAG_SCENE_CAPTURE_TYPE);
                    if (own == photoMode) {
                        // The phone maker's processing writes its own tags, which are kept.
                        Log.i(TAG, backend + " " + lens + " " + name(photoMode)
                                + " through the camera tags its scene " + scene);
                        continue;
                    }
                    if (photoMode == CameraView.PhotoMode.NIGHT) {
                        assertEquals("a night scene", "3", scene);
                    } else if (photoMode == CameraView.PhotoMode.BACKGROUND_BLUR) {
                        assertEquals("a blurred background is a portrait", "2", scene);
                    }
                    if (processed != photoMode) {
                        continue;
                    }
                    // Face retouch leaves a picture with no face in it exactly as it was taken.
                    if (photoMode != CameraView.PhotoMode.FACE_RETOUCH) {
                        assertEquals("processed after it was taken", "1",
                                exif.getAttribute(ExifInterface.TAG_CUSTOM_RENDERED));
                    }
                    double mean = meanLuma(lastPicture);
                    double shadows = shadowLuma(lastPicture);
                    Log.i(TAG, String.format(Locale.US, "%s %s %s against none: mean %.1f to"
                                    + " %.1f, shadows %.1f to %.1f, detail %.1f to %.1f",
                            backend, lens, name(photoMode), plainMean, mean, plainShadows,
                            shadows, plainDetail, detail));
                    if (photoMode == CameraView.PhotoMode.NIGHT && plainMean < 90) {
                        assertTrue("night brightens a dim scene", brightened(plainMean, mean));
                    } else if (photoMode == CameraView.PhotoMode.HDR && plainShadows < 60) {
                        assertTrue("HDR lifts the shadows", shadows >= plainShadows);
                        if (plainMean < 60) {
                            assertTrue("HDR brightens a dim picture", mean > plainMean);
                        }
                    } else if (photoMode == CameraView.PhotoMode.BACKGROUND_BLUR) {
                        assertTrue("with no one in the frame, all of it is blurred",
                                detail < plainDetail);
                    }
                }
                camera.setPhotoMode(CameraView.PhotoMode.NONE);
                sleep(SETTLE_MILLIS);
            }
        });
    }

    /**
     * A dim scene, the camera's exposure turned all the way down: night through the library
     * brightens it, and HDR through the library lifts its shadows and brightens it. Run on the
     * back lens, with each mode's own pictures compared with one taken without it a moment
     * before, and HDR's with one taken a moment after.
     */
    @Test
    public void theLibrarysNightAndHdrBrightenADimScene() throws Exception {
        withOpenCamera(camera -> {
            Assume.assumeTrue("this camera cannot be dimmed",
                    camera.isExposureCompensationSupported());
            camera.setExposureCompensation(camera.getMinExposureCompensation());
            sleep(SETTLE_MILLIS);
            try {
                for (int photoMode : new int[] {CameraView.PhotoMode.NIGHT,
                        CameraView.PhotoMode.HDR}) {
                    camera.setPhotoMode(CameraView.PhotoMode.NONE);
                    sleep(SETTLE_MILLIS);
                    takeAndDescribePicture(camera, CameraView.LensFacing.BACK,
                            CameraView.PhotoMode.NONE, "-dim-before-" + name(photoMode));
                    double plainMean = meanLuma(lastPicture);
                    double plainShadows = shadowLuma(lastPicture);
                    camera.setPhotoMode(photoMode);
                    sleep(SETTLE_MILLIS);
                    boolean library = PhotoModeTesting.processedPhotoMode(camera) == photoMode;
                    takeAndDescribePicture(camera, CameraView.LensFacing.BACK, photoMode,
                            "-dim");
                    double mean = meanLuma(lastPicture);
                    double shadows = shadowLuma(lastPicture);
                    Log.i(TAG, String.format(Locale.US, "%s dim %s through %s: mean %.1f to"
                                    + " %.1f, shadows %.1f to %.1f", backend, name(photoMode),
                            library ? "the library" : "the camera", plainMean, mean,
                            plainShadows, shadows));
                    if (!library) {
                        continue;
                    }
                    if (photoMode == CameraView.PhotoMode.NIGHT) {
                        Assume.assumeTrue("the scene is not dim: " + plainMean, plainMean < 100);
                        assertTrue("night brightens a dim scene", brightened(plainMean, mean));
                    } else {
                        // Against a picture taken just after, at the exposure the burst's frames
                        // had. The one before can be exposed for longer than both: on the Pixel
                        // 6 Pro, after the camera's own night, CameraX's exposure was still
                        // coming down, at 2.5 times the burst's.
                        camera.setPhotoMode(CameraView.PhotoMode.NONE);
                        sleep(SETTLE_MILLIS);
                        takeAndDescribePicture(camera, CameraView.LensFacing.BACK,
                                CameraView.PhotoMode.NONE, "-dim-after-HDR");
                        double afterMean = meanLuma(lastPicture);
                        double afterShadows = shadowLuma(lastPicture);
                        Log.i(TAG, String.format(Locale.US, "%s dim HDR against the picture"
                                        + " after it: mean %.1f to %.1f, shadows %.1f to %.1f",
                                backend, afterMean, mean, afterShadows, shadows));
                        assertTrue("HDR lifts the shadows", shadows >= afterShadows);
                        // Only a dim picture is sure to be lifted. The emulator's scene turned
                        // down is still a mid-grey one with a narrow range, which HDR leaves as
                        // it is, so its mean only differs by what differs between two pictures.
                        if (afterMean < 60) {
                            assertTrue("HDR brightens a dim picture", mean > afterMean);
                        }
                    }
                }
            } finally {
                camera.setPhotoMode(CameraView.PhotoMode.NONE);
                camera.setExposureCompensation(0);
            }
        });
    }

    /**
     * Background blur through the library's own blur, forced on a camera that has one of its own
     * so the two can be compared on one phone. With no person in the frame the segmenter takes
     * the whole scene for background, so the picture comes out softer than one without the mode.
     */
    @Test
    public void theLibraryBlursTheBackgroundItself() throws Exception {
        Assume.assumeTrue("the old camera API draws no frames",
                backend != CameraView.Backend.LEGACY);
        DeviceState.assumeYuvBuffersWork();
        PhotoModeTesting.forceBlurFallback(true);
        withOpenCamera(camera -> {
            Assume.assumeTrue("this build reports no frame effects",
                    camera.isPhotoModeSupported(CameraView.PhotoMode.BACKGROUND_BLUR));
            for (CameraView.LensFacing lens : lenses(camera)) {
                useLens(lens);
                double sharp = takeAndDescribePicture(
                        camera, lens, CameraView.PhotoMode.NONE, "-before-library-blur");
                camera.setPhotoMode(CameraView.PhotoMode.BACKGROUND_BLUR);
                sleep(SETTLE_MILLIS);
                double blurred = takeAndDescribePicture(
                        camera, lens, CameraView.PhotoMode.BACKGROUND_BLUR, "-library");
                assertEquals("a blurred background is a portrait", "2",
                        new ExifInterface(lastPicture.getAbsolutePath())
                                .getAttribute(ExifInterface.TAG_SCENE_CAPTURE_TYPE));
                camera.setPhotoMode(CameraView.PhotoMode.NONE);
                sleep(SETTLE_MILLIS);
                assertTrue(String.format(Locale.US,
                                "the library's blur should soften the %s picture: detail %.1f"
                                        + " against %.1f without it", lens, blurred, sharp),
                        blurred < sharp);
            }
        });
    }

    /**
     * The library's blur, handed a mask by hand that keeps only the top-left quarter of the
     * picture as shown, keeps that quarter sharp and blurs the other three, on either lens. A
     * mask drawn upside down, or mirrored, would keep another quarter sharp instead.
     */
    @Test
    public void theLibrarysBlurKeepsWhatTheMaskSays() throws Exception {
        Assume.assumeTrue("the old camera API draws no frames",
                backend != CameraView.Backend.LEGACY);
        withOpenCamera(camera -> {
            Assume.assumeTrue("this build reports no frame effects",
                    camera.isFrameEffectSupported());
            for (CameraView.LensFacing lens : lenses(camera)) {
                useLens(lens);
                takeAndDescribePicture(camera, lens, CameraView.PhotoMode.NONE, "-before-mask");
                double[] sharp = quarterDetail(lastPicture);

                BackgroundBlur blur = new BackgroundBlur();
                blur.setMask(topLeftQuarter());
                camera.setFrameRenderer(blur);
                sleep(SETTLE_MILLIS);
                takeAndDescribePicture(camera, lens, CameraView.PhotoMode.NONE, "-top-left-mask");
                double[] masked = quarterDetail(lastPicture);
                camera.setFrameRenderer(null);
                sleep(SETTLE_MILLIS);

                String quarters = String.format(Locale.US,
                        "%s %s: detail by quarter %.1f %.1f %.1f %.1f, masked %.1f %.1f %.1f %.1f",
                        backend, lens, sharp[0], sharp[1], sharp[2], sharp[3],
                        masked[0], masked[1], masked[2], masked[3]);
                Log.i(TAG, quarters);
                Assume.assumeTrue("the scene has no detail to blur: " + quarters,
                        sharp[0] > 0 && sharp[1] > 0 && sharp[2] > 0 && sharp[3] > 0);
                double kept = masked[0] / sharp[0];
                for (int quarter = 1; quarter < 4; quarter++) {
                    assertTrue("the top-left quarter is the one kept sharp: " + quarters,
                            masked[quarter] / sharp[quarter] < kept);
                }
            }
        });
    }

    /**
     * A mode stays on, and takes pictures, through what a camera app does around it: closing and
     * opening the camera, switching lens and back, and changing the quality and the flash.
     */
    @Test
    public void aPhotoModeLastsThroughTheCameraLifecycle() throws Exception {
        withOpenCamera(camera -> {
            int photoMode = anyPhotoMode(camera);
            Assume.assumeTrue(backend + " offers no photo mode on this camera",
                    photoMode != CameraView.PhotoMode.NONE);
            camera.setPhotoMode(photoMode);
            sleep(SETTLE_MILLIS);
            takeAndDescribePicture(camera, CameraView.LensFacing.BACK, photoMode, "-on");

            reopen();
            assertEquals("the mode outlives the camera closing", photoMode,
                    camera.getPhotoMode());
            takeAndDescribePicture(camera, CameraView.LensFacing.BACK, photoMode, "-reopened");

            for (CameraView.LensFacing lens : lenses(camera)) {
                useLens(lens);
                assertEquals(photoMode, camera.getPhotoMode());
                takeAndDescribePicture(camera, lens, photoMode, "-switched");
            }
            useLens(CameraView.LensFacing.BACK);

            camera.setQuality(CameraView.Quality.MEDIUM);
            camera.setFlash(CameraView.Flash.OFF);
            sleep(SETTLE_MILLIS);
            assertEquals(photoMode, camera.getPhotoMode());
            takeAndDescribePicture(
                    camera, CameraView.LensFacing.BACK, photoMode, "-medium-quality");
            assertFalse("still refusing analysis after all that",
                    camera.startFrameAnalysis(frame -> {}));
            camera.setQuality(CameraView.Quality.HIGH);
        });
    }

    /**
     * A mode produces a preview and pictures, and nothing else: recording, analysis, barcode
     * scanning, background replacement and streaming are refused while it is on, and come back
     * once it is off.
     */
    @Test
    public void aPhotoModeRefusesWhatItCannotProduce() throws Exception {
        withOpenCamera(camera -> {
            int photoMode = anyPhotoMode(camera);
            Assume.assumeTrue(backend + " offers no photo mode on this camera",
                    photoMode != CameraView.PhotoMode.NONE);
            camera.setPhotoMode(photoMode);
            sleep(SETTLE_MILLIS);

            AtomicBoolean failed = new AtomicBoolean();
            CountDownLatch reported = new CountDownLatch(1);
            camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                @Override public void onVideoConfirmation() {}

                @Override public void onVideoCaptured(File saved) {
                    reported.countDown();
                }

                @Override public void onFailure() {
                    failed.set(true);
                    reported.countDown();
                }
            });
            camera.startRecording(temporaryFile(".mp4"));
            boolean answered = reported.await(5, TimeUnit.SECONDS);
            if (camera.isRecording()) {
                camera.stopRecording();
                reported.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            }
            Log.i(TAG, backend + " recording with " + name(photoMode) + ": answered="
                    + answered + " failed=" + failed.get());
            assertTrue("a recording with " + name(photoMode) + " on has to be refused",
                    failed.get());

            assertFalse("analysis with " + name(photoMode) + " on has to be refused",
                    camera.startFrameAnalysis(frame -> {}));
            assertFalse("a barcode scan with " + name(photoMode) + " on has to be refused",
                    camera.enterBarcodeScanner(barcodes -> {},
                            com.xlythe.view.camera.Barcode.Format.QR_CODE));
            assertFalse("background replacement with " + name(photoMode) + " on has to be"
                            + " refused",
                    camera.enterBackgroundReplacement(new BackgroundReplacer()));
            assertThrows("a stream with " + name(photoMode) + " on has to be refused",
                    IllegalStateException.class, camera::stream);
            AtomicInteger burst = new AtomicInteger(-1);
            CountDownLatch burstFinished = new CountDownLatch(1);
            // Called off the main thread, the burst is posted there, and so is its answer.
            camera.startBurst(temporaryFolder(), 3, new CameraView.OnBurstListener() {
                @Override public void onBurstFinished(int count) {
                    burst.set(count);
                    burstFinished.countDown();
                }
            });
            burstFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertEquals("a burst with " + name(photoMode) + " on finishes with nothing", 0,
                    burst.get());
            assertFalse("a sweep with " + name(photoMode) + " on has to be refused",
                    camera.startPanorama(temporaryFile(".jpg"), CameraView.PanoramaMode.PANORAMA,
                            () -> {}));

            // And with it off again, the camera analyzes, and the mode cannot start beside it.
            camera.setPhotoMode(CameraView.PhotoMode.NONE);
            sleep(SETTLE_MILLIS);
            if (DeviceState.canFillYuvBuffers() && backend != CameraView.Backend.LEGACY) {
                // The old camera API has no frames to analyze, mode or not.
                assertTrue(camera.startFrameAnalysis(frame -> {}));
                camera.setPhotoMode(photoMode);
                assertEquals("a mode set while frames are analyzed has to be refused",
                        CameraView.PhotoMode.NONE, camera.getPhotoMode());
                camera.stopFrameAnalysis();
            }
        });
    }

    /**
     * Takes a picture on one lens and logs what came back: how long it took, how it was exposed,
     * the scene it is tagged with, and how bright and how sharp it is.
     *
     * @return how much detail it has, as {@link #detail} measures it
     */
    private double takeAndDescribePicture(CameraView camera, CameraView.LensFacing lens,
            int photoMode, String suffix) throws Exception {
        File file = temporaryFile(".jpg");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> captured = new AtomicReference<>();
        shutters.set(0);
        camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}

            @Override public void onShutter() {
                shutters.incrementAndGet();
            }

            @Override public void onImageCaptured(File saved) {
                captured.set(saved);
                finished.countDown();
            }

            @Override public void onFailure() {
                finished.countDown();
            }
        });
        DeviceState.turnTheFlashOff(camera);
        long start = SystemClock.elapsedRealtime();
        camera.takePicture(file);
        String what = backend + " " + lens + " " + name(photoMode) + suffix;
        assertTrue("the " + what + " capture never reported",
                finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        long millis = SystemClock.elapsedRealtime() - start;
        assertNotNull("the " + what + " capture failed", captured.get());
        assertTrue(captured.get().length() > 0);

        File kept = captured.get();
        if (keepsPictures()) {
            kept = keep(kept, backend + "-" + lens + "-" + name(photoMode) + suffix);
        }
        lastPicture = kept;
        ExifInterface exif = new ExifInterface(kept.getAbsolutePath());
        double detail = quarterDetail(kept)[4];
        Log.i(TAG, String.format(Locale.US,
                "%s: %d ms, %d bytes, %sx%s, exposure %s s, ISO %s, scene %s, mean luma %.1f,"
                        + " edges %.2f, detail %.1f",
                what, millis, kept.length(),
                exif.getAttribute(ExifInterface.TAG_IMAGE_WIDTH),
                exif.getAttribute(ExifInterface.TAG_IMAGE_LENGTH),
                exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME),
                exif.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS),
                exif.getAttribute(ExifInterface.TAG_SCENE_CAPTURE_TYPE),
                meanLuma(kept), edgeStrength(kept), detail));
        return detail;
    }

    /** Closes the camera and opens it again, waiting for it to settle. */
    private void reopen() throws Exception {
        CountDownLatch opened = new CountDownLatch(1);
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            camera.setOnCameraStateChangedListener(
                    new CameraView.OnCameraStateChangedListener() {
                        @Override public void onCameraOpened() {
                            opened.countDown();
                        }

                        @Override public void onCameraClosed() {}
                    });
            camera.close();
            camera.open();
        });
        assertTrue("the camera did not open again",
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        sleep(SETTLE_MILLIS);
    }

    /** A mask that keeps the top-left quarter of the picture as shown, and nothing else. */
    private static SegmentationMask topLeftQuarter() {
        int width = 64;
        int height = 64;
        ByteBuffer confidence = ByteBuffer.allocateDirect(width * height * 4)
                .order(ByteOrder.nativeOrder());
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                confidence.putFloat(x < width / 2 && y < height / 2 ? 1f : 0f);
            }
        }
        confidence.position(0);
        return new SegmentationMask(confidence, width, height, false /* mirrored */);
    }

    /**
     * How much detail each quarter of a picture has, upright as its Exif says it is shown - top
     * left, top right, bottom left, bottom right - and then the whole picture: the mean squared
     * difference between neighbouring pixels of a reduced copy. Squared, because a blur spreads a
     * hard edge out without changing the sum of the plain differences across it, which a scene of
     * flat colours is all edges of.
     */
    private static double[] quarterDetail(File file) throws IOException {
        Bitmap bitmap = decodeUpright(file);
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int[] pixels = pixels(bitmap);
        double[] sums = new double[5];
        long[] counts = new long[5];
        for (int y = 0; y < height - 1; y++) {
            for (int x = 0; x < width - 1; x++) {
                int quarter = (y < height / 2 ? 0 : 2) + (x < width / 2 ? 0 : 1);
                int here = luma(pixels[y * width + x]);
                int across = here - luma(pixels[y * width + x + 1]);
                int down = here - luma(pixels[(y + 1) * width + x]);
                double squared = across * across + down * down;
                sums[quarter] += squared;
                counts[quarter] += 2;
                sums[4] += squared;
                counts[4] += 2;
            }
        }
        bitmap.recycle();
        double[] detail = new double[5];
        for (int part = 0; part < detail.length; part++) {
            detail[part] = counts[part] == 0 ? 0 : sums[part] / counts[part];
        }
        return detail;
    }

    /** A reduced copy of a picture, turned and flipped the way its Exif says it is shown. */
    private static Bitmap decodeUpright(File file) throws IOException {
        Bitmap reduced = decodeReduced(file);
        int orientation = new ExifInterface(file.getAbsolutePath()).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        Matrix matrix = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                matrix.setScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_ROTATE_180:
                matrix.setRotate(180);
                break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                matrix.setScale(1, -1);
                break;
            case ExifInterface.ORIENTATION_TRANSPOSE:
                matrix.setRotate(90);
                matrix.postScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_ROTATE_90:
                matrix.setRotate(90);
                break;
            case ExifInterface.ORIENTATION_TRANSVERSE:
                matrix.setRotate(-90);
                matrix.postScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_ROTATE_270:
                matrix.setRotate(-90);
                break;
            default:
                return reduced;
        }
        Bitmap upright = Bitmap.createBitmap(
                reduced, 0, 0, reduced.getWidth(), reduced.getHeight(), matrix, true);
        if (upright != reduced) {
            reduced.recycle();
        }
        return upright;
    }

    /** Switches to a lens, and waits for it to settle. */
    private void useLens(CameraView.LensFacing lens) {
        AtomicBoolean switched = new AtomicBoolean();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            switched.set(camera.getLensFacing() != lens);
            camera.setLensFacing(lens);
        });
        if (switched.get()) {
            sleep(SETTLE_MILLIS);
        }
    }

    /** The back lens, and the front one where there is one, to be switched to in turn. */
    private static CameraView.LensFacing[] lenses(CameraView camera) {
        return camera.hasFrontFacingCamera()
                ? new CameraView.LensFacing[] {CameraView.LensFacing.BACK,
                        CameraView.LensFacing.FRONT}
                : new CameraView.LensFacing[] {CameraView.LensFacing.BACK};
    }

    /** Any photo mode the camera offers that {@link #photoModes} tries, or NONE. */
    private int anyPhotoMode(CameraView camera) {
        for (int photoMode : photoModes()) {
            if (camera.isPhotoModeSupported(photoMode)) {
                return photoMode;
            }
        }
        return CameraView.PhotoMode.NONE;
    }

    /**
     * The modes to try: {@link #PHOTO_MODES}, but for background blur where the library would
     * draw it live on an emulator that dies filling the YUV_420_888 frames its segmenter reads.
     * Such an emulator has no blur of its own, so there the blur is always the library's: live on
     * the camera2 and CameraX backends, and on each picture with the old camera API, which draws
     * no frames and so keeps it.
     */
    @NonNull
    private int[] photoModes() {
        if (DeviceState.canFillYuvBuffers() || backend == CameraView.Backend.LEGACY) {
            return PHOTO_MODES;
        }
        int[] photoModes = new int[PHOTO_MODES.length - 1];
        int next = 0;
        for (int photoMode : PHOTO_MODES) {
            if (photoMode != CameraView.PhotoMode.BACKGROUND_BLUR) {
                photoModes[next++] = photoMode;
            }
        }
        return photoModes;
    }

    /** The camera the camera2 backend opens for a lens: the first the platform lists for it. */
    @NonNull
    private static String cameraIdFor(CameraView.LensFacing lens) throws Exception {
        CameraManager manager = cameraManager();
        int facing = lens == CameraView.LensFacing.FRONT
                ? CameraMetadata.LENS_FACING_FRONT : CameraMetadata.LENS_FACING_BACK;
        for (String id : manager.getCameraIdList()) {
            Integer lensFacing = manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING);
            if (lensFacing != null && lensFacing == facing) {
                return id;
            }
        }
        throw new IllegalStateException("no camera faces " + lens);
    }

    /**
     * What the platform says a camera offers: its extensions that can carry a preview and a
     * still, and NONE.
     */
    private static Set<String> platformOffers(String cameraId) throws Exception {
        Set<String> offered = new TreeSet<>();
        offered.add(name(CameraView.PhotoMode.NONE));
        if (Build.VERSION.SDK_INT < 31) {
            return offered;
        }
        CameraExtensionCharacteristics extensions =
                cameraManager().getCameraExtensionCharacteristics(cameraId);
        for (int extension : extensions.getSupportedExtensions()) {
            Integer photoMode = photoModeFor(extension);
            boolean preview = !extensions.getExtensionSupportedSizes(
                    extension, SurfaceTexture.class).isEmpty();
            boolean still = !extensions.getExtensionSupportedSizes(
                    extension, ImageFormat.JPEG).isEmpty()
                    || !extensions.getExtensionSupportedSizes(
                            extension, ImageFormat.YUV_420_888).isEmpty();
            if (photoMode != null && preview && still) {
                offered.add(name(photoMode));
            }
        }
        return offered;
    }

    /** Logs everything the platform says about a camera's extensions, for the record. */
    private static void logWhatThePlatformSays(String cameraId) throws Exception {
        CameraCharacteristics characteristics =
                cameraManager().getCameraCharacteristics(cameraId);
        if (Build.VERSION.SDK_INT >= 30) {
            Log.i(TAG, "camera " + cameraId + " zoom " + characteristics.get(
                    CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE));
        }
        if (Build.VERSION.SDK_INT < 31) {
            return;
        }
        CameraExtensionCharacteristics extensions =
                cameraManager().getCameraExtensionCharacteristics(cameraId);
        for (int extension : extensions.getSupportedExtensions()) {
            StringBuilder line = new StringBuilder("camera ").append(cameraId)
                    .append(" extension ").append(extension)
                    .append(" preview ").append(extensions.getExtensionSupportedSizes(
                            extension, SurfaceTexture.class))
                    .append(" jpeg ").append(extensions.getExtensionSupportedSizes(
                            extension, ImageFormat.JPEG))
                    .append(" yuv ").append(extensions.getExtensionSupportedSizes(
                            extension, ImageFormat.YUV_420_888));
            if (Build.VERSION.SDK_INT >= 33) {
                line.append(" requests ")
                        .append(extensions.getAvailableCaptureRequestKeys(extension));
            }
            if (Build.VERSION.SDK_INT >= 35) {
                line.append(" zoom ").append(extensions.get(
                        extension, CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE));
            }
            Log.i(TAG, line.toString());
        }
    }

    /** The photo mode an extension number stands for, or null for one without a mode. */
    @Nullable
    private static Integer photoModeFor(int extension) {
        switch (extension) {
            case CameraExtensionCharacteristics.EXTENSION_AUTOMATIC:
                return CameraView.PhotoMode.AUTO;
            case CameraExtensionCharacteristics.EXTENSION_BOKEH:
                return CameraView.PhotoMode.BACKGROUND_BLUR;
            case CameraExtensionCharacteristics.EXTENSION_HDR:
                return CameraView.PhotoMode.HDR;
            case CameraExtensionCharacteristics.EXTENSION_NIGHT:
                return CameraView.PhotoMode.NIGHT;
            case 1 /* EXTENSION_FACE_RETOUCH, and EXTENSION_BEAUTY before it */:
                return CameraView.PhotoMode.FACE_RETOUCH;
            default:
                return null;
        }
    }

    /** A photo mode's name, for the log and the pictures' file names. */
    private static String name(int photoMode) {
        switch (photoMode) {
            case CameraView.PhotoMode.NONE:
                return "NONE";
            case CameraView.PhotoMode.BACKGROUND_BLUR:
                return "BACKGROUND_BLUR";
            case CameraView.PhotoMode.HDR:
                return "HDR";
            case CameraView.PhotoMode.NIGHT:
                return "NIGHT";
            case CameraView.PhotoMode.FACE_RETOUCH:
                return "FACE_RETOUCH";
            case CameraView.PhotoMode.AUTO:
                return "AUTO";
            default:
                return "UNKNOWN(" + photoMode + ")";
        }
    }

    private static Set<String> names(List<Integer> photoModes) {
        Set<String> names = new TreeSet<>();
        for (int photoMode : photoModes) {
            names.add(name(photoMode));
        }
        return names;
    }

    private static CameraManager cameraManager() {
        Context context = ApplicationProvider.getApplicationContext();
        return context.getSystemService(CameraManager.class);
    }

    /**
     * Whether night clearly brightened a picture: half the way to the brightness it aims for, or
     * three times as bright, whichever is less, since a scene all but black can only come up so
     * far under its ceiling on gain.
     */
    private static boolean brightened(double before, double after) {
        double target = 0.42 * 255;
        return after > Math.min(before + 0.5 * (target - before), 3 * before);
    }

    /** The brightness below which the darkest tenth of a reduced copy lies, 0 to 255. */
    private static double shadowLuma(File file) {
        Bitmap bitmap = decodeReduced(file);
        int[] pixels = pixels(bitmap);
        bitmap.recycle();
        int[] lumas = new int[pixels.length];
        for (int i = 0; i < pixels.length; i++) {
            lumas[i] = luma(pixels[i]);
        }
        Arrays.sort(lumas);
        return lumas[lumas.length / 10];
    }

    /** The picture's average brightness, 0 to 255, from a reduced copy. */
    private static double meanLuma(File file) {
        Bitmap bitmap = decodeReduced(file);
        long sum = 0;
        int[] pixels = pixels(bitmap);
        for (int pixel : pixels) {
            sum += luma(pixel);
        }
        bitmap.recycle();
        return (double) sum / pixels.length;
    }

    /**
     * The average difference in brightness between neighbouring pixels of a reduced copy, which a
     * blurred background lowers.
     */
    private static double edgeStrength(File file) {
        Bitmap bitmap = decodeReduced(file);
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int[] pixels = pixels(bitmap);
        long sum = 0;
        long count = 0;
        for (int y = 0; y < height - 1; y++) {
            for (int x = 0; x < width - 1; x++) {
                int here = luma(pixels[y * width + x]);
                sum += Math.abs(here - luma(pixels[y * width + x + 1]))
                        + Math.abs(here - luma(pixels[(y + 1) * width + x]));
                count += 2;
            }
        }
        bitmap.recycle();
        return count == 0 ? 0 : (double) sum / count;
    }

    private static Bitmap decodeReduced(File file) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 8;
        Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        assertNotNull("the picture does not decode", bitmap);
        return bitmap;
    }

    private static int[] pixels(Bitmap bitmap) {
        int[] pixels = new int[bitmap.getWidth() * bitmap.getHeight()];
        bitmap.getPixels(pixels, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());
        return pixels;
    }

    private static int luma(int pixel) {
        return (299 * ((pixel >> 16) & 0xff) + 587 * ((pixel >> 8) & 0xff) + 114 * (pixel & 0xff))
                / 1000;
    }

    /**
     * Runs a call to the view on the main thread and waits for it. Called from the test's thread,
     * the view posts its setters there, so what they change isn't seen until they have run.
     */
    private static void onMain(Runnable call) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(call);
    }

    /**
     * Whether pictures are copied where they can be pulled off the device, which the
     * instrumentation argument {@code keepPictures=true} asks for: on an emulator's scene only.
     */
    private static boolean keepsPictures() {
        return "true".equals(InstrumentationRegistry.getArguments().getString("keepPictures"));
    }

    /** Copies a picture where it can be pulled off the device once the run is over. */
    private static File keep(File picture, String name) throws IOException {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = new File(context.getExternalFilesDir(null), "extensions");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("cannot create " + directory);
        }
        File kept = new File(directory, name + ".jpg");
        try (InputStream in = new FileInputStream(picture);
             OutputStream out = new FileOutputStream(kept)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
        return kept;
    }

    /** What a test does with an open camera. */
    private interface CameraAction {
        void run(CameraView camera) throws Exception;
    }

    /** Opens the camera on its back lens, runs the action, and closes the camera again. */
    private void withOpenCamera(CameraAction action) throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            this.scenario = scenario;
            CountDownLatch opened = new CountDownLatch(1);
            AtomicReference<CameraView> held = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                held.set(camera);
                camera.setShutterSoundEnabled(false);
                DeviceState.turnTheFlashOff(camera);
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override public void onCameraClosed() {}
                        });
                if (camera.isOpen()) {
                    opened.countDown();
                } else {
                    camera.open();
                }
            });
            assertTrue("the " + backend + " backend did not open on this device "
                            + DeviceState.whyTheCameraMightNotOpen(),
                    opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            CameraView camera = held.get();
            assertNotNull(camera);
            // Some cameras only say which modes they have once they are up.
            sleep(SETTLE_MILLIS);
            try {
                useLens(CameraView.LensFacing.BACK);
                action.run(camera);
            } finally {
                scenario.onActivity(activity -> {
                    CameraView view = activity.getCameraView();
                    view.setPhotoMode(CameraView.PhotoMode.NONE);
                    view.close();
                });
                this.scenario = null;
            }
        }
    }

    private File temporaryFile(String extension) throws Exception {
        File file = File.createTempFile("extension", extension,
                ApplicationProvider.getApplicationContext().getCacheDir());
        pictures.add(file);
        return file;
    }

    /** A folder for a burst's pictures, which the burst refused here leaves empty. */
    private File temporaryFolder() throws Exception {
        File folder = new File(ApplicationProvider.getApplicationContext().getCacheDir(),
                "extension-burst");
        if (!folder.isDirectory() && !folder.mkdirs()) {
            throw new IOException("cannot create " + folder);
        }
        pictures.add(folder);
        return folder;
    }

    private static void sleep(long millis) {
        SystemClock.sleep(millis);
    }
}
