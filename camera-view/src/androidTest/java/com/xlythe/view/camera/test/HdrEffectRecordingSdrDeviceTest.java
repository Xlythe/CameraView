package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.DynamicRangeProfiles;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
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
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A recording through the library's colour filter with HDR asked for, on Camera2, where it
 * cannot be HDR: it is SDR, tagged as an SDR recording through the same filter is, and looks
 * like one.
 *
 * <p>On a display that shows HDR the camera streams HLG into the effect for the preview, and the
 * recording is tone-mapped from it; on one that does not, nothing HDR is drawn and the camera
 * streams SDR. Either way MediaRecorder writes the file as it always has.</p>
 *
 * <p>The recording with HDR asked for is compared with the mean of two SDR ones made either side
 * of it, as the mean colour of each cell of a coarse grid of the frame a second in. A back
 * camera's recordings are kept under the test's external files for ffprobe; any other lens's are
 * measured and deleted, since a front camera sees the room. Skipped below Android 14, and where
 * no lens lists HLG10 beside an 8-bit stream, which is every emulator.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class HdrEffectRecordingSdrDeviceTest {
    private static final String TAG = "HdrEffectRecordingSdr";
    /** The dynamic range profile the camera service reports for an HLG10 stream. */
    private static final String HLG10 = "0x2";
    /** How long the camera is given to open, and a recording to finish. */
    private static final long TIMEOUT_MILLIS = 15_000;
    /** How long exposure is given to settle after the camera reconfigures. */
    private static final long SETTLE_MILLIS = 3_000;
    /** How long each recording runs. */
    private static final long RECORDING_MILLIS = 4_000;
    /**
     * Where in each recording its frame is taken, in microseconds: late enough that the camera's
     * exposure has settled again after the session a recording starts.
     */
    private static final long FRAME_US = 3_000_000;
    /** The grid the frames are compared in. */
    private static final int COLUMNS = 12;
    private static final int ROWS = 24;
    /** The mean of a scene, out of 255, below which it is too dark to compare. */
    private static final float DARKEST_SCENE = 20f;
    /**
     * How far, on average, a cell of the recording with HDR asked for may stray in a channel,
     * out of 255, from the mean of the SDR ones either side. On a Galaxy S25 Ultra it strays 2.5
     * to 3, while the two SDR recordings, a few seconds apart, differ from each other by 17 to 18.
     */
    private static final float TOLERANCE = 9f;
    /**
     * How many times the size of the SDR recordings either side the one with HDR asked for may
     * be. Mostly a dark scene's: there the HLG stream keeps noise the camera's SDR stream smooths
     * away, which the tone map's toe squeezes back to black. On a Galaxy S25 Ultra's back camera
     * in the dark it is 0.85 times with the toe, and was 30 times without it.
     */
    private static final float SIZE_FACTOR = 3f;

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
    public void aFilteredRecordingWithHdrAskedForIsSdr() throws Exception {
        boolean ran = false;
        AssertionError failed = null;
        for (CameraView.LensFacing lens : CameraView.LensFacing.values()) {
            if (!streamsHlgBesideSdr(lens)) {
                Log.i(TAG, lens + " streams no HLG10 beside an 8-bit stream");
                continue;
            }
            ran = true;
            try {
                recordsSdr(lens);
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

    private void recordsSdr(@NonNull CameraView.LensFacing lens) throws Exception {
        String name = lens.name().toLowerCase(Locale.US);
        boolean keep = lens == CameraView.LensFacing.BACK;
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File directory = keep ? context.getExternalFilesDir(null) : context.getCacheDir();
        File[] files = {
                new File(directory, "filtered-sdr-" + name + ".mp4"),
                new File(directory, "filtered-hdr-asked-" + name + ".mp4"),
                new File(directory, "filtered-sdr-after-" + name + ".mp4"),
        };
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setLensFacing(lens);
                camera.setFlash(CameraView.Flash.OFF);
                camera.setShutterSoundEnabled(false);
                camera.setVideoConfirmationEnabled(false);
                camera.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
                camera.open();
            });
            assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                    waitForOpen(scenario));
            AtomicReference<Boolean> recordsHdr = new AtomicReference<>(false);
            scenario.onActivity(activity -> recordsHdr.set(activity.getCameraView()
                    .isDynamicRangeSupported(CameraView.DynamicRange.HDR)));
            // Where a filtered recording can be HDR, asking for HDR makes it so, which
            // HdrEffectRecordingDeviceTest looks at.
            Assume.assumeFalse("this camera records HDR through the filter", recordsHdr.get());
            AtomicReference<Boolean> hdrDisplay = new AtomicReference<>(false);
            scenario.onActivity(activity -> hdrDisplay.set(
                    activity.getCameraView().getDisplay().isHdr()));
            Log.i(TAG, name + " on a display that shows HDR: " + hdrDisplay.get());
            try {
                SystemClock.sleep(SETTLE_MILLIS);
                Recording before = record(scenario, files[0], false);

                scenario.onActivity(activity -> activity.getCameraView()
                        .setDynamicRange(CameraView.DynamicRange.HDR));
                SystemClock.sleep(SETTLE_MILLIS);
                Recording hdr = record(scenario, files[1], hdrDisplay.get());

                scenario.onActivity(activity -> activity.getCameraView()
                        .setDynamicRange(CameraView.DynamicRange.SDR));
                SystemClock.sleep(SETTLE_MILLIS);
                Recording after = record(scenario, files[2], false);

                assertEquals("tagged as the SDR recording is", before.tags, hdr.tags);
                assertFalse("tagged HLG: " + hdr.tags,
                        hdr.tags.contains("transfer " + MediaFormat.COLOR_TRANSFER_HLG));
                float scene = mean(before.cells);
                float noise = difference(before.cells, after.cells);
                float stray = difference(mean(before.cells, after.cells), hdr.cells);
                float sizeFactor =
                        hdr.size / (float) Math.max(1, Math.max(before.size, after.size));
                Log.i(TAG, String.format(Locale.US, "%s sizes: sdr %d, hdr asked %d, sdr after %d;"
                        + " %.2f times", name, before.size, hdr.size, after.size, sizeFactor));
                assertTrue(String.format(Locale.US, "%s: the recording with HDR asked for is %.1f"
                        + " times the size of the SDR ones", name, sizeFactor),
                        sizeFactor <= SIZE_FACTOR);
                Log.i(TAG, String.format(Locale.US, "%s scene %.1f; recording sdr-sdrAfter"
                        + " %.2f, sdr-hdr %.2f (before %.2f, after %.2f)", name, scene, noise,
                        stray, difference(before.cells, hdr.cells),
                        difference(after.cells, hdr.cells)));
                if (scene < DARKEST_SCENE) {
                    Log.i(TAG, name + " is too dark to compare");
                    return;
                }
                assertTrue(String.format(Locale.US, "%s: the recording with HDR asked for strays"
                        + " %.2f", name, stray), stray <= TOLERANCE);
            } finally {
                scenario.onActivity(activity -> {
                    activity.getCameraView().setFrameRenderer(null);
                    activity.getCameraView().close();
                });
                if (!keep) {
                    for (File file : files) {
                        if (file.exists() && !file.delete()) {
                            Log.w(TAG, "Unable to delete " + file);
                        }
                    }
                }
            }
        }
    }

    /** One recording: its video track's tags and the grid of a frame in it. */
    private static final class Recording {
        /** The codec, standard, transfer and range the file's video track says. */
        @NonNull final String tags;
        /** The mean red, green and blue of each cell of a frame a second in. */
        @NonNull final float[] cells;
        /** The file's size in bytes. */
        final long size;

        Recording(@NonNull String tags, @NonNull float[] cells, long size) {
            this.tags = tags;
            this.cells = cells;
            this.size = size;
        }
    }

    /**
     * Records for a few seconds, checking the camera streams HLG while it does only where it was
     * meant to, and reads the file back.
     */
    @NonNull
    private static Recording record(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull File file, boolean hlg) throws Exception {
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> saved = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                @Override public void onVideoConfirmation() {}

                @Override public void onVideoCaptured(File captured) {
                    saved.set(captured);
                    finished.countDown();
                }

                @Override public void onFailure() {
                    finished.countDown();
                }
            });
            camera.startRecording(file);
        });
        SystemClock.sleep(RECORDING_MILLIS);
        boolean streamsHlg = HdrDeviceEvidence.shell("dumpsys media.camera")
                .contains("Dynamic Range Profile: " + HLG10);
        scenario.onActivity(activity -> activity.getCameraView().stopRecording());
        assertTrue("the recording never finished",
                finished.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
        assertNotNull("the recording failed", saved.get());
        String tags = tags(saved.get());
        Log.i(TAG, file.getName() + ": " + tags + "; the camera streamed HLG10: " + streamsHlg);
        assertEquals("the camera streamed HLG while recording " + file.getName(), hlg,
                streamsHlg);
        Bitmap frame = ShownFrames.ofRecording(saved.get(), FRAME_US);
        assertNotNull("no frame could be decoded from " + saved.get(), frame);
        try {
            return new Recording(tags, cells(frame), saved.get().length());
        } finally {
            frame.recycle();
        }
    }

    /** The codec and colour tags of a file's video track. */
    @NonNull
    private static String tags(@NonNull File file) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    return mime + " standard " + integer(format, MediaFormat.KEY_COLOR_STANDARD)
                            + " transfer " + integer(format, MediaFormat.KEY_COLOR_TRANSFER)
                            + " range " + integer(format, MediaFormat.KEY_COLOR_RANGE);
                }
            }
        } finally {
            extractor.release();
        }
        throw new AssertionError(file + " has no video track");
    }

    @Nullable
    private static Integer integer(@NonNull MediaFormat format, @NonNull String key) {
        return format.containsKey(key) ? format.getInteger(key) : null;
    }

    /** The mean red, green and blue of each cell of the grid, row by row from the top. */
    @NonNull
    private static float[] cells(@NonNull Bitmap bitmap) {
        float[] cells = new float[COLUMNS * ROWS * 3];
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int step = Math.max(1, Math.min(width / COLUMNS, height / ROWS) / 16);
        for (int row = 0; row < ROWS; row++) {
            for (int column = 0; column < COLUMNS; column++) {
                float[] sum = new float[3];
                int count = 0;
                for (int y = row * height / ROWS; y < (row + 1) * height / ROWS; y += step) {
                    for (int x = column * width / COLUMNS; x < (column + 1) * width / COLUMNS;
                            x += step) {
                        int pixel = bitmap.getPixel(x, y);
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

    /** The mean absolute difference of a channel of a cell. */
    private static float difference(@NonNull float[] a, @NonNull float[] b) {
        float sum = 0;
        for (int i = 0; i < a.length; i++) {
            sum += Math.abs(b[i] - a[i]);
        }
        return sum / a.length;
    }

    /** Cell by cell, the mean of two grids. */
    @NonNull
    private static float[] mean(@NonNull float[] a, @NonNull float[] b) {
        float[] mean = new float[a.length];
        for (int i = 0; i < a.length; i++) {
            mean[i] = (a[i] + b[i]) / 2;
        }
        return mean;
    }

    /** The mean of every channel of every cell. */
    private static float mean(@NonNull float[] cells) {
        float sum = 0;
        for (float cell : cells) {
            sum += cell;
        }
        return sum / cells.length;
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

    private static boolean waitForOpen(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS;
        while (SystemClock.uptimeMillis() < deadline) {
            AtomicReference<Boolean> open = new AtomicReference<>(false);
            scenario.onActivity(activity -> open.set(activity.getCameraView().isOpen()));
            if (open.get()) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }
}
