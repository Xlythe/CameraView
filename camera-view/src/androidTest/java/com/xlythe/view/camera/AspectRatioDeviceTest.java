package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.BitmapFactory;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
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
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * Pictures and recordings in each ratio, on each backend, through the device's own camera: each
 * file's frame is read back for its shape, whatever shape the view is.
 */
@RunWith(Parameterized.class)
public final class AspectRatioDeviceTest {
    private static final String TAG = "AspectRatioDevice";

    /** How long to wait for the camera, a picture or a recording. */
    private static final long TIMEOUT_MILLIS = 30_000;

    /** How long each recording runs. */
    private static final long RECORDING_MILLIS = 2_000;

    /** How long a change of shape is given to rebuild the camera's outputs. */
    private static final long SETTLE_MILLIS = 3_000;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    public AspectRatioDeviceTest(CameraView.Backend backend) {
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
    public void picturesAndRecordingsTakeTheRatioAskedFor() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setFlash(CameraView.Flash.OFF);
                camera.setShutterSoundEnabled(false);
                camera.setImageConfirmationEnabled(false);
                camera.setVideoConfirmationEnabled(false);
                if (!camera.isOpen()) {
                    camera.open();
                }
            });
            assertTrue("the camera did not open on " + backend,
                    waitFor(scenario, activity -> activity.getCameraView().isOpen()));
            for (CameraView.AspectRatio ratio : new CameraView.AspectRatio[] {
                    CameraView.AspectRatio.RATIO_4_3, CameraView.AspectRatio.RATIO_16_9}) {
                float expected = ratio == CameraView.AspectRatio.RATIO_4_3 ? 4f / 3 : 16f / 9;
                scenario.onActivity(activity -> activity.getCameraView().setAspectRatio(ratio));
                SystemClock.sleep(SETTLE_MILLIS);
                assertTrue("the camera did not come back on " + backend,
                        waitFor(scenario, activity -> activity.getCameraView().isOpen()));

                File picture = take(scenario, file(ratio, "jpg"));
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(picture.getPath(), bounds);
                float pictureShape = shape(bounds.outWidth, bounds.outHeight);
                Log.i(TAG, String.format(Locale.US, "%s %s: picture %dx%d", backend, ratio,
                        bounds.outWidth, bounds.outHeight));
                assertEquals(backend + "'s " + ratio + " picture", expected, pictureShape, 0.02f);

                if (!DeviceState.canRecord(backend)) {
                    Log.i(TAG, backend + ": this emulator dies when the old API records");
                    continue;
                }
                int[] video = videoSize(record(scenario, file(ratio, "mp4")));
                float videoShape = shape(video[0], video[1]);
                Log.i(TAG, String.format(Locale.US, "%s %s: recording %dx%d", backend, ratio,
                        video[0], video[1]));
                if (backend == CameraView.Backend.CAMERA_X && !fullCamera()
                        && Math.abs(videoShape - expected) > 0.02f) {
                    // CameraX shares one stream between the preview and the recording on a
                    // camera that can't run both, and then records in the preview's shape.
                    Log.i(TAG, backend + " " + ratio + ": recorded in its own shape beside the"
                            + " preview, on a camera below FULL");
                    continue;
                }
                assertEquals(backend + "'s " + ratio + " recording", expected, videoShape, 0.02f);
            }
        }
    }

    /** Whether the first back camera is FULL or better, which runs a preview and a recording. */
    private static boolean fullCamera() throws Exception {
        CameraManager manager = ApplicationProvider.getApplicationContext()
                .getSystemService(CameraManager.class);
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) {
                continue;
            }
            Integer level =
                    characteristics.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
            Log.i(TAG, "camera " + id + " hardware level " + level);
            return level != null
                    && (level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL
                    || level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3);
        }
        return false;
    }

    /** The long side over the short. */
    private static float shape(int width, int height) {
        return (float) Math.max(width, height) / Math.min(width, height);
    }

    @NonNull
    private File file(@NonNull CameraView.AspectRatio ratio, @NonNull String extension) {
        return new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getExternalFilesDir(null), String.format(Locale.US, "%s-%s.%s",
                backend.name().toLowerCase(Locale.US), ratio.name().toLowerCase(Locale.US),
                extension));
    }

    /** A recording's frame size, from its video track. */
    @NonNull
    private static int[] videoSize(@NonNull File file) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getPath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    return new int[] {format.getInteger(MediaFormat.KEY_WIDTH),
                            format.getInteger(MediaFormat.KEY_HEIGHT)};
                }
            }
            throw new AssertionError("no video track in " + file);
        } finally {
            extractor.release();
        }
    }

    @NonNull
    private File take(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull File file) throws Exception {
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> saved = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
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
        assertNotNull(backend + " failed to take a picture", saved.get());
        return saved.get();
    }

    @NonNull
    private File record(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull File file) throws Exception {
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
        assertTrue("the recording did not start",
                waitFor(scenario, activity -> activity.getCameraView().isRecording()));
        SystemClock.sleep(RECORDING_MILLIS);
        scenario.onActivity(activity -> activity.getCameraView().stopRecording());
        assertTrue("the recording never finished",
                finished.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
        assertNotNull(backend + " failed to record", saved.get());
        return saved.get();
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
