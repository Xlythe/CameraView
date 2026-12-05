package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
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

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * HDR through CameraX's effect, on the back camera: with HDR asked for and the library's colour
 * filter drawing, the camera streams HLG10 into the effect and a recording is HEVC Main 10 tagged
 * BT.2020 HLG, as CameraX's own HDR recording is. With HDR off, or a caller's own renderer
 * drawing, the recording through the effect is SDR.
 *
 * <p>Numbers and tags only: each recording is read with MediaExtractor and deleted, and the
 * camera service's streams are logged as text. Skipped below Android 14, where the effect can't
 * draw HLG, and where the back camera has no HDR recording.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class CameraXHdrEffectDeviceTest {
    private static final String TAG = "CameraXHdrEffect";
    /** How long a bind, a rebind or a recording's end is given. */
    private static final long TIMEOUT_MILLIS = 15_000;
    /** How long each recording runs. */
    private static final long RECORDING_MILLIS = 3_000;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void useCameraX() {
        Assume.assumeTrue("HDR through an effect is Android 14 and up",
                Build.VERSION.SDK_INT >= 34);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** A caller's own renderer, which is handed SDR frames as it always has been. */
    private static final class CallersRenderer implements FrameRenderer {
        @Override
        public boolean onDrawFrame(@NonNull com.xlythe.view.camera.gl.GlFrame frame) {
            return false;
        }
    }

    @Test
    public void aFilteredRecordingIsHlgAndTheRestStaySdr() throws Exception {
        File directory = InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getCacheDir();
        File sdrFile = new File(directory, "camerax-filtered-sdr.mp4");
        File hdrFile = new File(directory, "camerax-filtered-hdr.mp4");
        File callersFile = new File(directory, "camerax-callers-renderer-hdr.mp4");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setLensFacing(CameraView.LensFacing.BACK);
                camera.setFlash(CameraView.Flash.OFF);
                camera.setShutterSoundEnabled(false);
                camera.setVideoConfirmationEnabled(false);
                camera.setFrameRenderer(new ColorFilter(ColorMatrix.identity()));
                camera.open();
            });
            assertTrue("the camera did not open",
                    waitFor(scenario, activity -> activity.getCameraView().isOpen()));
            try {
                AtomicReference<String> backend = new AtomicReference<>();
                AtomicReference<Boolean> supported = new AtomicReference<>(false);
                scenario.onActivity(activity -> {
                    backend.set(String.valueOf(activity.getCameraView().getBackend()));
                    supported.set(activity.getCameraView()
                            .isDynamicRangeSupported(CameraView.DynamicRange.HDR));
                });
                Log.i(TAG, "backend " + backend.get() + ", HDR recording supported "
                        + supported.get());
                Assume.assumeTrue("no HDR recording on the back camera", supported.get());

                MediaFormat sdr = videoFormat(record(scenario, sdrFile));
                Log.i(TAG, "filter, HDR off: " + describe(sdr));

                scenario.onActivity(activity -> activity.getCameraView()
                        .setDynamicRange(CameraView.DynamicRange.HDR));
                SystemClock.sleep(3_000);
                AtomicReference<Boolean> hdrPreview = new AtomicReference<>(false);
                scenario.onActivity(activity -> hdrPreview.set(
                        activity.getCameraView().isHdrPreviewSupported()));
                Log.i(TAG, "filter, HDR on: HDR preview supported " + hdrPreview.get());
                HdrDeviceEvidence.cameraStreams(TAG, "filter, HDR on, previewing");
                MediaFormat hdr = videoFormat(record(scenario, hdrFile));
                Log.i(TAG, "filter, HDR on: " + describe(hdr));

                scenario.onActivity(activity -> activity.getCameraView()
                        .setFrameRenderer(new CallersRenderer()));
                SystemClock.sleep(3_000);
                HdrDeviceEvidence.cameraStreams(TAG, "caller's renderer, HDR on, previewing");
                MediaFormat callers = videoFormat(record(scenario, callersFile));
                Log.i(TAG, "caller's renderer, HDR on: " + describe(callers));

                assertTrue("HDR off records SDR through the filter", !isHlg(sdr));
                assertEquals("an HDR recording through the filter is HEVC",
                        MediaFormat.MIMETYPE_VIDEO_HEVC, hdr.getString(MediaFormat.KEY_MIME));
                assertEquals("in BT.2020", Integer.valueOf(MediaFormat.COLOR_STANDARD_BT2020),
                        integer(hdr, MediaFormat.KEY_COLOR_STANDARD));
                assertTrue("with the HLG transfer", isHlg(hdr));
                Integer profile = integer(hdr, MediaFormat.KEY_PROFILE);
                if (profile != null) {
                    assertEquals("Main 10", MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                            (int) profile);
                }
                assertTrue("a caller's renderer records SDR", !isHlg(callers));
            } finally {
                scenario.onActivity(activity -> {
                    activity.getCameraView().setFrameRenderer(null);
                    activity.getCameraView().close();
                });
                // Numbers only: nothing the camera saw is kept.
                for (File file : new File[] {sdrFile, hdrFile, callersFile}) {
                    if (file.exists() && !file.delete()) {
                        Log.w(TAG, "Could not delete " + file);
                    }
                }
            }
        }
    }

    private static boolean isHlg(@NonNull MediaFormat format) {
        Integer transfer = integer(format, MediaFormat.KEY_COLOR_TRANSFER);
        return transfer != null && transfer == MediaFormat.COLOR_TRANSFER_HLG;
    }

    /** Records for a few seconds into a file, and returns it once it is written. */
    @NonNull
    private static File record(@NonNull ActivityScenario<CameraTestActivity> scenario,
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
        assertNotNull("the recording failed", saved.get());
        assertTrue("the recording is empty", saved.get().length() > 0);
        return saved.get();
    }

    /** The format of a file's video track. */
    @NonNull
    private static MediaFormat videoFormat(@NonNull File file) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    return format;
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

    @NonNull
    private static String describe(@NonNull MediaFormat format) {
        return format.getString(MediaFormat.KEY_MIME) + " profile "
                + integer(format, MediaFormat.KEY_PROFILE) + " standard "
                + integer(format, MediaFormat.KEY_COLOR_STANDARD) + " transfer "
                + integer(format, MediaFormat.KEY_COLOR_TRANSFER) + " range "
                + integer(format, MediaFormat.KEY_COLOR_RANGE);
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
