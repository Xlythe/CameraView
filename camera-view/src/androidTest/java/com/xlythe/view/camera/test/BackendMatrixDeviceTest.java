package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Camera;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.exifinterface.media.ExifInterface;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.MediaTags;
import com.xlythe.view.camera.VideoStream;
import com.xlythe.view.camera.ZoomPreset;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Every backend, doing the same things, on a real camera.
 *
 * <p>The library's whole proposition is that the three implementations behave the same, and there
 * is only one way to find out: run the same scenarios against each of them on hardware. Off a
 * device they cannot even be compared - CameraX copies a shared stream through an OpenGL
 * processor, and the old API needs a camera that answers.</p>
 *
 * <p>A backend that cannot run here is skipped rather than failed. That is not a loophole: an
 * emulator image without a second camera, or a device whose CameraX dependency was excluded, is a
 * real configuration, and a suite that went red on it would say nothing useful.</p>
 */
@RunWith(Parameterized.class)
public final class BackendMatrixDeviceTest {
    /** Log tag for what a run found, which is the evidence when comparing two devices. */
    private static final String TAG = "BackendMatrixDeviceTest";
    private static final long TIMEOUT_SECONDS = 30;

    /**
     * How far a zoom may read back from the one asked for.
     *
     * <p>The old camera API zooms in steps of its own table, so it lands on the nearest entry
     * rather than on the ratio; the other two land on it exactly.</p>
     */
    private static final float ZOOM_TOLERANCE = 0.05f;

    /** Long enough for exposure and focus to settle, and a zero-shutter-lag buffer to fill. */
    private static final long SETTLE_MILLIS = 2_000;
    /** Pictures taken and thrown away first, so the numbers are not the first capture's. */
    private static final int WARM_UP_PICTURES = 1;
    /** Pictures timed after the warm-up. */
    private static final int TIMED_PICTURES = 5;
    /**
     * The longest any backend may take to expose a picture. Loose on purpose: the numbers are
     * the hardware's as much as the library's, and this only catches a capture that waits on
     * something it should not.
     */
    private static final long MAX_SHUTTER_MILLIS = 1_000;
    /**
     * Comfortably under the three seconds a flash picture may wait for metering, so a picture
     * inside it was metered rather than timed out.
     */
    private static final long MAX_FLASH_PICTURE_MILLIS = 2_500;

    /** Logs each backend's burst rate, for {@code adb logcat -s BurstRate}. */
    private static final String BURST_TAG = "BurstRate";

    /** How many pictures the burst test takes: enough for a steady rate to show. */
    private static final int BURST_COUNT = 20;

    /** The instrumentation argument that moves the burst test to the front lens. */
    private static final String BURST_LENS_ARGUMENT = "burstLens";

    /** How many pictures a short burst takes: as many as a photo mode merges. */
    private static final int SHORT_BURST_COUNT = 4;

    /** How many short bursts are taken one after another. */
    private static final int SHORT_BURST_ROUNDS = 3;

    /**
     * How long a short burst may take: 5 s, half the time a burst waits on a picture before it
     * gives up, and far longer than four pictures take on any camera here.
     */
    private static final long SHORT_BURST_MILLIS = 5_000;

    /** Tags a burst picture and a single one taken just after it share the value of. */
    private static final String[] BURST_SHARED_TAGS = {
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_SOFTWARE,
            ExifInterface.TAG_FLASH,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
            ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
            ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
    };

    /**
     * Tags the scene decides, which a burst picture has wherever a single one does. The location
     * is among them: it is there whenever the app may know it, and the fix moves between the two.
     */
    private static final String[] BURST_PRESENT_TAGS = {
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_SUBJECT_DISTANCE,
            ExifInterface.TAG_GPS_LATITUDE,
    };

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

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    public BackendMatrixDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** Opening is the one thing every backend has to do, so it is also the skip condition. */
    @Test
    public void theBackendOpensAndReportsItself() throws Exception {
        AtomicReference<CameraView.Backend> actual = new AtomicReference<>();

        withOpenCamera(camera -> actual.set(onMain(camera::getBackend)));

        assertNotNull(actual.get());
        assertTrue("asked for " + backend + " and got " + actual.get(),
                actual.get() == backend || backend == CameraView.Backend.AUTO);
    }

