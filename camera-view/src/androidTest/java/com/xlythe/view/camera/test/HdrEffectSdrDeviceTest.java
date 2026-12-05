package com.xlythe.view.camera.test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.DynamicRangeProfiles;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.HdrDeviceEvidence;
import com.xlythe.view.camera.gl.ColorFilter;
import com.xlythe.view.camera.gl.ColorMatrix;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The library's colour filter, which can draw HLG, on a camera that can stream it, with HDR asked
 * for: what is SDR looks as it does with SDR asked for.
 *
 * <p>On a display that shows HDR the camera streams HLG into the effect for the preview, which
 * {@code HdrEffectPreviewDeviceTest} looks at, and the picture beside it is tone-mapped. On one
 * that does not, nothing HDR is drawn, so the camera streams SDR, as it always has, and the
 * preview is SDR too.</p>
 *
 * <p>Each capture is a few looks at the preview and pictures, reduced to the mean colour of each
 * cell of a coarse grid. A scene moves and its exposure drifts between looks, so the looks with
 * HDR asked for are compared with the SDR ones taken either side of them, and the nearest pair
 * is what has to agree: what HDR could change, the stream's profile and how the effect draws, is
 * fixed for a session, so it would set every look apart, not some. The streams are read from the
 * camera service. Nothing captured is kept: only the numbers are logged. Skipped below Android
 * 14, and where no lens lists HLG10 beside an 8-bit stream, which the emulator's back camera
 * does from API 37.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class HdrEffectSdrDeviceTest {
    private static final String TAG = "HdrEffectSdr";
    /** The dynamic range profile the camera service reports for an HLG10 stream. */
    private static final String HLG10 = "0x2";
    /** How long the camera is given to open and to save a picture. */
    private static final long TIMEOUT_MILLIS = 15_000;
    /** The longest exposure is given to settle after the camera reconfigures. */
    private static final long SETTLE_MILLIS = 8_000;
    /**
     * How many looks a capture takes at the preview, and how many pictures, one after the other.
     * The emulator's camera simulates a hand shaking, which jumps its scene by a block at a time
     * and back: two looks at the SDR preview there differ by as much as 7.4, and two SDR pictures
     * by 7.5, against none at all when the scene is where it was. Over a few looks either side,
     * some pair finds it in one place.
     */
    private static final int LOOKS = 3;
    /** The grid the captures are compared in, across and down a portrait frame. */
    private static final int COLUMNS = 12;
    private static final int ROWS = 24;
    /** How much of the top of a capture is left out: the status bar and the title bar. */
    private static final float CROP_TOP = 0.12f;
    /** And of the bottom, where the navigation bar is. */
    private static final float CROP_BOTTOM = 0.05f;
    /**
     * The mean of a scene, out of 255, below which it is too dark to compare: what a camera
     * facing a dark room or a table shows.
     */
    private static final float DARKEST_SCENE = 20f;
    /**
     * How far, on average, a cell of the nearest pair of looks may stray in a channel, out of 255.
     * On a Galaxy S25 Ultra facing a still scene, two SDR captures a few seconds apart differ by
     * up to 2.4, and one with HDR asked for differs from them by 0.6; the nearest of several pairs
     * is no farther apart than any one of them.
     */
    private static final float TOLERANCE = 4f;
    /**
     * And for a picture tone-mapped from HLG. On a Galaxy S25 Ultra, the scene-light tone map
     * the effect uses brings one to between 2.5 and 4.6 of SDR ones in one light, and to 12.5 in
     * a brighter one, where the camera's SDR stream renders the bright areas 15 brighter: a
     * fixed map follows only so far a camera whose SDR rendering adapts to the scene.
     */
    private static final float TONE_MAPPED_TOLERANCE = 15f;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void useCamera2() {
        Assume.assumeTrue("HLG into an effect is Android 14 and up",
                Build.VERSION.SDK_INT >= 34);
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA2);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void aFilterWithHdrAskedForKeepsWhatIsSdr() throws Exception {
        boolean ran = false;
        AssertionError failed = null;
        for (CameraView.LensFacing lens : CameraView.LensFacing.values()) {
            if (!streamsHlgBesideSdr(lens)) {
                Log.i(TAG, lens + " streams no HLG10 beside an 8-bit stream");
                continue;
            }
            ran = true;
            try {
                keepsWhatIsSdr(lens);
            } catch (AssertionError error) {
                // The other lens is still measured, so a run says what each of them does.
                Log.e(TAG, lens + " failed", error);
                if (failed == null) {
                    failed = error;
                }
            }
        }
        Assume.assumeTrue("no camera streams HLG10 beside an 8-bit stream", ran);
        if (failed != null) {
            throw failed;
        }
    }

    private void keepsWhatIsSdr(@NonNull CameraView.LensFacing lens) throws Exception {
        String name = lens.name().toLowerCase(Locale.US);
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            AtomicReference<CameraView> held = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                held.set(camera);
                camera.setLensFacing(lens);
                camera.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
                camera.setShutterSoundEnabled(false);
                camera.setImageConfirmationEnabled(false);
                camera.open();
            });
            CameraView camera = held.get();
            assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                    waitFor(() -> {
                        AtomicReference<Boolean> open = new AtomicReference<>(false);
                        scenario.onActivity(activity ->
                                open.set(activity.getCameraView().isOpen()));
                        return open.get();
                    }));
            DeviceState.turnTheFlashOff(camera);
            AtomicReference<Boolean> hdrDisplay = new AtomicReference<>(false);
            scenario.onActivity(activity -> hdrDisplay.set(
                    activity.getCameraView().getDisplay().isHdr()));
            Log.i(TAG, name + " on a display that shows HDR: " + hdrDisplay.get());
            try {
                settle(camera);
                float[][][] before = capture(camera, name + "-sdr", false);
                float scene = mean(before[0][0]);
                Log.i(TAG, name + " scene brightness " + String.format(Locale.US, "%.1f", scene));

                scenario.onActivity(activity -> activity.getCameraView()
                        .setDynamicRange(CameraView.DynamicRange.HDR));
                settle(camera);
                float[][][] hdr = capture(camera, name + "-hdr", hdrDisplay.get());

                scenario.onActivity(activity -> activity.getCameraView()
                        .setDynamicRange(CameraView.DynamicRange.SDR));
                settle(camera);
                float[][][] after = capture(camera, name + "-sdr-after", false);

                String[] what = {"preview", "picture"};
                // An HDR preview is not SDR, so it is not compared here.
                for (int i = hdrDisplay.get() ? 1 : 0; i < what.length; i++) {
                    Log.i(TAG, name + " " + what[i] + " sdr-sdrAfter "
                            + describe(differences(before[i], after[i])));
                    float[] strays = differences(hdr[i], before[i], after[i]);
                    float[][] nearest = nearestPair(hdr[i], before[i], after[i]);
                    Log.i(TAG, name + " " + what[i] + " sdr-hdr " + describe(strays) + "; "
                            + byBrightness(nearest[0], nearest[1]));
                    float stray = least(strays);
                    float tolerance = hdrDisplay.get() ? TONE_MAPPED_TOLERANCE : TOLERANCE;
                    if (scene >= DARKEST_SCENE) {
                        assertTrue(name + " " + what[i] + " with HDR asked for strays " + stray,
                                stray <= tolerance);
                    }
                }
                if (scene < DARKEST_SCENE) {
                    // Nearly black, where a capture holds the camera's noise and its black level
                    // rather than the scene, so there is nothing to compare.
                    Log.i(TAG, name + " is too dark to compare");
                }
            } finally {
                scenario.onActivity(activity -> {
                    activity.getCameraView().setFrameRenderer(null);
                    activity.getCameraView().close();
                });
            }
        }
    }

    /**
     * Checks the camera streams HLG into the effect only where it was meant to, and reduces
     * {@link #LOOKS} looks at the preview and as many pictures to their grids: the preview's
     * first, the pictures' second.
     *
     * @param hlg whether the camera is to stream HLG, for an HDR preview
     */
    @NonNull
    private static float[][][] capture(@NonNull CameraView camera, @NonNull String name,
            boolean hlg) throws Exception {
        boolean streamsHlg = HdrDeviceEvidence.shell("dumpsys media.camera")
                .contains("Dynamic Range Profile: " + HLG10);
        Log.i(TAG, name + " streams HLG10: " + streamsHlg);
        if (hlg) {
            assertTrue("the camera streams no HLG for an HDR preview", streamsHlg);
        } else {
            assertFalse("the camera streams HLG with nothing HDR to draw", streamsHlg);
        }
        float[][][] looks = new float[2][LOOKS][];
        for (int look = 0; look < LOOKS; look++) {
            Bitmap preview = ShownFrames.onScreen(camera);
            try {
                looks[0][look] = cells(preview);
            } finally {
                preview.recycle();
            }
            Bitmap picture = picture(camera, name + "-" + look);
            try {
                looks[1][look] = cells(picture);
            } finally {
                picture.recycle();
            }
        }
        return looks;
    }

    /**
     * Waits for the preview to stop changing, which after a reconfiguration is the camera's
     * exposure finding the scene again: two looks half a second apart that agree, or as long as
     * {@link #SETTLE_MILLIS} allows.
     */
    private static void settle(@NonNull CameraView camera) {
        long deadline = SystemClock.uptimeMillis() + SETTLE_MILLIS;
        SystemClock.sleep(1_000);
        float last = previewBrightness(camera);
        while (SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(500);
            float now = previewBrightness(camera);
            if (Math.abs(now - last) < 0.5f) {
                return;
            }
            last = now;
        }
        Log.i(TAG, "the preview was still changing when the time to settle ran out");
    }

    /** The mean of the preview as shown, out of 255. */
    private static float previewBrightness(@NonNull CameraView camera) {
        Bitmap shown = ShownFrames.onScreen(camera);
        try {
            return mean(cells(shown));
        } finally {
            shown.recycle();
        }
    }

    /**
     * How a capture differs from another, signed, over the cells whose mean is dark, middling
     * and bright in the other, which says whether a difference is in the shadows.
     */
    @NonNull
    private static String byBrightness(@NonNull float[] reference, @NonNull float[] other) {
        float[] sums = new float[3];
        int[] counts = new int[3];
        for (int cell = 0; cell + 2 < reference.length; cell += 3) {
            float level = (reference[cell] + reference[cell + 1] + reference[cell + 2]) / 3;
            int band = level < 30 ? 0 : level < 90 ? 1 : 2;
            for (int channel = 0; channel < 3; channel++) {
                sums[band] += other[cell + channel] - reference[cell + channel];
            }
            counts[band] += 3;
        }
        return String.format(Locale.US, "below 30: %.1f over %d, 30 to 90: %.1f over %d,"
                + " above: %.1f over %d", sums[0] / Math.max(1, counts[0]), counts[0] / 3,
                sums[1] / Math.max(1, counts[1]), counts[1] / 3,
                sums[2] / Math.max(1, counts[2]), counts[2] / 3);
    }

    /** The mean absolute difference of a channel of a cell, out of 255. */
    private static float difference(@NonNull float[] a, @NonNull float[] b) {
        float sum = 0;
        for (int i = 0; i < a.length; i++) {
            sum += Math.abs(b[i] - a[i]);
        }
        return sum / a.length;
    }

    /** How far each look of one capture strays from each look of the others. */
    @NonNull
    private static float[] differences(@NonNull float[][] looks, @NonNull float[][]... others) {
        int count = 0;
        for (float[][] other : others) {
            count += other.length * looks.length;
        }
        float[] differences = new float[count];
        int i = 0;
        for (float[][] other : others) {
            for (float[] theirs : other) {
                for (float[] ours : looks) {
                    differences[i++] = difference(theirs, ours);
                }
            }
        }
        return differences;
    }

    /** The least of some differences. */
    private static float least(@NonNull float[] differences) {
        float least = Float.MAX_VALUE;
        for (float difference : differences) {
            least = Math.min(least, difference);
        }
        return least;
    }

    /** The least and the most of some differences, for the log. */
    @NonNull
    private static String describe(@NonNull float[] differences) {
        float most = 0;
        for (float difference : differences) {
            most = Math.max(most, difference);
        }
        return String.format(Locale.US, "nearest %.2f, farthest %.2f", least(differences), most);
    }

    /**
     * The nearest pair of a look of the others and a look of one capture: theirs first, then
     * ours.
     */
    @NonNull
    private static float[][] nearestPair(@NonNull float[][] looks, @NonNull float[][]... others) {
        float[][] nearest = {others[0][0], looks[0]};
        float least = Float.MAX_VALUE;
        for (float[][] other : others) {
            for (float[] theirs : other) {
                for (float[] ours : looks) {
                    float difference = difference(theirs, ours);
                    if (difference < least) {
                        least = difference;
                        nearest = new float[][] {theirs, ours};
                    }
                }
            }
        }
        return nearest;
    }

    /** The mean of every channel of every cell. */
    private static float mean(@NonNull float[] cells) {
        float sum = 0;
        for (float cell : cells) {
            sum += cell;
        }
        return sum / cells.length;
    }

    /**
     * The mean red, green and blue of each cell of the grid, row by row from the top, over the
     * part of the frame below the window's bars, which change on their own.
     */
    @NonNull
    private static float[] cells(@NonNull Bitmap bitmap) {
        float[] cells = new float[COLUMNS * ROWS * 3];
        int width = bitmap.getWidth();
        int top = Math.round(bitmap.getHeight() * CROP_TOP);
        int height = Math.round(bitmap.getHeight() * (1 - CROP_BOTTOM)) - top;
        int step = Math.max(1, Math.min(width / COLUMNS, height / ROWS) / 16);
        for (int row = 0; row < ROWS; row++) {
            for (int column = 0; column < COLUMNS; column++) {
                float[] sum = new float[3];
                int count = 0;
                for (int y = row * height / ROWS; y < (row + 1) * height / ROWS; y += step) {
                    for (int x = column * width / COLUMNS; x < (column + 1) * width / COLUMNS;
                            x += step) {
                        int pixel = bitmap.getPixel(x, top + y);
                        sum[0] += Color.red(pixel);
                        sum[1] += Color.green(pixel);
                        sum[2] += Color.blue(pixel);
                        count++;
                    }
                }
                int cell = (row * COLUMNS + column) * 3;
                for (int channel = 0; channel < 3; channel++) {
                    cells[cell + channel] = sum[channel] / Math.max(1, count);
                }
            }
        }
        return cells;
    }

    /** Takes a picture and decodes it at a quarter of its size, deleting the file. */
    @NonNull
    private static Bitmap picture(@NonNull CameraView camera, @NonNull String name)
            throws Exception {
        File file = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getCacheDir(), name + ".jpg");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> saved = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File captured) {
                        saved.set(captured);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                }));
        DeviceState.onMain(() -> camera.takePicture(file));
        assertTrue("the picture never reported",
                finished.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
        assertNotNull("the picture failed", saved.get());
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = 4;
            Bitmap bitmap = BitmapFactory.decodeFile(saved.get().getAbsolutePath(), options);
            assertNotNull(saved.get() + " is not an image", bitmap);
            return bitmap;
        } finally {
            if (!saved.get().delete()) {
                Log.w(TAG, "Unable to delete " + saved.get());
            }
        }
    }

    /** Whether the first camera facing this way lists HLG10 beside an 8-bit stream. */
    private static boolean streamsHlgBesideSdr(@NonNull CameraView.LensFacing lens) {
        if (Build.VERSION.SDK_INT < 33) {
            return false;
        }
        int facing = lens == CameraView.LensFacing.FRONT
                ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        CameraManager manager = (CameraManager) InstrumentationRegistry.getInstrumentation()
                .getTargetContext().getSystemService(Context.CAMERA_SERVICE);
        try {
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
                Integer lensFacing = characteristics.get(CameraCharacteristics.LENS_FACING);
                if (lensFacing != null && lensFacing == facing) {
                    return streamsHlgBesideSdr(characteristics);
                }
            }
        } catch (CameraAccessException error) {
            Log.w(TAG, "Unable to read the cameras", error);
        }
        return false;
    }

    @RequiresApi(33)
    private static boolean streamsHlgBesideSdr(@NonNull CameraCharacteristics characteristics) {
        DynamicRangeProfiles profiles = characteristics.get(
                CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES);
        if (profiles == null
                || !profiles.getSupportedProfiles().contains(DynamicRangeProfiles.HLG10)) {
            return false;
        }
        Set<Long> beside =
                profiles.getProfileCaptureRequestConstraints(DynamicRangeProfiles.HLG10);
        return beside.isEmpty() || beside.contains(DynamicRangeProfiles.STANDARD);
    }

    private interface Condition {
        boolean met() throws Exception;
    }

    private static boolean waitFor(@NonNull Condition condition) throws Exception {
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS;
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition.met()) {
                return true;
            }
            SystemClock.sleep(250);
        }
        return false;
    }
}
