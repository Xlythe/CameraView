package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;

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
import java.io.IOException;
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Manual focus and focus peaking on the real pipeline: a picture is focused at the distance asked
 * for, as its Exif says, and peaking marks the edges the preview shows, where it shows them, on
 * every backend. A camera that can't be focused by hand says so.
 *
 * <p>Pass {@code -e keepScreenshots true} to keep what the view showed with peaking off and on.</p>
 */
@RunWith(Parameterized.class)
public final class ManualFocusDeviceTest {
    private static final String TAG = "ManualFocusDevice";

    private static final long TIMEOUT_SECONDS = 30;

    /** How long a change is given to reach the frames shown. */
    private static final long SETTLE_MILLIS = 2_000;

    /** How much screenshots are scaled down to compare them, which also forgives a pixel or two. */
    private static final int SCALE = 2;

    /**
     * How much brightness has to change near a mark for it to count as on an edge: a step of 50,
     * the one FocusPeaking marks at (its Sobel threshold of 200 on 0 to 255), on a screenshot
     * scaled to about the width it samples at.
     */
    private static final int EDGE = 50;

    /** How far from a mark, in scaled pixels, an edge may be. */
    private static final int REACH = 5;

    /** How long a scene is watched to tell whether it is still. */
    private static final long MOTION_MILLIS = 300;

    /** The most of a scene, as a fraction, that may change meanwhile for it to count as still. */
    private static final double STILL = 0.01;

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