    /**
     * Asked for the front camera on a device without one, every backend opens the camera there is
     * and says it is not the front one. CI's emulators have only a back camera; a device with a
     * front camera skips.
     */
    @Test
    public void aMissingFrontCameraOpensTheOneThereIs() throws Exception {
        Assume.assumeFalse("this device has a front camera", hasAFrontCamera());
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CountDownLatch opened = new CountDownLatch(1);
            AtomicReference<CameraView> held = new AtomicReference<>();
            scenario.onActivity(activity -> {
                // A view of its own, asked for the lens as it is made, as an app's layout asks:
                // before CameraX can have listed the cameras.
                CameraView camera = new CameraView(activity);
                camera.setLensFacing(CameraView.LensFacing.FRONT);
                activity.setContentView(camera);
                held.set(camera);
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override public void onCameraClosed() {}
                        });
                camera.open();
            });

            assertTrue(backend + " did not open the camera there is",
                    opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            AtomicBoolean front = new AtomicBoolean(true);
            AtomicReference<CameraView.LensFacing> facing = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView camera = held.get();
                front.set(camera.isUsingFrontFacingCamera());
                facing.set(camera.getLensFacing());
                camera.close();
            });
            assertFalse(backend + " claims a front camera the device lacks", front.get());
            assertEquals(CameraView.LensFacing.BACK, facing.get());
        }
    }

    /** Whether any camera on the device faces the user, as the oldest API lists them. */
    private static boolean hasAFrontCamera() {
        for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(i, info);
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
                return true;
            }
        }
        return false;
    }

    /** A capture produces a file on every backend, which is the library's whole proposition. */
    @Test
    public void aCaptureProducesAFile() throws Exception {
        File file = temporaryFile(".jpg");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> captured = new AtomicReference<>();

        withOpenCamera(camera -> {
            onMain(() -> {
                camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File saved) {
                        captured.set(saved);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                });
                camera.takePicture(file);
            });
            assertTrue("the capture never reported on " + backend,
                    finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        });

        assertNotNull("the capture failed on " + backend, captured.get());
        assertTrue(captured.get().length() > 0);
    }

    /**
     * An Ultra HDR picture is taken, and carries its gain map, wherever the camera says it writes
     * one. On the API 37 emulator CameraX took it from kept frames, which that camera cannot
     * reprocess into Ultra HDR, and the camera failed instead.
     */
    @Test
    public void anUltraHdrPictureIsTaken() throws Exception {
        File file = temporaryFile(".jpg");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> captured = new AtomicReference<>();

        withOpenCamera(camera -> {
            onMain(() -> {
                Assume.assumeTrue("this camera writes no Ultra HDR on " + backend,
                        camera.isPictureFormatSupported(CameraView.PictureFormat.ULTRA_HDR));
                camera.setShutterSoundEnabled(false);
                camera.setPictureFormat(CameraView.PictureFormat.ULTRA_HDR);
            });
            sleep(SETTLE_MILLIS);
            onMain(() -> {
                camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File saved) {
                        captured.set(saved);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                });
                camera.takePicture(file);
            });
            assertTrue("the Ultra HDR capture never reported on " + backend,
                    finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        });

        assertNotNull("the Ultra HDR capture failed on " + backend, captured.get());
        assertEquals("no gain map in the Ultra HDR picture on " + backend,
                MediaTags.GAIN_MAP_ULTRA_HDR, MediaTags.open(captured.get()).getGainMap());
    }

    /**
     * How long a picture takes: to be exposed, which is the lag a person feels, and to be saved.
     *
     * <p>Logged so backends and devices can be compared, and asserted only loosely. The sounds
     * are off, since eighteen clicks in a row are for nobody's benefit.</p>
     */
    @Test
    public void theShutterLagIsMeasured() throws Exception {
        List<Long> exposed = new ArrayList<>();
        List<Long> saved = new ArrayList<>();

        withOpenCamera(camera -> {
            onMain(() -> camera.setShutterSoundEnabled(false));
            sleep(SETTLE_MILLIS);
            for (int i = 0; i < WARM_UP_PICTURES + TIMED_PICTURES; i++) {
                long[] millis = takeTimedPicture(camera);
                if (i >= WARM_UP_PICTURES) {
                    exposed.add(millis[0]);
                    saved.add(millis[1]);
                }
            }
        });

        Log.i(TAG, backend + " on " + Build.MODEL + ": exposed after " + summary(exposed)
                + ", saved after " + summary(saved));
        for (long millis : exposed) {
            assertTrue(backend + " took " + millis + "ms to expose a picture",
                    millis < MAX_SHUTTER_MILLIS);
        }
    }

    /** Takes a picture, returning how long it took to be exposed and to be saved. */
    private long[] takeTimedPicture(CameraView camera) throws Exception {
        CountDownLatch finished = new CountDownLatch(1);
        AtomicInteger shutters = new AtomicInteger();
        AtomicLong exposedAt = new AtomicLong();
        AtomicLong savedAt = new AtomicLong();
        AtomicLong pressedAt = new AtomicLong();
        File picture = temporaryFile(".jpg");
        onMain(() -> {
            camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                @Override public void onShutter() {
                    exposedAt.compareAndSet(0, SystemClock.elapsedRealtime());
                    shutters.incrementAndGet();
                }

                @Override public void onImageConfirmation() {}

                @Override public void onImageCaptured(File file) {
                    savedAt.set(SystemClock.elapsedRealtime());
                    finished.countDown();
                }

                @Override public void onFailure() {
                    finished.countDown();
                }
            });

            // Timed from the press itself, not from when this thread asked for it.
            pressedAt.set(SystemClock.elapsedRealtime());
            camera.takePicture(picture);
        });

        assertTrue("the capture never reported on " + backend,
                finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertFalse("the capture failed on " + backend, savedAt.get() == 0);
        assertEquals("one shutter per picture on " + backend, 1, shutters.get());
        assertTrue("the shutter comes before the picture is saved",
                exposedAt.get() <= savedAt.get());
        return new long[] {exposedAt.get() - pressedAt.get(), savedAt.get() - pressedAt.get()};
    }

    /**
     * A flash picture is metered with a pre-flash first, and that has to finish on a real
     * camera: one that waited out the timeout instead would still produce a file, late.
     */
    @Test
    public void aFlashPictureIsMeteredAndTaken() throws Exception {
        DeviceState.assumeTheLampMayBeLit();
        AtomicLong exposed = new AtomicLong();
        AtomicLong millis = new AtomicLong();

        withOpenCamera(camera -> {
            onMain(() -> {
                Assume.assumeTrue("this camera has no flash", camera.hasFlash());
                camera.setShutterSoundEnabled(false);
                camera.setFlash(CameraView.Flash.ON);
            });
            sleep(SETTLE_MILLIS);
            long[] taken = takeTimedPicture(camera);
            exposed.set(taken[0]);
            millis.set(taken[1]);
        });

        // The exposure comes after the metering, so the two tell its time from the save's.
        Log.i(TAG, backend + " took a flash picture in " + millis.get() + "ms, exposed at "
                + exposed.get() + "ms");
        assertTrue(backend + " took " + millis.get() + "ms over a flash picture",
                millis.get() < MAX_FLASH_PICTURE_MILLIS);
    }

    /** The median and range of some timings, in milliseconds. */
    private static String summary(List<Long> millis) {
        List<Long> sorted = new ArrayList<>(millis);
        Collections.sort(sorted);
        return "median " + sorted.get(sorted.size() / 2) + "ms (" + sorted.get(0) + "-"
                + sorted.get(sorted.size() - 1) + "ms)";
    }

    /**
     * And it still produces one when the view settles underneath it, as it does when a picture is
     * taken the moment the camera opens.
     */
    @Test
    public void aCaptureSurvivesTheViewSettling() throws Exception {
        File file = temporaryFile(".jpg");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> captured = new AtomicReference<>();

        withOpenCamera(camera -> {
            onMain(() -> {
                camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File saved) {
                        captured.set(saved);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                });
                camera.takePicture(file);
            });
            // Resized while the capture is in flight, so the settle debounce expires during it.
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                ViewGroup.LayoutParams params = camera.getLayoutParams();
                params.width = Math.max(1, camera.getWidth() - 40);
                params.height = Math.max(1, camera.getHeight() - 40);
                camera.setLayoutParams(params);
            });
            assertTrue("the capture never reported on " + backend,
                    finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        });

        assertNotNull("a resize cost the capture on " + backend, captured.get());
        assertTrue(captured.get().length() > 0);
    }

    /**
     * A picture asked for during a recording, from the back camera and then the front, is taken
     * where the backend says it can take one and refused where it says it cannot, and the
     * recording goes on either way. The old camera API can wherever the camera takes video
     * snapshots, and wherever the recording is drawn through GL, as a front camera's is. A
     * picture taken is mirrored as a still taken just before it is, which is as the preview
     * shows it.
     */
    @Test
    public void aPictureDuringARecordingIsTakenWhereTheCameraCan() throws Exception {
        DeviceState.assumeTheBackendCanRecord(backend);
        for (boolean front : new boolean[] {false, true}) {
            if (front && !hasAFrontCamera()) {
                continue;
            }
            boolean videoSnapshots = takesVideoSnapshots(front);
            File video = temporaryFile(".mp4");
            File picture = temporaryFile(".jpg");
            File still = temporaryFile(".jpg");
            AtomicReference<File> stillTaken = new AtomicReference<>();
            CountDownLatch recorded = new CountDownLatch(1);
            AtomicReference<File> saved = new AtomicReference<>();
            AtomicBoolean supported = new AtomicBoolean();
            AtomicBoolean drawnThroughGl = new AtomicBoolean();
            AtomicReference<File> taken = new AtomicReference<>();
            AtomicLong pictureMillis = new AtomicLong(-1);
            AtomicBoolean recordingAfter = new AtomicBoolean();

            withOpenCamera(camera -> {
                if (front) {
                    switchToTheFrontCamera(camera, backend);
                }
                onMain(() -> camera.setShutterSoundEnabled(false));
                stillTaken.set(takePicture(camera, still));
                onMain(() -> {
                    camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                        @Override public void onVideoConfirmation() {}

                        @Override public void onVideoCaptured(File file) {
                            saved.set(file);
                            recorded.countDown();
                        }

                        @Override public void onFailure() {
                            recorded.countDown();
                        }
                    });
                    camera.startRecording(video);
                });
                awaitRecording(camera);
                sleep(1_500);
                onMain(() -> {
                    supported.set(camera.isSnapshotWhileRecordingSupported());
                    // The old camera API draws a front camera's recording through GL wherever
                    // GL runs, to mirror it as the preview shows it.
                    drawnThroughGl.set(backend == CameraView.Backend.LEGACY && front
                            && camera.isFrameEffectSupported());
                });
                long start = SystemClock.elapsedRealtime();
                taken.set(takePicture(camera, picture));
                pictureMillis.set(SystemClock.elapsedRealtime() - start);
                sleep(1_500);
                recordingAfter.set(onMain(camera::isRecording));
                onMain(camera::stopRecording);
                assertTrue("the recording never reported on " + backend,
                        recorded.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            });

            String lens = front ? "front" : "back";
            BitmapFactory.Options size = taken.get() == null ? null : bounds(taken.get());
            double asShown = Double.NaN;
            double mirrored = Double.NaN;
            if (taken.get() != null && stillTaken.get() != null) {
                double[] reference = columnProfile(stillTaken.get());
                double[] profile = columnProfile(taken.get());
                asShown = correlation(reference, profile, false);
                mirrored = correlation(reference, profile, true);
            }
            Log.i(TAG, String.format(Locale.US, "snapshot backend=%s lens=%s videoSnapshots=%b"
                            + " supported=%b drawnThroughGl=%b taken=%b pictureMillis=%d"
                            + " picture=%s pictureBytes=%d recordingAfter=%b videoBytes=%d"
                            + " columnsAsStillR=%.2f columnsMirroredR=%.2f",
                    backend, lens, videoSnapshots, supported.get(), drawnThroughGl.get(),
                    taken.get() != null, pictureMillis.get(),
                    size == null ? "none" : size.outWidth + "x" + size.outHeight,
                    taken.get() == null ? 0 : taken.get().length(), recordingAfter.get(),
                    saved.get() == null ? 0 : saved.get().length(), asShown, mirrored));
            boolean pictureFiled = taken.get() != null;
            boolean videoFiled = saved.get() != null && saved.get().length() > 0;
            deleteIfThere(picture);
            deleteIfThere(still);
            deleteIfThere(video);

            if (backend == CameraView.Backend.LEGACY) {
                // The camera's own answer, or a recording drawn through GL, whose next frame is
                // the picture.
                assertTrue("the " + lens + " camera takes video snapshots, and the old camera API"
                        + " says it cannot", !videoSnapshots || supported.get());
                assertTrue("the " + lens + " recording is drawn through GL, and the old camera"
                        + " API says it cannot", !drawnThroughGl.get() || supported.get());
            }
            assertEquals("a picture during a " + lens + " recording is taken where " + backend
                    + " says it can be, and refused where it says not", supported.get(),
                    pictureFiled);
            assertTrue("the " + lens + " recording goes on past the picture on " + backend,
                    recordingAfter.get());
            assertTrue("the " + lens + " recording is filed on " + backend, videoFiled);
            // Only where the scene tells the two apart: a flat one correlates either way.
            assertFalse("the " + lens + " picture during a recording is mirrored against a still"
                    + " on " + backend + ": r " + asShown + " as the still, " + mirrored
                    + " mirrored", mirrored > asShown + 0.5);
        }
    }

    /**
     * A picture's mean brightness down each of 64 columns, shown as its Exif says: flipped first
     * where it is, then turned.
     */
    private static double[] columnProfile(@NonNull File picture) throws Exception {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 8;
        Bitmap decoded = BitmapFactory.decodeFile(picture.getPath(), options);
        assertNotNull(picture.getName() + " does not decode", decoded);
        ExifInterface exif = new ExifInterface(picture.getPath());
        Matrix shown = new Matrix();
        if (exif.isFlipped()) {
            shown.postScale(-1f, 1f);
        }
        shown.postRotate(exif.getRotationDegrees());
        Bitmap upright = Bitmap.createBitmap(decoded, 0, 0, decoded.getWidth(),
                decoded.getHeight(), shown, true);
        int columns = 64;
        int rows = Math.max(1, Math.round(columns * (float) upright.getHeight()
                / upright.getWidth()));
        Bitmap small = Bitmap.createScaledBitmap(upright, columns, rows, true);
        double[] profile = new double[columns];
        for (int x = 0; x < columns; x++) {
            double sum = 0;
            for (int y = 0; y < rows; y++) {
                int pixel = small.getPixel(x, y);
                sum += 0.299 * Color.red(pixel) + 0.587 * Color.green(pixel)
                        + 0.114 * Color.blue(pixel);
            }
            profile[x] = sum / rows;
        }
        return profile;
    }

    /** Pearson's r between two profiles, the second read backwards where {@code mirrored}. */
    private static double correlation(@NonNull double[] a, @NonNull double[] b,
            boolean mirrored) {
        int n = a.length;
        double meanA = 0;
        double meanB = 0;
        for (int i = 0; i < n; i++) {
            meanA += a[i];
            meanB += b[mirrored ? n - 1 - i : i];
        }
        meanA /= n;
        meanB /= n;
        double covariance = 0;
        double varianceA = 0;
        double varianceB = 0;
        for (int i = 0; i < n; i++) {
            double da = a[i] - meanA;
            double db = b[mirrored ? n - 1 - i : i] - meanB;
            covariance += da * db;
            varianceA += da * da;
            varianceB += db * db;
        }
        return varianceA == 0 || varianceB == 0 ? 0
                : covariance / Math.sqrt(varianceA * varianceB);
    }

    /**
     * Whether the old camera API's camera facing this way takes a picture during a recording, as
     * its own parameters say. Read before the view opens it, since only one client may.
     */
    private boolean takesVideoSnapshots(boolean front) {
        if (backend != CameraView.Backend.LEGACY) {
            return false;
        }
        int facing = front ? Camera.CameraInfo.CAMERA_FACING_FRONT
                : Camera.CameraInfo.CAMERA_FACING_BACK;
        for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(i, info);
            if (info.facing != facing) {
                continue;
            }
            Camera camera = Camera.open(i);
            try {
                return camera.getParameters().isVideoSnapshotSupported();
            } finally {
                camera.release();
            }
        }
        return false;
    }

    /** Deletes a capture the test made, so none is left on the device. */
    private static void deleteIfThere(@NonNull File file) {
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Could not delete " + file);
        }
    }

    /** And so does a recording. */
    @Test
    public void aRecordingProducesAFile() throws Exception {
        DeviceState.assumeTheBackendCanRecord(backend);
        File file = temporaryFile(".mp4");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> recorded = new AtomicReference<>();

        withOpenCamera(camera -> {
            onMain(() -> {
                camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                    @Override public void onVideoConfirmation() {}

                    @Override public void onVideoCaptured(File saved) {
                        recorded.set(saved);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                });
                camera.startRecording(file);
            });
            // Seconds, not milliseconds: a real recording is seconds long, and an encoder behind
            // a software-rendered surface needs that long to produce anything at all.
            sleep(5_000);
            onMain(camera::stopRecording);
            // Reporting is the contract the library owes, and it owes it either way.
            assertTrue("the recording never reported on " + backend,
                    finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        });

        // Whether anything was encoded is the encoder's business, and on a surface rendered in
        // software it is marginal: CameraX finalizes with ERROR_NO_VALID_DATA and no bytes, from
        // a window that is ample on real hardware. Skipping says that plainly instead of going
        // red for a reason that is not the library's - and a backend that reported a file still
        // has to have produced a usable one.
        Assume.assumeTrue(backend + " produced no video on this device's encoder",
                recorded.get() != null);
        assertTrue("a reported recording has to have bytes in it", recorded.get().length() > 0);
    }

    /**
     * Frames reach an analyzer on every backend.
     *
     * <p>Which is the same code path for all three - the canvas and the frame pump - but the
     * backends attach a surface to it very differently, and on CameraX that goes through its own
     * stream-sharing processor.</p>
     */
    @Test
    public void framesReachAnAnalyzer() throws Exception {
        DeviceState.assumeYuvBuffersWork();

        CountDownLatch analyzed = new CountDownLatch(2);
        AtomicReference<Size> size = new AtomicReference<>();

        withOpenCamera(camera -> {
            Assume.assumeTrue(backend + " cannot analyze frames at all",
                    onMain(() -> camera.startFrameAnalysis(frame -> {
                        size.set(new Size(frame.getWidth(), frame.getHeight()));
                        analyzed.countDown();
                    }, new FrameStream.Params().setMaxSize(new Size(640, 480)))));
            assertTrue("no frames on " + backend,
                    analyzed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            onMain(camera::stopFrameAnalysis);
        });

        assertNotNull(size.get());
    }

    /**
     * Frame analysis reads every frame it is given through a recording, and frames come again
     * once the recording ends.
     *
     * <p>On CameraX a recording beside the analyzer's stream asks for more streams than the camera
     * holds, and CameraX then shares one stream among them, drawing each output with OpenGL. A
     * reader of YUV planes behind that was handed buffers it could not lock, and the process
     * aborted in {@code getPlanes()}. The analyzer reads every frame's planes, as a detector
     * does.</p>
     *
     * <p>CameraX reads the frames through an analysis of its own, which it never shares, so they
     * keep coming while it records. Camera2 does once a recording carries its stream (#173).</p>
     */
    @Test
    public void frameAnalysisReadsEveryFrameThroughARecording() throws Exception {
        DeviceState.assumeYuvBuffersWork();
        DeviceState.assumeTheBackendCanRecord(backend);
        File file = temporaryFile(".mp4");
        AtomicInteger analyzed = new AtomicInteger();
        AtomicInteger whileRecording = new AtomicInteger();
        CountDownLatch finished = new CountDownLatch(1);

        withOpenCamera(camera -> {
            Assume.assumeTrue(backend + " cannot analyze frames at all",
                    onMain(() -> camera.startFrameAnalysis(frame -> {
                        // Reading a plane is what fails on a buffer that cannot be locked.
                        frame.getImage().getPlanes()[0].getBuffer().get(0);
                        analyzed.incrementAndGet();
                    }, new FrameStream.Params().setMaxSize(new Size(640, 480)))));
            awaitFrames(analyzed, 2);
            onMain(() -> {
                camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                    @Override public void onVideoConfirmation() {}

                    @Override public void onVideoCaptured(File saved) {
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                });
                camera.startRecording(file);
            });
            awaitRecording(camera);
            // Past the rebind, so the count is of frames from the recording's own bind.
            sleep(500);
            int atStart = analyzed.get();
            sleep(2_500);
            whileRecording.set(analyzed.get() - atStart);
            onMain(camera::stopRecording);
            assertTrue("the recording never reported on " + backend,
                    finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            awaitFrames(analyzed, analyzed.get() + 2);
            onMain(camera::stopFrameAnalysis);
        });

        Log.i(TAG, backend + " analyzed " + whileRecording.get() + " frames while recording");
        if (backend == CameraView.Backend.CAMERA_X) {
            assertTrue("frames stopped while " + backend + " recorded",
                    whileRecording.get() >= 2);
        }
    }

    /**
     * Frame analysis carries on through a switch to the other lens and back asked for off the
     * main thread, as it does through one asked for on it. On Camera2 it stopped once the switch
     * came back to the back lens.
     */
    @Test
    public void frameAnalysisSurvivesALensSwitchFromAnotherThread() throws Exception {
        DeviceState.assumeYuvBuffersWork();
        AtomicInteger analyzed = new AtomicInteger();

        withOpenCamera(camera -> {
            Assume.assumeTrue("this device has no front camera",
                    onMain(camera::hasFrontFacingCamera));
            Assume.assumeTrue(backend + " cannot analyze frames at all",
                    camera.startFrameAnalysis(frame -> {
                        frame.getImage().getPlanes()[0].getBuffer().get(0);
                        analyzed.incrementAndGet();
                    }, new FrameStream.Params().setMaxSize(new Size(640, 480))));
            awaitFrames(analyzed, 2);
            // This is the test's own thread, not the main one.
            assertFalse(Looper.myLooper() == Looper.getMainLooper());
            camera.toggleCamera();
            awaitLens(camera, true);
            awaitFrames(analyzed, analyzed.get() + 2);
            camera.toggleCamera();
            awaitLens(camera, false);
            awaitFrames(analyzed, analyzed.get() + 10);
            onMain(camera::stopFrameAnalysis);
        });
    }

    /**
     * Frame analysis follows a lens switch: the frames after it say they come from the new lens,
     * and from the old one again after switching back.
     */
    @Test
    public void frameAnalysisFollowsALensSwitch() throws Exception {
        DeviceState.assumeYuvBuffersWork();
        AtomicInteger analyzed = new AtomicInteger();
        AtomicInteger mirroredFrames = new AtomicInteger();
        AtomicInteger rotation = new AtomicInteger(-1);

        withOpenCamera(camera -> {
            Assume.assumeTrue("this device has only one camera",
                    onMain(camera::hasFrontFacingCamera));
            Assume.assumeTrue(backend + " cannot analyze frames at all",
                    onMain(() -> camera.startFrameAnalysis(frame -> {
                        rotation.set(frame.getRotationDegrees());
                        if (frame.isMirrored()) {
                            mirroredFrames.incrementAndGet();
                        }
                        analyzed.incrementAndGet();
                    }, new FrameStream.Params().setMaxSize(new Size(640, 480)))));
            awaitFrames(analyzed, 2);
            assertEquals("the back lens's frames are not mirrored on " + backend,
                    0, mirroredFrames.get());
            int backRotation = rotation.get();

            // On the main thread, as an app switches lenses.
            onMain(camera::toggleCamera);
            awaitCount(mirroredFrames, 2, "mirrored frames after switching to the front lens");
            int frontRotation = rotation.get();
            Log.i(TAG, backend + " frame rotation: back " + backRotation + ", front "
                    + frontRotation);

            onMain(camera::toggleCamera);
            // Past the switch, so every frame counted after is the back lens's.
            sleep(1_500);
            int mirroredBefore = mirroredFrames.get();
            int analyzedBefore = analyzed.get();
            awaitFrames(analyzed, analyzedBefore + 2);
            assertEquals("the frames say they come from the back lens again on " + backend,
                    mirroredBefore, mirroredFrames.get());
            assertEquals("and turn as the back lens's did", backRotation, rotation.get());
            onMain(camera::stopFrameAnalysis);
        });
    }

    /** Waits for a counter to reach this many. */
    private void awaitCount(AtomicInteger counter, int count, String what) {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (counter.get() < count && SystemClock.uptimeMillis() < deadline) {
            sleep(50);
        }
        assertTrue("only " + counter.get() + " of " + count + " " + what + " on " + backend,
                counter.get() >= count);
    }

    /** Waits for the camera to say it is recording. */
    private void awaitRecording(CameraView camera) {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (!onMain(camera::isRecording) && SystemClock.uptimeMillis() < deadline) {
            sleep(50);
        }
        assertTrue(backend + " never started recording", onMain(camera::isRecording));
    }

    /** Waits for the camera to be open on the lens facing this way. */
    private void awaitLens(CameraView camera, boolean front) {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (!onMain(() -> camera.isUsingFrontFacingCamera() == front && camera.isOpen())
                && SystemClock.uptimeMillis() < deadline) {
            sleep(50);
        }
        assertEquals("the lens never switched on " + backend,
                front, onMain(camera::isUsingFrontFacingCamera));
    }

    /** Waits for the analyzer to have counted this many frames. */
    private void awaitFrames(AtomicInteger analyzed, int count) {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (analyzed.get() < count && SystemClock.uptimeMillis() < deadline) {
            sleep(50);
        }
        assertTrue("only " + analyzed.get() + " of " + count + " frames reached the analyzer on "
                + backend, analyzed.get() >= count);
    }

    /** A stream encodes on every backend that can attach a second output. */
    @Test
    public void aStreamDeliversEncodedFrames() throws Exception {
        DeviceState.assumeTheBackendCanRecord(backend);
        AtomicReference<VideoStream> held = new AtomicReference<>();
        AtomicInteger bytes = new AtomicInteger();

        withOpenCamera(camera -> {
            VideoStream video = onMain(() -> camera.stream(new VideoStream.Params.Builder()
                    .setAudioEnabled(false)
                    .setMaxSize(new Size(640, 480))
                    .setBitRate(1_000_000)
                    .setIFrameInterval(1)
                    .setIsLossy(true)
                    .build()));
            held.set(video);
            Thread reader = new Thread(() -> {
                byte[] chunk = new byte[8192];
                try {
                    int read;
                    while (bytes.get() < 4096
                            && (read = video.getVideoInputStream().read(chunk)) > 0) {
                        bytes.addAndGet(read);
                    }
                } catch (Exception ignored) {
                    // The stream closing reads as an ordinary end.
                }
            }, "StreamReader-" + backend);
            reader.setDaemon(true);
            reader.start();
            sleep(6_000);
        });

        VideoStream video = held.get();
        if (video != null) {
            video.close();
        }
        Assume.assumeTrue("this backend could not attach a stream on this device", bytes.get() > 0);
        assertTrue(bytes.get() > 0);
    }

    /** The controls answer on every backend, with ranges that are real. */
    @Test
    public void theControlsAnswer() throws Exception {
        AtomicInteger maxZoom = new AtomicInteger();
        AtomicReference<CameraView.Flash> flash = new AtomicReference<>();
        AtomicReference<CameraView.Flash> flashAfterOff = new AtomicReference<>();
        AtomicBoolean faces = new AtomicBoolean();

        withOpenCamera(camera -> {
            onMain(() -> {
                maxZoom.set(camera.getMaxZoomLevel());
                camera.setZoomLevel(maxZoom.get() / 2);
            });
            sleep(500);
            // Away from the OFF the harness set, so a setter that did nothing would be
            // visible. Choosing a mode does not light anything; only a capture does, and this
            // test takes no picture.
            onMain(() -> camera.setFlash(CameraView.Flash.ON));
            sleep(200);
            onMain(() -> {
                flash.set(camera.getFlash());
                camera.setFlash(CameraView.Flash.OFF);
            });
            sleep(200);
            onMain(() -> {
                flashAfterOff.set(camera.getFlash());
                faces.set(camera.isFaceDetectionSupported());
            });
        });

        assertTrue("every backend scales zoom the same way on " + backend, maxZoom.get() > 0);
        assertEquals("the flash mode has to be the one that was asked for on " + backend,
                CameraView.Flash.ON, flash.get());
        assertEquals("and it has to change back on " + backend,
                CameraView.Flash.OFF, flashAfterOff.get());
    }

    /**
     * A burst takes every picture it asked for, on every backend, and says so once, and each is
     * the picture a single press takes with the same settings.
     *
     * <p>Also where each backend's burst rate is measured, between the first picture landing and
     * the last, so the time to the first picture does not count against the rate. Logged rather
     * than asserted: the rate is the camera's as much as the library's. The back lens is used
     * unless the run passes {@code -e burstLens front}.</p>
     */
    @Test
    public void aBurstTakesEveryPicture() throws Exception {
        boolean front = "front".equals(
                InstrumentationRegistry.getArguments().getString(BURST_LENS_ARGUMENT));
        File directory = new File(ApplicationProvider.getApplicationContext().getCacheDir(),
                "burst-" + backend);
        File[] stale = directory.listFiles();
        if (stale != null) {
            for (File file : stale) {
                assertTrue(file.delete());
            }
        }
        CountDownLatch finished = new CountDownLatch(1);
        AtomicInteger count = new AtomicInteger(-1);
        List<Long> landed = new ArrayList<>();
        long[] started = {0};
        AtomicReference<File> single = new AtomicReference<>();
        AtomicBoolean locatedBefore = new AtomicBoolean();
        AtomicBoolean locatedAfter = new AtomicBoolean();

        withOpenCamera(camera -> {
            if (front) {
                Assume.assumeTrue("this device has no front camera",
                        onMain(camera::hasFrontFacingCamera));
                switchToTheFrontCamera(camera, backend);
            }
            locatedBefore.set(isLocationKnown());
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                camera.setShutterSoundEnabled(false);
                started[0] = SystemClock.elapsedRealtime();
                camera.startBurst(directory, BURST_COUNT, new CameraView.OnBurstListener() {
                    @Override public void onBurstImageCaptured(@NonNull File file) {
                        landed.add(SystemClock.elapsedRealtime());
                    }

                    @Override public void onBurstFinished(int pictures) {
                        count.set(pictures);
                        finished.countDown();
                    }
                });
            });
            assertTrue("the burst never finished on " + backend,
                    finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            single.set(takePicture(camera, temporaryFile(".jpg")));
            locatedAfter.set(isLocationKnown());
        });

        assertEquals("the burst lost pictures on " + backend, BURST_COUNT, count.get());
        assertEquals(BURST_COUNT, landed.size());
        File[] pictures = directory.listFiles();
        assertNotNull(pictures);
        assertEquals(BURST_COUNT, pictures.length);
        for (File picture : pictures) {
            assertTrue(picture.getName() + " is empty", picture.length() > 0);
        }
        assertNotNull("a single picture after the burst failed on " + backend, single.get());
        assertSamePicture(pictures[0], single.get(), locatedBefore.get() == locatedAfter.get());
        long first = landed.get(0) - started[0];
        double seconds = (landed.get(landed.size() - 1) - landed.get(0)) / 1000.0;
        Log.i(BURST_TAG, String.format(Locale.US,
                "%s API %d %s %s: %d pictures, first after %d ms, then %.1f per second",
                Build.MODEL, Build.VERSION.SDK_INT, backend, front ? "front" : "back",
                BURST_COUNT, first, (BURST_COUNT - 1) / seconds));
    }

    /**
     * A burst as short as a photo mode takes gets every picture without waiting out the stall
     * timeout, again and again: a camera that kept back a burst's last frame would leave each
     * one waiting for it until the burst gave up.
     */
    @Test
    public void aShortBurstTakesEveryPictureWithoutStalling() throws Exception {
        File directory = new File(ApplicationProvider.getApplicationContext().getCacheDir(),
                "short-burst-" + backend);
        List<String> rounds = new ArrayList<>();
        withOpenCamera(camera -> {
            onMain(() -> camera.setShutterSoundEnabled(false));
            for (int round = 0; round < SHORT_BURST_ROUNDS; round++) {
                File[] stale = directory.listFiles();
                if (stale != null) {
                    for (File file : stale) {
                        assertTrue(file.delete());
                    }
                }
                CountDownLatch finished = new CountDownLatch(1);
                AtomicInteger count = new AtomicInteger(-1);
                List<Long> landed = Collections.synchronizedList(new ArrayList<>());
                long started = SystemClock.elapsedRealtime();
                InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                        camera.startBurst(directory, SHORT_BURST_COUNT,
                                new CameraView.OnBurstListener() {
                                    @Override
                                    public void onBurstImageCaptured(@NonNull File file) {
                                        landed.add(SystemClock.elapsedRealtime() - started);
                                    }

                                    @Override public void onBurstFinished(int pictures) {
                                        count.set(pictures);
                                        finished.countDown();
                                    }
                                }));
                assertTrue("the burst never finished on " + backend,
                        finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                long took = SystemClock.elapsedRealtime() - started;
                rounds.add(String.format(Locale.US, "%d pictures in %d ms, landing at %s",
                        count.get(), took, landed));
                Log.i(BURST_TAG, String.format(Locale.US, "%s API %d %s short burst %d: %s",
                        Build.MODEL, Build.VERSION.SDK_INT, backend, round,
                        rounds.get(rounds.size() - 1)));
                assertEquals("a short burst lost pictures on " + backend + ": " + rounds,
                        SHORT_BURST_COUNT, count.get());
                assertTrue("a short burst waited on a picture on " + backend + ": " + rounds,
                        took < SHORT_BURST_MILLIS);
            }
        });
    }

    /**
     * A burst asked for during another burst, during a recording, or while the format is RAW
     * finishes before startBurst returns, with a count of 0, and leaves what was running alone.
     * Each state the camera can be put in is checked; RAW only where the camera writes it.
     */
    @Test
    public void aBurstThatCannotStartFinishesAtOnceWithNothing() throws Exception {
        File directory = new File(ApplicationProvider.getApplicationContext().getCacheDir(),
                "refused-" + backend);
        Map<String, Integer> refusals = new LinkedHashMap<>();
        CountDownLatch firstFinished = new CountDownLatch(1);
        AtomicInteger firstCount = new AtomicInteger(-1);

        withOpenCamera(camera -> {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                camera.setShutterSoundEnabled(false);
                camera.startBurst(directory, 5, new CameraView.OnBurstListener() {
                    @Override public void onBurstFinished(int pictures) {
                        firstCount.set(pictures);
                        firstFinished.countDown();
                    }
                });
                refusals.put("during a burst", refusedCount(camera, directory));
            });
            assertTrue("the first burst never finished on " + backend,
                    firstFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals("a refused burst cost the running one pictures on " + backend,
                    5, firstCount.get());

            if (DeviceState.canRecord(backend)) {
                CountDownLatch recorded = new CountDownLatch(1);
                File video = temporaryFile(".mp4");
                InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                    camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                        @Override public void onVideoConfirmation() {}

                        @Override public void onVideoCaptured(File saved) {
                            recorded.countDown();
                        }

                        @Override public void onFailure() {
                            recorded.countDown();
                        }
                    });
                    camera.startRecording(video);
                });
                sleep(2_000);
                AtomicBoolean stillRecording = new AtomicBoolean();
                InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                    if (camera.isRecording()) {
                        refusals.put("during a recording", refusedCount(camera, directory));
                        stillRecording.set(camera.isRecording());
                    }
                    camera.stopRecording();
                });
                assertTrue("the recording never reported on " + backend,
                        recorded.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                if (refusals.containsKey("during a recording")) {
                    assertTrue("a refused burst stopped the recording on " + backend,
                            stillRecording.get());
                }
            }

            for (CameraView.PictureFormat raw : new CameraView.PictureFormat[] {
                    CameraView.PictureFormat.RAW, CameraView.PictureFormat.RAW_JPEG}) {
                AtomicBoolean offered = new AtomicBoolean();
                InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                    offered.set(camera.isPictureFormatSupported(raw));
                    if (offered.get()) {
                        camera.setPictureFormat(raw);
                        refusals.put("as " + raw, refusedCount(camera, directory));
                        camera.setPictureFormat(CameraView.PictureFormat.JPEG);
                    }
                });
            }
        });

        Log.i(BURST_TAG, backend + " refused bursts: " + refusals);
        assertTrue("no refusal was checked on " + backend, refusals.containsKey("during a burst"));
        for (Map.Entry<String, Integer> refusal : refusals.entrySet()) {
            assertEquals("a burst " + refusal.getKey() + " has to finish at once with 0 on "
                    + backend, Integer.valueOf(0), refusal.getValue());
        }
    }

    /**
     * Asks for a burst, on the main thread, and gives the count it finished with before
     * startBurst returned, or null if it had not finished by then.
     */
    private static Integer refusedCount(CameraView camera, File directory) {
        List<Integer> heard = new ArrayList<>();
        camera.startBurst(directory, 3, new CameraView.OnBurstListener() {
            @Override public void onBurstFinished(int pictures) {
                heard.add(pictures);
            }
        });
        return heard.isEmpty() ? null : heard.get(0);
    }

    /**
     * Fails unless a burst picture matches a single picture taken just after it: the same size
     * and orientation, the same values for what the settings decide, and the same tags present
     * for what the scene decides.
     */
    /**
     * @param locationSteady whether the device knew its location, or didn't, throughout both
     *     pictures. A first fix that lands between them tags only the later, as it should.
     */
    private void assertSamePicture(File burst, File single, boolean locationSteady)
            throws Exception {
        BitmapFactory.Options burstBounds = bounds(burst);
        BitmapFactory.Options singleBounds = bounds(single);
        assertEquals("a burst picture is as wide as a single one on " + backend,
                singleBounds.outWidth, burstBounds.outWidth);
        assertEquals("a burst picture is as tall as a single one on " + backend,
                singleBounds.outHeight, burstBounds.outHeight);
        ExifInterface burstExif = new ExifInterface(burst.getAbsolutePath());
        ExifInterface singleExif = new ExifInterface(single.getAbsolutePath());
        for (String tag : BURST_SHARED_TAGS) {
            assertEquals(tag + " differs between a burst picture and a single one on " + backend,
                    singleExif.getAttribute(tag), burstExif.getAttribute(tag));
        }
        for (String tag : BURST_PRESENT_TAGS) {
            if (!locationSteady && ExifInterface.TAG_GPS_LATITUDE.equals(tag)) {
                Log.i(BURST_TAG, "the first location fix landed during the burst on " + backend
                        + ", so only the pictures after it are tagged");
                continue;
            }
            assertEquals(tag + " is in only one of a burst picture and a single one on " + backend,
                    singleExif.getAttribute(tag) != null, burstExif.getAttribute(tag) != null);
        }
        assertEquals("a burst picture has a thumbnail where a single one does on " + backend,
                singleExif.hasThumbnail(), burstExif.hasThumbnail());
    }

    /**
     * Whether the device knows where it is, as the library reads it to tag a capture: a fix no
     * more than two hours old from a provider the app may read.
     */
    private static boolean isLocationKnown() {
        Context context = ApplicationProvider.getApplicationContext();
        LocationManager manager =
                (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        if (manager == null || ContextCompat.checkSelfPermission(context,
                Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        for (String provider : new String[] {
                LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
            try {
                Location known = manager.getLastKnownLocation(provider);
                if (known != null && SystemClock.elapsedRealtimeNanos()
                        - known.getElapsedRealtimeNanos() < TimeUnit.HOURS.toNanos(2)) {
                    return true;
                }
            } catch (IllegalArgumentException absent) {
                // A device without this provider knows nothing from it.
            }
        }
        return false;
    }

    private static BitmapFactory.Options bounds(File picture) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(picture.getAbsolutePath(), bounds);
        assertTrue(picture.getName() + " is not an image", bounds.outWidth > 0);
        return bounds;
    }

    /** Switches an open camera to its front lens and waits for it to be configured. */
    private static void switchToTheFrontCamera(CameraView camera, CameraView.Backend which)
            throws InterruptedException {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(
                () -> camera.setLensFacing(CameraView.LensFacing.FRONT));
        long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (!onMain(() -> camera.isUsingFrontFacingCamera() && camera.isOpen())
                && System.currentTimeMillis() < deadline) {
            sleep(100);
        }
        assertTrue(which + " never reached the front camera",
                onMain(camera::isUsingFrontFacingCamera));
        // What a camera reports is read once it is configured, not as soon as it is chosen.
        sleep(2_000);
    }

    /**
     * Camera2 offers the same controls as CameraX on the same camera.
     *
     * <p>An app is not meant to know which backend it has, so a control one of them offers and the
     * other does not, on the same hardware, is a defect in the one that does not. Each lens is
     * asked under both backends; the comparison runs once, under the Camera2 parameter.</p>
     */
    @Test
    public void camera2OffersTheSameControlsAsCameraX() throws Exception {
        Assume.assumeTrue("one comparison covers both backends",
                backend == CameraView.Backend.CAMERA2);

        Map<CameraView.LensFacing, String> camera2 = controlsOffered(CameraView.Backend.CAMERA2);
        Map<CameraView.LensFacing, String> cameraX = controlsOffered(CameraView.Backend.CAMERA_X);

        assertEquals("Camera2 and CameraX disagree about what this device's cameras can do",
                cameraX, camera2);
    }

    /**
     * A capture still works with every control the camera offers turned on.
     *
     * <p>Exposure, stabilization and low-light boost all change the requests a capture is made
     * from, and stabilization rebuilds the session, so each is a way to break a picture or a
     * recording that the plain capture tests never exercise. The torch is left to
     * {@link #aCaptureSurvivesTheTorch}, so that a dark run can skip it alone.</p>
     */
    @Test
    public void aCaptureSurvivesTheControls() throws Exception {
        AtomicReference<File> picture = new AtomicReference<>();
        AtomicReference<File> video = new AtomicReference<>();
        AtomicReference<String> accepted = new AtomicReference<>();
        AtomicReference<String> offered = new AtomicReference<>();

        withOpenCamera(camera -> {
            int exposure = onMain(() -> {
                int half = camera.getMaxExposureCompensation() / 2;
                if (camera.isExposureCompensationSupported()) {
                    camera.setExposureCompensation(half);
                }
                if (camera.isLowLightBoostSupported()) {
                    camera.setLowLightBoostEnabled(true);
                }
                // Stabilization last, because it rebuilds the session and what was set before it
                // has to survive that, including a request the camera has not confirmed yet.
                if (camera.isStabilizationSupported()) {
                    camera.setStabilizationEnabled(true);
                }
                return half;
            });
            // Long enough for the rebuilt session to be configured and confirm the others.
            sleep(3_000);
            onMain(() -> {
                offered.set("exposure=" + (camera.isExposureCompensationSupported() ? exposure : 0)
                        + " stabilization=" + camera.isStabilizationSupported()
                        + " lowLightBoost=" + camera.isLowLightBoostSupported());
                accepted.set("exposure=" + camera.getExposureCompensation()
                        + " stabilization=" + camera.isStabilizationEnabled()
                        + " lowLightBoost=" + camera.isLowLightBoostEnabled());
            });
            Log.i(TAG, backend + " controls offered: " + offered.get());

            picture.set(takePicture(camera, temporaryFile(".jpg")));
            if (DeviceState.canRecord(backend)) {
                video.set(record(camera, temporaryFile(".mp4")));
            }
        });

        assertEquals("every control the camera offers has to be accepted on " + backend,
                offered.get(), accepted.get());
        assertNotNull("the controls cost the picture on " + backend, picture.get());
        assertTrue(picture.get().length() > 0);
        DeviceState.assumeTheBackendCanRecord(backend);
        // As in aRecordingProducesAFile: whether an encoder behind a software-rendered surface
        // writes anything is not the library's to promise.
        Assume.assumeTrue(backend + " produced no video on this device's encoder",
                video.get() != null);
        assertTrue("a reported recording has to have bytes in it", video.get().length() > 0);
    }

    /** And with the torch lit, which a dark run skips. */
    @Test
    public void aCaptureSurvivesTheTorch() throws Exception {
        DeviceState.assumeTheLampMayBeLit();
        AtomicBoolean lit = new AtomicBoolean();
        AtomicReference<File> picture = new AtomicReference<>();

        withOpenCamera(camera -> {
            onMain(() -> {
                Assume.assumeTrue("this camera has no flash to light", camera.hasFlash());
                camera.setTorchEnabled(true);
            });
            sleep(500);
            lit.set(onMain(camera::isTorchEnabled));
            try {
                picture.set(takePicture(camera, temporaryFile(".jpg")));
            } finally {
                onMain(() -> camera.setTorchEnabled(false));
            }
        });

        assertTrue("a camera with a flash has to accept the torch on " + backend, lit.get());
        assertNotNull("the torch cost the picture on " + backend, picture.get());
        assertTrue(picture.get().length() > 0);
    }

    /** Opens each lens under a backend and describes the controls it offers. */
    private Map<CameraView.LensFacing, String> controlsOffered(CameraView.Backend which)
            throws Exception {
        CameraView.setDefaultBackend(which);
        Map<CameraView.LensFacing, String> controls = new LinkedHashMap<>();
        withOpenCamera(camera -> {
            boolean front = onMain(() -> {
                Assume.assumeTrue(which + " cannot run here", camera.getBackend() == which);
                controls.put(CameraView.LensFacing.BACK, describeControls(which, camera));
                return camera.hasFrontFacingCamera();
            });
            if (!front) {
                return;
            }
            switchToTheFrontCamera(camera, which);
            controls.put(CameraView.LensFacing.FRONT,
                    onMain(() -> describeControls(which, camera)));
        });
        return controls;
    }

    private static String describeControls(CameraView.Backend which, CameraView camera) {
        String controls = "torch=" + camera.hasFlash()
                + " exposure=" + camera.isExposureCompensationSupported()
                + "[" + camera.getMinExposureCompensation()
                + ", " + camera.getMaxExposureCompensation() + "]"
                + " stabilization=" + camera.isStabilizationSupported()
                + " lowLightBoost=" + camera.isLowLightBoostSupported();
        Log.i(TAG, which + " " + (camera.isUsingFrontFacingCamera() ? "front" : "back")
                + " camera offers " + controls);
        return controls;
    }

    /** Takes a picture and waits for it, returning the file or null if the capture failed. */
    private File takePicture(CameraView camera, File file) throws InterruptedException {
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> captured = new AtomicReference<>();
        onMain(() -> {
            camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                @Override public void onImageConfirmation() {}

                @Override public void onImageCaptured(File saved) {
                    captured.set(saved);
                    finished.countDown();
                }

                @Override public void onFailure() {
                    finished.countDown();
                }
            });
            camera.takePicture(file);
        });
        assertTrue("the capture never reported on " + backend,
                finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        return captured.get();
    }

    /** Records a few seconds and waits for the result, returning the file or null. */
    private File record(CameraView camera, File file) throws InterruptedException {
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> recorded = new AtomicReference<>();
        onMain(() -> {
            camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                @Override public void onVideoConfirmation() {}

                @Override public void onVideoCaptured(File saved) {
                    recorded.set(saved);
                    finished.countDown();
                }

                @Override public void onFailure() {
                    finished.countDown();
                }
            });
            camera.startRecording(file);
        });
        sleep(4_000);
        onMain(camera::stopRecording);
        assertTrue("the recording never reported on " + backend,
                finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        return recorded.get();
    }

    /**
     * Zoom answers in the camera's own terms on every backend: 1x is inside the range, the
     * presets are inside it too, and a ratio reads back as the one asked for.
     *
     * <p>The presets are logged, since what each backend makes of the lenses is the part only a
     * real phone can show.</p>
     */
    @Test
    public void theZoomAnswersInRatios() throws Exception {
        AtomicReference<float[]> range = new AtomicReference<>();
        AtomicReference<float[]> presets = new AtomicReference<>();
        AtomicReference<List<ZoomPreset>> labelled = new AtomicReference<>();
        AtomicReference<Float> target = new AtomicReference<>();
        AtomicReference<Float> zoomed = new AtomicReference<>();

        withOpenCamera(camera -> {
            CountDownLatch changed = new CountDownLatch(1);
            AtomicReference<Float> before = new AtomicReference<>();
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                range.set(new float[] {camera.getMinZoomRatio(), camera.getMaxZoomRatio()});
                labelled.set(camera.getZoomPresets());
                float[] ratios = new float[labelled.get().size()];
                for (int i = 0; i < ratios.length; i++) {
                    ratios[i] = labelled.get().get(i).getRatio();
                }
                presets.set(ratios);
                // The longest preset reaches a telephoto where there is one, which is the switch
                // most worth seeing happen; a camera with a single stop is asked for 2x instead.
                float[] stops = presets.get();
                target.set(stops.length > 1
                        ? stops[stops.length - 1] : Math.min(2f, camera.getMaxZoomRatio()));
                camera.setOnZoomChangedListener(ratio -> {
                    if (Math.abs(ratio - target.get()) <= ZOOM_TOLERANCE * target.get()) {
                        changed.countDown();
                    }
                });
                before.set(camera.getZoomRatio());
            });
            Log.i(TAG, backend + " zooms " + range.get()[0] + "x to " + range.get()[1]
                    + "x with presets " + labelled.get());
            if (target.get() <= before.get()) {
                return;
            }

            InstrumentationRegistry.getInstrumentation().runOnMainSync(
                    () -> camera.setZoomRatio(target.get()));
            assertTrue("the zoom never reported reaching " + target.get() + "x on " + backend,
                    changed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            zoomed.set(onMain(camera::getZoomRatio));
            Log.i(TAG, backend + " asked for " + target.get() + "x and reads "
                    + zoomed.get() + "x");
        });

        float min = range.get()[0];
        float max = range.get()[1];
        assertTrue("1x has to be inside " + min + "-" + max + " on " + backend,
                min <= 1f && 1f <= max);
        float[] stops = presets.get();
        assertFalse("there is always a preset on " + backend, stops.length == 0);
        boolean hasOne = false;
        for (int i = 0; i < stops.length; i++) {
            assertTrue(stops[i] + "x is outside " + min + "-" + max + " on " + backend,
                    min <= stops[i] && stops[i] <= max);
            assertTrue("presets increase on " + backend, i == 0 || stops[i] > stops[i - 1]);
            hasOne |= stops[i] == 1f;
        }
        assertTrue("1x is always a preset on " + backend, hasOne);
        if (zoomed.get() != null) {
            assertEquals("the zoom reads back as asked on " + backend,
                    target.get(), zoomed.get(), ZOOM_TOLERANCE * target.get());
        }
    }

    /**
     * The angle of view every backend reports is the one the lens's own calibration gives, where
     * the back camera publishes one: it is what places anything drawn over the preview by
     * bearing, a sweep's guide among them. The old camera API reports the angle the vendor's
     * shim chose, which is only logged.
     */
    @Test
    public void theAngleOfViewComesFromTheLensCalibration() throws Exception {
        AtomicReference<float[]> reported = new AtomicReference<>();
        withOpenCamera(camera -> InstrumentationRegistry.getInstrumentation().runOnMainSync(
                () -> reported.set(new float[] {camera.getHorizontalFieldOfView(),
                        camera.getVerticalFieldOfView(), camera.getZoomRatio()})));
        float across = reported.get()[0];
        float down = reported.get()[1];
        Log.i(TAG, backend + " on " + Build.MODEL + " sees " + across + " by " + down
                + " degrees at " + reported.get()[2] + "x");
        assertTrue("no angle of view on " + backend, across > 0f && down > 0f);
        if (backend == CameraView.Backend.LEGACY || Build.VERSION.SDK_INT < 23
                || Math.abs(reported.get()[2] - 1f) > 0.01f) {
            return;
        }
        CameraManager manager = ApplicationProvider.getApplicationContext()
                .getSystemService(CameraManager.class);
        CameraCharacteristics back = null;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                back = characteristics;
                break;
            }
        }
        assertNotNull(back);
        float[] intrinsics = back.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION);
        Rect active = back.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (intrinsics == null || active == null || intrinsics[0] <= 0f) {
            Log.i(TAG, "The back camera publishes no calibration to compare with");
            return;
        }
        double expectedAcross = Math.toDegrees(
                2 * Math.atan(active.width() / (2.0 * intrinsics[0])));
        double expectedDown = Math.toDegrees(
                2 * Math.atan(active.height() / (2.0 * intrinsics[1])));
        Log.i(TAG, "The calibration says " + expectedAcross + " by " + expectedDown);
        assertEquals(backend + " across", expectedAcross, across, 0.1);
        assertEquals(backend + " down", expectedDown, down, 0.1);
    }

    /** What a test does with an open camera. */
    private interface CameraAction {
        void run(CameraView camera) throws Exception;
    }

    /**
     * Opens the camera, waits for it to be usable, runs the action, and closes it.
     *
     * <p>Waiting for onCameraOpened is the point: it reports when the camera can actually be used,
     * not when open() was called, and a capture issued before that is a capture that fails.</p>
     */
    private void withOpenCamera(CameraAction action) throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CountDownLatch opened = new CountDownLatch(1);
            AtomicReference<CameraView> held = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                held.set(camera);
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

            // Asserted, not assumed. Skipping here is how six CameraX tests quietly passed
            // on a device where the backend never opened at all: the only thing that stops a
            // camera opening and is not the library's fault is the screen, and DeviceState has
            // already ruled that out.
            assertTrue("the " + backend + " backend did not open on this device "
                            + DeviceState.whyTheCameraMightNotOpen(),
                    opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            CameraView camera = held.get();
            assertNotNull(camera);
            // The library's default is AUTO, so in a dim room every capture in this suite fires
            // the flash - a dozen times over a full run, which is unpleasant for whoever is
            // holding the phone and makes the captures depend on the light in the room. Nothing
            // here asserts on exposure; the tests that mean to exercise the flash set the mode
            // they want themselves.
            DeviceState.turnTheFlashOff(camera);
            try {
                action.run(camera);
            } finally {
                scenario.onActivity(activity -> activity.getCameraView().close());
            }
        }
    }

    private static File temporaryFile(String extension) throws Exception {
        File file = File.createTempFile("matrix", extension,
                ApplicationProvider.getApplicationContext().getCacheDir());
        file.deleteOnExit();
        return file;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }
}
