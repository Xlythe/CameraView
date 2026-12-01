package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.pm.ActivityInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Log;
import android.view.Display;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.test.CameraTestActivity;
import com.xlythe.view.camera.test.DeviceState;

import org.junit.After;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * HDR framed on an HDR display, on each backend that can stream it: whether the preview really
 * reaches the display as HDR, and whether everything is put back afterwards.
 *
 * <p>The preview stays on the TextureView, which from Android 14 draws a 10-bit stream in its
 * own dataspace. A screenshot cannot show HDR, so this asks the platform instead: the window's
 * colour mode, and how far above SDR white the display is driving, which only rises once HDR is
 * on screen. Both are logged under {@link #TAG} as well as asserted, because that is the
 * evidence a device run leaves behind.</p>
 *
 * <p>Skipped where there is nothing to show: a display without HDR, or a camera without a 10-bit
 * profile. That is every emulator, where it checks instead that the preview reports HDR preview
 * unsupported and stays as it was.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class HdrPreviewDeviceTest {
    private static final String TAG = "HdrPreviewDeviceTest";
    /** How long a bind, a rebind or a rotation is given. */
    private static final long TIMEOUT_MILLIS = 15_000;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @After
    public void restoreTheDefaultBackend() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void cameraXFramesHdrInHdr() throws Exception {
        framesHdrInHdr(CameraView.Backend.CAMERA_X);
    }

    @Test
    public void camera2FramesHdrInHdr() throws Exception {
        framesHdrInHdr(CameraView.Backend.CAMERA2);
    }

    @Test
    public void cameraXFramesUltraHdrInHdr() throws Exception {
        framesUltraHdrInHdr(CameraView.Backend.CAMERA_X);
    }

    @Test
    public void camera2FramesUltraHdrInHdr() throws Exception {
        framesUltraHdrInHdr(CameraView.Backend.CAMERA2);
    }

    private void framesHdrInHdr(CameraView.Backend backend) throws Exception {
        CameraView.setDefaultBackend(backend);
        String name = backend.name().toLowerCase();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            open(scenario);
            assumeHdr(scenario, name, true);

            // SDR first: a window left alone.
            scenario.onActivity(activity -> {
                assertFalse(activity.getCameraView().getHdrStreams().isShowing());
                assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, activity.getWindow().getColorMode());
            });
            Thread.sleep(1_500);
            HdrDeviceEvidence.compositor(TAG, name + "-sdr");
            HdrDeviceEvidence.screenshot(name + "-sdr");

            scenario.onActivity(activity ->
                    activity.getCameraView().setDynamicRange(CameraView.DynamicRange.HDR));
            assertTrue("the preview did not go HDR",
                    waitFor(scenario, activity -> activity.getCameraView().getHdrStreams().isShowing()));
            Thread.sleep(1_500);
            scenario.onActivity(activity -> {
                assertEquals(ActivityInfo.COLOR_MODE_HDR, activity.getWindow().getColorMode());
                assertOnTexture(activity.getCameraView());
                logDisplay(activity, name + "-hdr");
            });
            assertHdrShown(scenario, name + "-hdr");
            HdrDeviceEvidence.cameraStreams(TAG, name + "-hdr");
            HdrDeviceEvidence.screenshot(name + "-hdr");

            // A still, which the HDR preview must not have cost.
            assertTrue("the picture failed beside an HDR preview",
                    takePicture(scenario, "hdr-preview-" + name + ".jpg") != null);
            assertTrue("taking a picture dropped the HDR preview",
                    waitFor(scenario, activity -> activity.getCameraView().getHdrStreams().isShowing()));

            // A recording, which stays framed in HDR throughout and is itself HLG or PQ.
            CountDownLatch recorded = new CountDownLatch(1);
            AtomicReference<File> video = new AtomicReference<>();
            File videoFile = new File(InstrumentationRegistry.getInstrumentation()
                    .getTargetContext().getCacheDir(), "hdr-preview-" + name + ".mp4");
            scenario.onActivity(activity -> {
                activity.getCameraView().setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                    @Override public void onVideoConfirmation() {}
                    @Override public void onVideoCaptured(File file) {
                        video.set(file);
                        recorded.countDown();
                    }
                    @Override public void onFailure() { recorded.countDown(); }
                });
                activity.getCameraView().startRecording(videoFile);
            });
            assertTrue("recording did not start", waitFor(scenario, activity -> activity.getCameraView().isRecording()));
            assertTrue("the preview left HDR while recording", waitFor(scenario,
                    activity -> activity.getCameraView().getHdrStreams().isShowing()));
            Thread.sleep(2_000);
            scenario.onActivity(activity -> {
                assertTrue("the preview left HDR while recording",
                        activity.getCameraView().getHdrStreams().isShowing());
                assertEquals(ActivityInfo.COLOR_MODE_HDR, activity.getWindow().getColorMode());
            });
            assertHdrShown(scenario, name + "-recording");
            HdrDeviceEvidence.cameraStreams(TAG, name + "-recording");
            scenario.onActivity(activity -> activity.getCameraView().stopRecording());
            assertTrue("the recording did not finish", recorded.await(20, TimeUnit.SECONDS));
            assertTrue("no recording was written", video.get() != null && video.get().length() > 0);
            int transfer = colorTransfer(video.get());
            Log.i(TAG, name + " recording colour transfer=" + transfer);
            assertTrue("the recording is not HDR: transfer " + transfer,
                    transfer == MediaFormat.COLOR_TRANSFER_HLG
                            || transfer == MediaFormat.COLOR_TRANSFER_ST2084);
            assertTrue("the preview did not go back to HDR after recording",
                    waitFor(scenario, activity -> activity.getCameraView().getHdrStreams().isShowing()));

            // Faded, as an app may fade the view: an HDR window would blend the fade differently,
            // so the window goes back to its own mode while it lasts, and the camera carries on.
            scenario.onActivity(activity -> activity.getCameraView().setAlpha(0.6f));
            assertTrue("a faded view kept the window in HDR", waitFor(scenario,
                    activity -> !activity.getCameraView().getHdrStreams().isShowing()));
            scenario.onActivity(activity -> {
                assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, activity.getWindow().getColorMode());
                logDisplay(activity, name + "-faded");
                activity.getCameraView().setAlpha(1f);
            });
            assertTrue("the window did not go HDR again once the view was opaque", waitFor(
                    scenario, activity -> activity.getCameraView().getHdrStreams().isShowing()));

            // Turned and mirrored, as an app may animate the view: the TextureView draws it as it
            // always has, and it stays HDR.
            scenario.onActivity(activity -> {
                activity.getCameraView().setRotation(20f);
                activity.getCameraView().setScaleX(-1f);
            });
            Thread.sleep(1_500);
            scenario.onActivity(activity -> {
                assertTrue("a turned view lost its HDR preview",
                        activity.getCameraView().getHdrStreams().isShowing());
                assertOnTexture(activity.getCameraView());
            });
            assertHdrShown(scenario, name + "-hdr-turned");
            HdrDeviceEvidence.screenshot(name + "-hdr-turned");
            scenario.onActivity(activity -> {
                activity.getCameraView().setRotation(0f);
                activity.getCameraView().setScaleX(1f);
            });

            // A preview smaller than the window: the overflow of the centre crop must not show.
            scenario.onActivity(activity -> {
                ViewGroup.LayoutParams params = activity.getCameraView().getLayoutParams();
                params.height = activity.getCameraView().getHeight() / 2;
                activity.getCameraView().setLayoutParams(params);
            });
            Thread.sleep(2_500);
            assertTrue("the resized preview left HDR", waitFor(scenario,
                    activity -> activity.getCameraView().getHdrStreams().isShowing()));
            scenario.onActivity(activity -> assertOnTexture(activity.getCameraView()));
            assertHdrShown(scenario, name + "-hdr-half");
            HdrDeviceEvidence.screenshot(name + "-hdr-half");
            scenario.onActivity(activity -> {
                ViewGroup.LayoutParams params = activity.getCameraView().getLayoutParams();
                params.height = ViewGroup.LayoutParams.MATCH_PARENT;
                activity.getCameraView().setLayoutParams(params);
            });
            Thread.sleep(1_500);

            // Landscape.
            // Turning recreates the activity, whose new CameraView restores HDR from saved state.
            scenario.onActivity(activity ->
                    activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE));
            assertTrue("the activity did not turn", waitFor(scenario, activity ->
                    activity.getCameraView().getWidth() > activity.getCameraView().getHeight()));
            open(scenario);
            assertTrue("the turned preview did not go HDR", waitFor(scenario,
                    activity -> activity.getCameraView().getHdrStreams().isShowing()));
            Thread.sleep(2_000);
            scenario.onActivity(activity -> {
                assertOnTexture(activity.getCameraView());
                logDisplay(activity, name + "-hdr-landscape");
            });
            assertHdrShown(scenario, name + "-hdr-landscape");
            HdrDeviceEvidence.screenshot(name + "-hdr-landscape");
            scenario.onActivity(activity -> activity.getCameraView().setDynamicRange(CameraView.DynamicRange.SDR));
            assertTrue(waitFor(scenario, activity -> !activity.getCameraView().getHdrStreams().isShowing()));
            Thread.sleep(1_500);
            HdrDeviceEvidence.screenshot(name + "-sdr-landscape");
            scenario.onActivity(activity -> {
                activity.getCameraView().setDynamicRange(CameraView.DynamicRange.HDR);
                activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
            });
            assertTrue(waitFor(scenario, activity ->
                    activity.getCameraView().getWidth() < activity.getCameraView().getHeight()));
            open(scenario);
            assertTrue(waitFor(scenario,
                    activity -> activity.getCameraView().getHdrStreams().isShowing()));

            // The front camera, mirrored by the TextureView's transform.
            AtomicBoolean front = new AtomicBoolean();
            scenario.onActivity(activity -> {
                if (activity.getCameraView().hasFrontFacingCamera()) {
                    front.set(true);
                    activity.getCameraView().toggleCamera();
                }
            });
            if (front.get()) {
                Thread.sleep(2_500);
                assertTrue("the front camera did not frame HDR in HDR", waitFor(scenario,
                        activity -> activity.getCameraView().isUsingFrontFacingCamera()
                                && activity.getCameraView().getHdrStreams().isShowing()));
                Thread.sleep(1_500);
                scenario.onActivity(activity -> assertOnTexture(activity.getCameraView()));
                assertHdrShown(scenario, name + "-hdr-front");
                HdrDeviceEvidence.screenshot(name + "-hdr-front");
                scenario.onActivity(activity -> activity.getCameraView().toggleCamera());
                assertTrue(waitFor(scenario, activity -> !activity.getCameraView().isUsingFrontFacingCamera()
                        && activity.getCameraView().getHdrStreams().isShowing()));
            }

            // Back to SDR: the window's own mode.
            scenario.onActivity(activity -> activity.getCameraView().setDynamicRange(CameraView.DynamicRange.SDR));
            assertTrue("the preview did not go back to SDR",
                    waitFor(scenario, activity -> !activity.getCameraView().getHdrStreams().isShowing()));
            scenario.onActivity(activity -> {
                assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, activity.getWindow().getColorMode());
                assertEquals(View.VISIBLE, activity.getCameraView().asTextureView().getVisibility());
            });
            Thread.sleep(1_000);
            scenario.onActivity(activity -> logDisplay(activity, name + "-sdr-again"));

            // And closing while HDR puts the window back too.
            scenario.onActivity(activity -> activity.getCameraView().setDynamicRange(CameraView.DynamicRange.HDR));
            assertTrue(waitFor(scenario, activity -> activity.getCameraView().getHdrStreams().isShowing()));
            scenario.onActivity(activity -> {
                activity.getCameraView().close();
                assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, activity.getWindow().getColorMode());
                assertFalse(activity.getCameraView().getHdrStreams().isShowing());
            });
        }
    }

    private void framesUltraHdrInHdr(CameraView.Backend backend) throws Exception {
        CameraView.setDefaultBackend(backend);
        String name = backend.name().toLowerCase() + "-ultrahdr";
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            open(scenario);
            assumeHdr(scenario, name, false);
            AtomicBoolean ultraHdr = new AtomicBoolean();
            scenario.onActivity(activity -> ultraHdr.set(activity.getCameraView()
                    .isPictureFormatSupported(CameraView.PictureFormat.ULTRA_HDR)));
            Assume.assumeTrue("this camera writes no Ultra HDR", ultraHdr.get());

            Thread.sleep(1_500);
            HdrDeviceEvidence.compositor(TAG, name + "-jpeg");
            HdrDeviceEvidence.screenshot(name + "-jpeg");
            scenario.onActivity(activity ->
                    activity.getCameraView().setPictureFormat(CameraView.PictureFormat.ULTRA_HDR));
            assertTrue("an Ultra HDR picture was not framed in HDR", waitFor(scenario,
                    activity -> activity.getCameraView().getHdrStreams().isShowing()));
            Thread.sleep(1_500);
            scenario.onActivity(activity -> {
                assertEquals(ActivityInfo.COLOR_MODE_HDR, activity.getWindow().getColorMode());
                assertOnTexture(activity.getCameraView());
            });
            assertHdrShown(scenario, name);
            HdrDeviceEvidence.cameraStreams(TAG, name);
            HdrDeviceEvidence.screenshot(name);

            File picture = takePicture(scenario, name + ".jpg");
            assertTrue("no Ultra HDR picture beside an HDR preview", picture != null);
            MediaTags tags = MediaTags.open(picture);
            Log.i(TAG, name + " picture " + picture.length() + " bytes, gain map "
                    + tags.getGainMap());
            assertNotEquals("the picture taken beside the HDR preview has no gain map",
                    MediaTags.GAIN_MAP_NONE, tags.getGainMap());
            assertTrue("taking an Ultra HDR picture dropped the HDR preview", waitFor(scenario,
                    activity -> activity.getCameraView().getHdrStreams().isShowing()));

            scenario.onActivity(activity ->
                    activity.getCameraView().setPictureFormat(CameraView.PictureFormat.JPEG));
            assertTrue("a JPEG kept the HDR preview", waitFor(scenario,
                    activity -> !activity.getCameraView().getHdrStreams().isShowing()));
            scenario.onActivity(activity -> assertEquals(ActivityInfo.COLOR_MODE_DEFAULT,
                    activity.getWindow().getColorMode()));
        }
    }

    /**
     * Skips where nothing can be framed in HDR, after checking the camera says so: a display
     * without HDR, or a camera without a 10-bit stream.
     */
    private static void assumeHdr(ActivityScenario<CameraTestActivity> scenario, String name,
            boolean needsHdrVideo) throws InterruptedException, IOException {
        AtomicBoolean hdrDisplay = new AtomicBoolean();
        AtomicBoolean hdrCamera = new AtomicBoolean();
        AtomicBoolean hdrPreview = new AtomicBoolean();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            Display display = camera.getDisplay();
            hdrDisplay.set(display.isHdr());
            hdrCamera.set(camera.isDynamicRangeSupported(CameraView.DynamicRange.HDR));
            hdrPreview.set(camera.isHdrPreviewSupported());
            Log.i(TAG, name + ": API " + Build.VERSION.SDK_INT + " display isHdr="
                    + display.isHdr() + " hdrTypes="
                    + Arrays.toString(display.getHdrCapabilities().getSupportedHdrTypes())
                    + " hdrSdrRatio=" + (Build.VERSION.SDK_INT >= 34 ? display.getHdrSdrRatio() : -1f)
                    + " cameraHdr=" + hdrCamera.get() + " hdrPreviewSupported=" + hdrPreview.get()
                    + " backend=" + camera.getBackend());
        });
        if (!hdrDisplay.get() || Build.VERSION.SDK_INT < 33) {
            // No camera streams 10-bit before Android 13, and an SDR display shows none of it.
            assertFalse("HDR preview reported supported where it cannot show", hdrPreview.get());
            staysSdr(scenario, name);
        }
        Assume.assumeTrue("this display cannot show HDR", hdrDisplay.get());
        Assume.assumeTrue("no camera streams 10-bit before Android 13",
                Build.VERSION.SDK_INT >= 33);
        Assume.assumeTrue("this camera has no HDR preview", hdrPreview.get());
        if (needsHdrVideo) {
            Assume.assumeTrue("this camera records no HDR", hdrCamera.get());
        }
    }

    /**
     * Where HDR preview is unsupported, asking for HDR framing leaves the preview on the
     * TextureView, the window alone and the camera working.
     */
    private static void staysSdr(ActivityScenario<CameraTestActivity> scenario, String name)
            throws InterruptedException, IOException {
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            if (camera.isDynamicRangeSupported(CameraView.DynamicRange.HDR)) {
                camera.setDynamicRange(CameraView.DynamicRange.HDR);
            }
            if (camera.isPictureFormatSupported(CameraView.PictureFormat.ULTRA_HDR)) {
                camera.setPictureFormat(CameraView.PictureFormat.ULTRA_HDR);
            }
        });
        Thread.sleep(2_000);
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            assertTrue("the camera closed", camera.isOpen());
            assertFalse("the preview went HDR", camera.getHdrStreams().isShowing());
            assertEquals(View.VISIBLE, camera.asTextureView().getVisibility());
            if (Build.VERSION.SDK_INT >= 26) {
                assertEquals(ActivityInfo.COLOR_MODE_DEFAULT, activity.getWindow().getColorMode());
            }
            Log.i(TAG, name + ": HDR preview unsupported; the preview stayed on the TextureView"
                    + " and the camera stayed open");
        });
        assertTrue("no picture with HDR preview unsupported",
                takePicture(scenario, name + "-unsupported.jpg") != null);
        HdrDeviceEvidence.screenshot(name + "-unsupported");
    }

    /** Takes a picture into the cache, returning it, or null if it failed. */
    private static File takePicture(ActivityScenario<CameraTestActivity> scenario, String name)
            throws InterruptedException {
        CountDownLatch pictured = new CountDownLatch(1);
        AtomicReference<File> saved = new AtomicReference<>();
        File picture = new File(InstrumentationRegistry.getInstrumentation()
                .getTargetContext().getCacheDir(), name);
        scenario.onActivity(activity -> {
            activity.getCameraView().setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                @Override public void onImageConfirmation() {}
                @Override public void onImageCaptured(File file) {
                    if (file.length() > 0) saved.set(file);
                    pictured.countDown();
                }
                @Override public void onFailure() { pictured.countDown(); }
            });
            activity.getCameraView().takePicture(picture);
        });
        assertTrue("no picture within 20 seconds", pictured.await(20, TimeUnit.SECONDS));
        return saved.get();
    }

    /**
     * HDR is on screen: the window is in HDR colour mode, and the display is driving above SDR
     * white, which it only does for HDR content. The camera service's account of its streams is
     * logged beside it.
     */
    private static void assertHdrShown(ActivityScenario<CameraTestActivity> scenario,
            String label) throws IOException {
        HdrDeviceEvidence.cameraStreams(TAG, label);
        AtomicReference<Float> ratio = new AtomicReference<>(0f);
        scenario.onActivity(activity -> {
            logDisplay(activity, label);
            assertEquals(ActivityInfo.COLOR_MODE_HDR, activity.getWindow().getColorMode());
            ratio.set(activity.getCameraView().getDisplay().getHdrSdrRatio());
        });
        assertTrue(label + ": the display is not driving above SDR white, at "
                + ratio.get(), ratio.get() > 1.01f);
    }

    /** Opens the current activity's CameraView, dark and without confirmations. */
    private static void open(ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        scenario.onActivity(activity -> {
            CameraView view = activity.getCameraView();
            view.setFlash(CameraView.Flash.OFF);
            view.setShutterSoundEnabled(false);
            view.setImageConfirmationEnabled(false);
            view.setVideoConfirmationEnabled(false);
            view.open();
        });
        assertTrue("the camera did not open",
                waitFor(scenario, activity -> activity.getCameraView().isOpen()));
    }

    /** The HDR preview is drawn on the TextureView, and there is no other surface. */
    private static void assertOnTexture(CameraView camera) {
        assertTrue("the preview is not HDR", camera.getHdrStreams().isShowing());
        assertEquals(View.VISIBLE, camera.asTextureView().getVisibility());
        assertNoSurfaceView(camera);
    }

    private static void assertNoSurfaceView(ViewGroup group) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            assertFalse("a SurfaceView in " + group, child instanceof SurfaceView);
            if (child instanceof ViewGroup) {
                assertNoSurfaceView((ViewGroup) child);
            }
        }
    }

    private static void logDisplay(CameraTestActivity activity, String label) {
        Display display = activity.getCameraView().getDisplay();
        Log.i(TAG, label + ": windowColorMode=" + activity.getWindow().getColorMode()
                + " desiredHdrHeadroom=" + (Build.VERSION.SDK_INT >= 35
                        ? activity.getWindow().getDesiredHdrHeadroom() : -1f)
                + " hdrSdrRatio=" + display.getHdrSdrRatio()
                + " highestHdrSdrRatio=" + (Build.VERSION.SDK_INT >= 35
                        ? display.getHighestHdrSdrRatio() : -1f));
    }

    private static int colorTransfer(File video) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(video.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    Log.i(TAG, "recording format " + format);
                    return format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)
                            ? format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) : -1;
                }
            }
            return -1;
        } finally {
            extractor.release();
        }
    }

    private static boolean waitFor(ActivityScenario<CameraTestActivity> scenario,
            Predicate<CameraTestActivity> condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            AtomicBoolean met = new AtomicBoolean();
            scenario.onActivity(activity -> met.set(condition.test(activity)));
            if (met.get()) return true;
            Thread.sleep(100);
        }
        return false;
    }
}