    public ManualFocusDeviceTest(CameraView.Backend backend) {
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

    /**
     * Peaking marks pixels in its colour where the preview has sharp edges, and in a still scene
     * most of its marks lie on an edge of the preview as it is shown with them, so they land where
     * the preview draws it. A scene that moves, as the emulator's own camera shakes its scene,
     * moves on before the marks follow, so there only the marks are checked.
     */
    @Test
    public void peakingMarksTheEdgesThePreviewShows() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            int color = accent(scenario);
            Bitmap shownWithout = ShownFrames.onScreen(camera);
            keep(shownWithout, "peaking-off");
            Bitmap without = scaled(shownWithout);
            onMain(() -> camera.setFocusPeakingEnabled(true));
            Thread.sleep(SETTLE_MILLIS);
            Bitmap before = scaled(ShownFrames.onScreen(camera));
            Thread.sleep(MOTION_MILLIS);
            Bitmap shownWith = ShownFrames.onScreen(camera);
            keep(shownWith, "peaking-on");
            Bitmap with = scaled(shownWith);
            onMain(() -> camera.setFocusPeakingEnabled(false));
            scenario.onActivity(activity -> activity.getCameraView().close());

            int width = with.getWidth();
            int height = with.getHeight();
            boolean[] marks = new boolean[width * height];
            int marked = 0;
            int alreadyThatColour = 0;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    if (near(without.getPixel(x, y), color)) {
                        alreadyThatColour++;
                    } else if (near(with.getPixel(x, y), color)) {
                        marks[y * width + x] = true;
                        marked++;
                    }
                }
            }
            double moved = moved(before, with, marks);
            // Marks are judged against the scene they are drawn over and, where it hasn't moved
            // since, against the scene before peaking was on: inside a thick cluster every
            // neighbour is a mark, which hides the edge under it in the first.
            Bitmap plain = moved(without, with, marks) < STILL ? without : null;
            int onAnEdge = onAnEdge(with, plain, marks);
            int onAnEdgeUnderMarks = onAnEdge(with, null, marks);
            int pixels = width * height;
            Log.i(TAG, String.format(Locale.US, "%s: %d of %d pixels marked, %d on an edge (%d"
                            + " judged under the marks alone); %d already the colour %08x;"
                            + " %.1f%% of the scene moved", backend, marked, pixels, onAnEdge,
                    onAnEdgeUnderMarks, alreadyThatColour, color, 100 * moved));
            Assume.assumeTrue(backend + " shows a scene with no edges",
                    marked > 0 || edges(without) > pixels / 1000);
            assertTrue(backend + " marked " + marked + " pixels", marked >= pixels / 1000);
            if (moved < STILL) {
                assertTrue(String.format(Locale.US, "%s marked %d pixels but only %d on an edge",
                        backend, marked, onAnEdge), onAnEdge * 10 >= marked * 7);
            }
        }
    }

    /** A picture is focused at the distance asked for, as its Exif subject distance says. */
    @Test
    public void aPictureIsFocusedWhereTold() throws Exception {
        File file = File.createTempFile("manual-focus", ".jpg",
                ApplicationProvider.getApplicationContext().getCacheDir());
        CountDownLatch captured = new CountDownLatch(1);
        AtomicReference<File> saved = new AtomicReference<>();
        AtomicInteger focuses = new AtomicInteger();
        float diopters;
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            if (!onMain(camera::isManualFocusSupported)) {
                assertEquals(0f, onMain(camera::getMinimumFocusDistance), 0f);
                Assume.assumeTrue(backend + " can't be focused by hand", false);
            }
            Log.i(TAG, backend + ": closest focus " + onMain(camera::getMinimumFocusDistance)
                    + " D, calibrated " + onMain(camera::isFocusDistanceCalibrated));
            Assume.assumeTrue(backend + "'s distances are only ordered, so Exif has none",
                    onMain(camera::isFocusDistanceCalibrated));
            diopters = Math.min(2f, onMain(camera::getMinimumFocusDistance));
            onMain(() -> {
                camera.setFocusDistance(diopters);
                camera.setShutterSoundEnabled(false);
                camera.setFocusListener(new CameraView.FocusListener() {
                    @Override
                    public void onFocusRequested(@NonNull android.graphics.RectF area) {
                        focuses.incrementAndGet();
                    }

                    @Override
                    public void onFocusCompleted(@NonNull android.graphics.RectF area,
                            boolean locked) {}
                });
                camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File picture) {
                        saved.set(picture);
                        captured.countDown();
                    }

                    @Override public void onFailure() {
                        captured.countDown();
                    }
                });
            });
            Thread.sleep(SETTLE_MILLIS);
            // A tap meters but doesn't refocus.
            onMain(() -> camera.focus(new android.graphics.Rect(-100, -100, 100, 100),
                    new android.graphics.Rect(-200, -200, 200, 200)));
            Thread.sleep(SETTLE_MILLIS);
            onMain(() -> camera.takePicture(file));
            assertTrue(backend + " never reported the picture",
                    captured.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
        String distance;
        try {
            assertNotNull(backend + " failed the picture", saved.get());
            distance = new ExifInterface(saved.get().getAbsolutePath())
                    .getAttribute(ExifInterface.TAG_SUBJECT_DISTANCE);
        } finally {
            if (saved.get() != null && saved.get().exists() && !saved.get().delete()) {
                Log.w(TAG, "Unable to delete " + saved.get());
            }
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Unable to delete " + file);
            }
        }
        Log.i(TAG, String.format(Locale.US, "%s: asked %.2f D, Exif says %s m; %d focus"
                + " reports after the tap", backend, diopters, distance, focuses.get()));
        assertEquals(backend + " reported a focus for a tap while focused by hand", 0,
                focuses.get());
        Assume.assumeFalse(backend + ": this emulator's camera reports no focus distance with"
                + " its pictures", distance == null && DeviceState.isEmulator());
        assertNotNull(backend + "'s picture has no subject distance", distance);
        double metres = rational(distance);
        assertEquals(backend + "'s picture was not focused as asked", 1 / diopters, metres,
                0.05 / diopters);
    }

    /** Opens the camera, and waits for it to say it has. */
    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        AtomicReference<CameraView> held = new AtomicReference<>();
        CountDownLatch opened = new CountDownLatch(1);
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
            DeviceState.turnTheFlashOff(camera);
            camera.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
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
        assertTrue("the camera never opened on " + backend + " "
                        + DeviceState.whyTheCameraMightNotOpen(),
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertNotNull(held.get());
        Thread.sleep(SETTLE_MILLIS);
        return held.get();
    }

    /** The activity theme's accent, which peaking marks edges in by default. */
    private static int accent(@NonNull ActivityScenario<CameraTestActivity> scenario) {
        AtomicInteger color = new AtomicInteger();
        scenario.onActivity(activity -> {
            TypedArray array = activity.obtainStyledAttributes(
                    new int[] {android.R.attr.colorAccent});
            try {
                color.set(array.getColor(0, 0xFFFF4081));
            } finally {
                array.recycle();
            }
        });
        return color.get();
    }

    @NonNull
    private static Bitmap scaled(@NonNull Bitmap shown) {
        return Bitmap.createScaledBitmap(shown, shown.getWidth() / SCALE,
                shown.getHeight() / SCALE, true);
    }

    /** An Exif rational, such as 1/2, or a plain number. */
    private static double rational(@NonNull String value) {
        int slash = value.indexOf('/');
        if (slash < 0) {
            return Double.parseDouble(value);
        }
        return Double.parseDouble(value.substring(0, slash))
                / Double.parseDouble(value.substring(slash + 1));
    }

    /**
     * The fraction of pixels, leaving out the marks, whose colour changed by more than a little
     * between two shots.
     */
    private static double moved(@NonNull Bitmap before, @NonNull Bitmap after,
            @NonNull boolean[] marks) {
        int width = after.getWidth();
        int changed = 0;
        int compared = 0;
        for (int y = 0; y < after.getHeight(); y++) {
            for (int x = 0; x < width; x++) {
                if (marks[y * width + x]) {
                    continue;
                }
                int a = before.getPixel(x, y);
                int b = after.getPixel(x, y);
                int difference = Math.abs(Color.red(a) - Color.red(b))
                        + Math.abs(Color.green(a) - Color.green(b))
                        + Math.abs(Color.blue(a) - Color.blue(b));
                compared++;
                if (difference > 60) {
                    changed++;
                }
            }
        }
        return compared == 0 ? 0 : (double) changed / compared;
    }

    /**
     * How many marks lie on an edge of the picture they are drawn over: somewhere within a few
     * pixels, its brightness, leaving out the marks themselves, changes sharply, or the plain
     * picture's does there. A soft preview's edges spread over several pixels, so a few pixels is
     * the reach.
     *
     * @param plain the same scene with no marks drawn, or null to judge by the marked one alone
     */
    private static int onAnEdge(@NonNull Bitmap picture, @Nullable Bitmap plain,
            @NonNull boolean[] marks) {
        int width = picture.getWidth();
        int height = picture.getHeight();
        int[] luma = luma(picture);
        int[] plainLuma = plain == null ? null : luma(plain);
        int count = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (!marks[y * width + x]) {
                    continue;
                }
                int lowest = 255;
                int highest = 0;
                for (int ny = Math.max(0, y - REACH); ny <= Math.min(height - 1, y + REACH); ny++) {
                    for (int nx = Math.max(0, x - REACH); nx <= Math.min(width - 1, x + REACH);
                            nx++) {
                        if (!marks[ny * width + nx]) {
                            lowest = Math.min(lowest, luma[ny * width + nx]);
                            highest = Math.max(highest, luma[ny * width + nx]);
                        }
                    }
                }
                if (highest - lowest >= EDGE
                        || (plainLuma != null && edgeNear(plainLuma, width, height, x, y))) {
                    count++;
                }
            }
        }
        return count;
    }

    /** Whether a picture's brightness changes sharply within reach of a pixel. */
    private static boolean edgeNear(@NonNull int[] luma, int width, int height, int x, int y) {
        int lowest = 255;
        int highest = 0;
        for (int ny = Math.max(0, y - REACH); ny <= Math.min(height - 1, y + REACH); ny++) {
            for (int nx = Math.max(0, x - REACH); nx <= Math.min(width - 1, x + REACH); nx++) {
                lowest = Math.min(lowest, luma[ny * width + nx]);
                highest = Math.max(highest, luma[ny * width + nx]);
            }
        }
        return highest - lowest >= EDGE;
    }

    /** How many pixels of a picture lie on a sharp edge. */
    private static int edges(@NonNull Bitmap picture) {
        int width = picture.getWidth();
        int[] luma = luma(picture);
        int count = 0;
        for (int y = 1; y < picture.getHeight() - 1; y++) {
            for (int x = 1; x < width - 1; x++) {
                int i = y * width + x;
                if (Math.abs(luma[i + 1] - luma[i - 1])
                        + Math.abs(luma[i + width] - luma[i - width]) >= EDGE) {
                    count++;
                }
            }
        }
        return count;
    }

    private static int[] luma(@NonNull Bitmap picture) {
        int width = picture.getWidth();
        int[] luma = new int[width * picture.getHeight()];
        for (int y = 0; y < picture.getHeight(); y++) {
            for (int x = 0; x < width; x++) {
                int pixel = picture.getPixel(x, y);
                luma[y * width + x] = (77 * Color.red(pixel) + 150 * Color.green(pixel)
                        + 29 * Color.blue(pixel)) >> 8;
            }
        }
        return luma;
    }

    /** Whether a pixel is about the colour, after scaling has blended it a little. */
    private static boolean near(int pixel, int color) {
        return Math.abs(Color.red(pixel) - Color.red(color)) < 40
                && Math.abs(Color.green(pixel) - Color.green(color)) < 40
                && Math.abs(Color.blue(pixel) - Color.blue(color)) < 40;
    }

    /**
     * Keeps a screenshot where adb can pull it, for the record, when {@code -e keepScreenshots
     * true} asks. Not keeping it fails nothing.
     */
    private void keep(@NonNull Bitmap frame, @NonNull String name) {
        if (!"true".equals(InstrumentationRegistry.getArguments().getString("keepScreenshots"))) {
            return;
        }
        File directory = new File(ApplicationProvider.getApplicationContext()
                .getExternalFilesDir(null), "manual-focus");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            return;
        }
        try (FileOutputStream out = new FileOutputStream(
                new File(directory, backend + "_" + name + ".png"))) {
            frame.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (IOException error) {
            Log.w(TAG, "Unable to keep " + name, error);
        }
    }
}
