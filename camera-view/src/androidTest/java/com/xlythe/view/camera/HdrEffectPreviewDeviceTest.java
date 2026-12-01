package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.DynamicRangeProfiles;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.Window;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.gl.ColorFilter;
import com.xlythe.view.camera.gl.ColorMatrix;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.test.CameraTestActivity;
import com.xlythe.view.camera.test.DeviceState;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * The preview drawn through the library's colour filter, framing HDR on an HDR display, on
 * Camera2: the camera streams HLG into the effect, which draws it onto an HLG window, and the
 * window shows it in HDR, as it shows the camera's own HDR preview.
 *
 * <p>A screenshot cannot show HDR, so the window is copied in linear extended sRGB (#136's
 * measure) and read in units of SDR's white, which in a window in HDR colour mode the copy puts
 * at one over the display's HDR/SDR ratio. Through an unchanging filter the preview's brightest
 * cell is to be well above the same scene's with SDR asked for, and near the camera's own HDR
 * preview. With SDR asked for, and while the view is faded, the window leaves HDR. Nothing
 * captured is kept: only the numbers are logged.</p>
 *
 * <p>Skipped below Android 14, on a display without HDR, and where no lens lists HLG10 beside an
 * 8-bit stream, which between them cover every emulator.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class HdrEffectPreviewDeviceTest {
    private static final String TAG = "HdrEffectPreview";
    /** How long a bind, a rebind or a fade is given. */
    private static final long TIMEOUT_MILLIS = 15_000;
    /** How long exposure is given to settle after the camera reconfigures. */
    private static final long SETTLE_MILLIS = 2_500;
    /** The grid the copies are compared in, across and down the view. */
    private static final int COLUMNS = 9;
    private static final int ROWS = 16;
    /** How much of the top of the view is left out: the status bar and the title bar over it. */
    private static final float CROP_TOP = 0.12f;
    /**
     * A view whose brightest cell is below this, in linear light with SDR white at 1, is too
     * dark to say anything about HDR: what a camera facing a dark room or a table shows.
     */
    private static final float DARKEST_PEAK = 0.2f;
    /**
     * How much brighter than the same scene with SDR asked for the filtered HDR preview's
     * brightest cell has to be, in linear light. On a Galaxy S25 Ultra it is 1.3 to 1.5 times.
     */
    private static final float BRIGHTER_THAN_SDR = 1.15f;
    /**
     * How far the filtered HDR preview's mean may be from the camera's own, as a ratio either way.
     * On a Galaxy S25 Ultra the filtered one is 0.78 of the camera's own, although the frames it
     * shows read back as exactly the camera's HLG: what the platform shows for the camera's own
     * buffers is brighter than for an HLG window's.
     */
    private static final float NEAR_THE_CAMERAS_OWN = 1.4f;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void useCamera2() {
        Assume.assumeTrue("an HDR preview through an effect is Android 14 and up",
                Build.VERSION.SDK_INT >= 34);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA2);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void aFilteredPreviewIsShownInHdr() throws Exception {
        boolean ran = false;
        AssertionError failed = null;
        for (CameraView.LensFacing lens : CameraView.LensFacing.values()) {
            if (!streamsHlgBesideSdr(lens)) {
                Log.i(TAG, lens + " streams no HLG10 beside an 8-bit stream");
                continue;
            }
            ran = true;
            try {
                isShownInHdr(lens);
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

    private void isShownInHdr(@NonNull CameraView.LensFacing lens) throws Exception {
        String name = lens.name().toLowerCase(Locale.US);
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setLensFacing(lens);
                camera.setFlash(CameraView.Flash.OFF);
                camera.setShutterSoundEnabled(false);
                camera.setDynamicRange(CameraView.DynamicRange.HDR);
                camera.open();
            });
            assertTrue("the camera did not open",
                    waitFor(scenario, activity -> activity.getCameraView().isOpen()));
            AtomicReference<Boolean> hdrDisplay = new AtomicReference<>(false);
            scenario.onActivity(activity -> hdrDisplay.set(
                    activity.getCameraView().getDisplay().isHdr()));
            Assume.assumeTrue("this display shows no HDR", hdrDisplay.get());
            try {
                // The camera's own HDR preview, which the filtered one is held to.
                assertTrue("the camera's own preview did not go HDR",
                        waitFor(scenario, HdrEffectPreviewDeviceTest::showsHdr));
                SystemClock.sleep(SETTLE_MILLIS);
                Copy own = copy(scenario, name + " own-hdr");

                setRenderer(scenario, new ColorFilter(ColorMatrix.identity()));
                AtomicReference<Boolean> supported = new AtomicReference<>(false);
                scenario.onActivity(activity -> supported.set(
                        activity.getCameraView().isHdrPreviewSupported()));
                Assume.assumeTrue("this device shows no HDR preview through an effect",
                        supported.get());
                assertTrue("the filtered preview did not go HDR",
                        waitFor(scenario, HdrEffectPreviewDeviceTest::showsHdr));
                assertTrue("the camera streams no HLG into the effect",
                        waitForHlgIntoTheEffect());
                SystemClock.sleep(SETTLE_MILLIS);
                scenario.onActivity(activity -> assertEquals(ActivityInfo.COLOR_MODE_HDR,
                        activity.getWindow().getColorMode()));
                HdrDeviceEvidence.compositor(TAG, name + " filtered-hdr");
                Copy filtered = copy(scenario, name + " filtered-hdr");
                float stray = filtered.differenceFrom(own);
                Log.i(TAG, String.format(Locale.US, "%s filtered against own: %.3f of the mean",
                        name, stray));

                scenario.onActivity(activity -> activity.getCameraView()
                        .setDynamicRange(CameraView.DynamicRange.SDR));
                assertTrue("the filtered preview stayed HDR with SDR asked for",
                        waitFor(scenario, activity -> !showsHdr(activity)));
                SystemClock.sleep(SETTLE_MILLIS);
                Copy sdr = copy(scenario, name + " filtered-sdr");

                scenario.onActivity(activity -> activity.getCameraView()
                        .setDynamicRange(CameraView.DynamicRange.HDR));
                assertTrue("the filtered preview did not go HDR again",
                        waitFor(scenario, HdrEffectPreviewDeviceTest::showsHdr));
                scenario.onActivity(activity -> activity.getCameraView().setAlpha(0.5f));
                assertTrue("a faded preview stayed in an HDR window",
                        waitFor(scenario, activity -> !showsHdr(activity)
                                && activity.getWindow().getColorMode()
                                        == ActivityInfo.COLOR_MODE_DEFAULT));
                scenario.onActivity(activity -> activity.getCameraView().setAlpha(1f));
                assertTrue("the preview did not go back to HDR once opaque",
                        waitFor(scenario, HdrEffectPreviewDeviceTest::showsHdr));

                float brighter = filtered.peak / Math.max(sdr.peak, 1e-6f);
                float againstOwn = filtered.mean / Math.max(own.mean, 1e-6f);
                Log.i(TAG, String.format(Locale.US, "%s: the filtered HDR preview peaks %.2f"
                        + " times the SDR one, and its mean is %.2f of the camera's own", name,
                        brighter, againstOwn));
                if (own.peak < DARKEST_PEAK) {
                    Log.i(TAG, name + " is too dark to compare");
                    return;
                }
                assertTrue(String.format(Locale.US, "%s: the filtered HDR preview peaks only %.2f"
                        + " times the SDR one", name, brighter), brighter >= BRIGHTER_THAN_SDR);
                assertTrue(String.format(Locale.US, "%s: the filtered HDR preview's mean is %.2f"
                        + " of the camera's own", name, againstOwn),
                        againstOwn <= NEAR_THE_CAMERAS_OWN
                                && againstOwn >= 1 / NEAR_THE_CAMERAS_OWN);
            } finally {
                scenario.onActivity(activity -> {
                    activity.getCameraView().setAlpha(1f);
                    activity.getCameraView().setFrameRenderer(null);
                    activity.getCameraView().close();
                });
            }
        }
    }

    /** One copy of the window, over the camera view. */
    private static final class Copy {
        /** The mean linear light of each cell, its channels averaged, SDR white being 1. */
        final float[] cells;
        /** The brightest channel of any cell. */
        final float peak;
        /** The mean of {@link #cells}. */
        final float mean;

        Copy(@NonNull float[] cells, float peak) {
            this.cells = cells;
            this.peak = peak;
            float sum = 0;
            for (float cell : cells) {
                sum += cell;
            }
            this.mean = sum / cells.length;
        }

        /** The mean absolute difference of a cell from another copy's, over that copy's mean. */
        float differenceFrom(@NonNull Copy other) {
            float sum = 0;
            for (int i = 0; i < cells.length; i++) {
                sum += Math.abs(cells[i] - other.cells[i]);
            }
            return sum / cells.length / Math.max(other.mean, 1e-6f);
        }
    }

    /** Copies the window and reduces the camera view's part of it to its grid, logging it. */
    @NonNull
    private static Copy copy(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull String label) throws Exception {
        AtomicReference<Window> window = new AtomicReference<>();
        Rect view = new Rect();
        int[] size = new int[2];
        AtomicReference<String> display = new AtomicReference<>();
        float[] sdrWhite = new float[1];
        scenario.onActivity(activity -> {
            window.set(activity.getWindow());
            View decor = activity.getWindow().getDecorView();
            size[0] = decor.getWidth();
            size[1] = decor.getHeight();
            CameraView camera = activity.getCameraView();
            int[] location = new int[2];
            camera.getLocationInWindow(location);
            view.set(location[0], location[1], location[0] + camera.getWidth(),
                    location[1] + camera.getHeight());
            float ratio = decor.getDisplay().getHdrSdrRatio();
            boolean hdr = activity.getWindow().getColorMode() == ActivityInfo.COLOR_MODE_HDR;
            // In HDR colour mode the copy puts SDR's white at one over the ratio.
            sdrWhite[0] = hdr ? 1 / Math.max(ratio, 1f) : 1f;
            display.set(String.format(Locale.US, "colour mode %d, hdrSdrRatio %.3f",
                    activity.getWindow().getColorMode(), ratio));
        });
        Bitmap bitmap = HdrDeviceEvidence.readWindow(window.get(), size[0], size[1]);
        try {
            view.top += Math.round(view.height() * CROP_TOP);
            float[] cells = new float[COLUMNS * ROWS];
            float peak = 0;
            int step = HdrDeviceEvidence.SCALE;
            for (int row = 0; row < ROWS; row++) {
                for (int column = 0; column < COLUMNS; column++) {
                    int left = view.left + column * view.width() / COLUMNS;
                    int right = view.left + (column + 1) * view.width() / COLUMNS;
                    int top = view.top + row * view.height() / ROWS;
                    int bottom = view.top + (row + 1) * view.height() / ROWS;
                    float[] sum = new float[3];
                    int count = 0;
                    for (int y = top; y < bottom; y += step) {
                        for (int x = left; x < right; x += step) {
                            float[] rgba = HdrDeviceEvidence.pixel(bitmap, x, y);
                            for (int channel = 0; channel < 3; channel++) {
                                sum[channel] += rgba[channel];
                            }
                            count++;
                        }
                    }
                    float[] mean = new float[3];
                    for (int channel = 0; channel < 3; channel++) {
                        mean[channel] = sum[channel] / Math.max(1, count) / sdrWhite[0];
                        peak = Math.max(peak, mean[channel]);
                    }
                    cells[row * COLUMNS + column] = (mean[0] + mean[1] + mean[2]) / 3;
                }
            }
            Copy copy = new Copy(cells, peak);
            Log.i(TAG, String.format(Locale.US, "%s: in SDR whites, mean %.3f, brightest cell"
                    + " %.3f; %s", label, copy.mean, copy.peak, display.get()));
            return copy;
        } finally {
            bitmap.recycle();
        }
    }

    private static void setRenderer(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @Nullable FrameRenderer renderer) {
        scenario.onActivity(activity -> activity.getCameraView().setFrameRenderer(renderer));
    }

    /** Whether the camera view's window is held in HDR for its preview. */
    private static boolean showsHdr(@NonNull CameraTestActivity activity) {
        return activity.getCameraView().getHdrStreams().isShowing();
    }

    /** Waits for the camera service to show an HLG10 stream into a SurfaceTexture. */
    private static boolean waitForHlgIntoTheEffect() throws Exception {
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS;
        while (SystemClock.uptimeMillis() < deadline) {
            String consumer = null;
            for (String line : HdrDeviceEvidence.shell("dumpsys media.camera").split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("Consumer name:")) {
                    consumer = trimmed;
                } else if (trimmed.startsWith("Dynamic Range Profile: 0x2") && consumer != null
                        && consumer.contains("SurfaceTexture")) {
                    return true;
                }
            }
            SystemClock.sleep(250);
        }
        return false;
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
