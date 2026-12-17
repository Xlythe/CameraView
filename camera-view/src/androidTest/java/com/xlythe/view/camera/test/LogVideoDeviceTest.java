package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.opengl.GLES20;
import android.util.Log;
import android.view.TextureView;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.gl.GlFrame;
import com.xlythe.view.camera.gl.HdrEglSurface;
import com.xlythe.view.camera.gl.HdrFrameRenderer;
import com.xlythe.view.camera.gl.LogCurve;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Log video on a device that streams HLG: known HLG greys drawn into the pipeline's canvas,
 * recorded, and the file's 10-bit luma read back against the published curve; the preview read
 * against the LUT; and the file's colour tags.
 *
 * <p>The greys are concentric rectangles, ring k at {@link #LEVELS}[k], so they read the same
 * however the recording is turned or mirrored: along the middle row, from the centre out. Only
 * numbers are kept, no pictures.</p>
 *
 * <p>On camera2 and on CameraX, which hands the camera to camera2 for log.</p>
 */
@RunWith(Parameterized.class)
public final class LogVideoDeviceTest {
    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X);
    }

    /** The backend the app chose. */
    private final CameraView.Backend backend;

    public LogVideoDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    /** Where the numbers go: {@code adb logcat -s LogVideo}. */
    private static final String TAG = "LogVideo";

    private static final long TIMEOUT_SECONDS = 30;

    /** The HLG code values the rings are drawn in, centre first. */
    private static final float[] LEVELS = {0.05f, 0.2f, 0.35f, 0.5f, 0.61f, 0.75f, 0.9f, 1.0f};

    /** How far a decoded 10-bit code may be from the curve's: a little for compression. */
    private static final int CODE_TOLERANCE = 6;

    /** How far an 8-bit preview channel may be from the LUT's answer. */
    private static final int PREVIEW_TOLERANCE = 6;

    /** P010's colour format, API 29's constant. */
    private static final int COLOR_FORMAT_P010 = 54;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** Draws the rings, in HLG where the frame is HLG. */
    private static final class Rings implements HdrFrameRenderer {
        /** Whether a frame was drawn in HLG. */
        volatile boolean drewHlg;

        @Override
        public boolean onDrawFrame(@NonNull GlFrame frame) {
            if (frame.getColorSpace() != HdrEglSurface.HLG) {
                return false;
            }
            drewHlg = true;
            int width = frame.getWidth();
            int height = frame.getHeight();
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
            for (int k = LEVELS.length - 1; k >= 0; k--) {
                int halfWidth = Math.round(width / 2f * (k + 1) / LEVELS.length);
                int halfHeight = Math.round(height / 2f * (k + 1) / LEVELS.length);
                GLES20.glScissor(width / 2 - halfWidth, height / 2 - halfHeight,
                        2 * halfWidth, 2 * halfHeight);
                GLES20.glClearColor(LEVELS[k], LEVELS[k], LEVELS[k], 1f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            }
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
            return true;
        }
    }

    /** BT.2100's HLG inverse OETF. */
    private static double hlgToScene(double e) {
        return e <= 0.5 ? e * e / 3
                : (Math.exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12;
    }

    /** The log code value the curve gives an HLG grey. */
    private static double logOf(float hlg) {
        return LogCurve.encode(hlgToScene(hlg) / 0.75);
    }

    /**
     * The recording's luma at each ring is the curve's code for that ring's HLG, in 10 bits; the
     * preview shows each ring as the LUT does; and the file says BT.2020 without HLG's transfer.
     */
    @Test
    public void logIsRecordedOnTheCurveAndPreviewedThroughTheLut() throws Exception {
        Rings rings = new Rings();
        File file = File.createTempFile("log", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        AtomicReference<File> saved = new AtomicReference<>();
        AtomicReference<Bitmap> preview = new AtomicReference<>();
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
                if (camera.isOpen()) opened.countDown();
                else camera.open();
            });
            assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                    opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            CameraView camera = held.get();
            boolean supported = onMain(() -> {
                camera.setFrameRenderer(rings);
                return camera.isDynamicRangeSupported(CameraView.DynamicRange.LOG);
            });
            Assume.assumeTrue("this camera records no log", supported);
            CountDownLatch recorded = new CountDownLatch(1);
            onMain(() -> {
                DeviceState.turnTheFlashOff(camera);
                camera.setShutterSoundEnabled(false);
                camera.setDynamicRange(CameraView.DynamicRange.LOG);
                camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                    @Override public void onVideoConfirmation() {}

                    @Override public void onVideoCaptured(File captured) {
                        saved.set(captured);
                        recorded.countDown();
                    }

                    @Override public void onFailure() {
                        recorded.countDown();
                    }
                });
            });
            Thread.sleep(2_000);
            preview.set(onMain(() -> {
                TextureView texture = camera.asTextureView();
                return texture.getBitmap();
            }));
            onMain(() -> camera.startRecording(file));
            Thread.sleep(3_000);
            onMain(camera::stopRecording);
            assertTrue("the recording reported", recorded.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            onMain(() -> {
                camera.setFrameRenderer(null);
                camera.setDynamicRange(CameraView.DynamicRange.SDR);
                camera.close();
            });
        }
        assertTrue("the pipeline drew HLG", rings.drewHlg);
        assertNotNull("a recording", saved.get());

        // The preview: the texture as it is held, with no crop; the rings are the same any way
        // round, so the middle row reads them from the centre out.
        Bitmap shown = preview.get();
        assertNotNull(shown);
        for (int k = 0; k < LEVELS.length; k++) {
            int x = Math.round(shown.getWidth() / 2f
                    + (k + 0.5f) / LEVELS.length * shown.getWidth() / 2f);
            int pixel = shown.getPixel(Math.min(shown.getWidth() - 1, x), shown.getHeight() / 2);
            float code = (float) logOf(LEVELS[k]);
            int expected = Math.round(255 * LogCurve.toSrgb(new float[] {code, code, code})[0]);
            Log.i(TAG, String.format(Locale.US,
                    "preview ring %d: HLG %.2f, log %.4f, LUT %d, shown %d %d %d", k, LEVELS[k],
                    code, expected, Color.red(pixel), Color.green(pixel), Color.blue(pixel)));
            assertEquals("ring " + k + " through the LUT", expected, Color.green(pixel),
                    PREVIEW_TOLERANCE);
        }

        MediaExtractor extractor = new MediaExtractor();
        extractor.setDataSource(saved.get().getAbsolutePath());
        int video = -1;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                video = i;
            }
        }
        assertTrue("a video track", video >= 0);
        MediaFormat format = extractor.getTrackFormat(video);
        Log.i(TAG, backend + " recorded format: " + format);
        if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
            assertEquals(MediaFormat.COLOR_STANDARD_BT2020,
                    format.getInteger(MediaFormat.KEY_COLOR_STANDARD));
        }
        if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
            assertTrue("not told HLG", format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                    != MediaFormat.COLOR_TRANSFER_HLG);
        }
        int[] codes = decodeRings(extractor, video, format);
        for (int k = 0; k < LEVELS.length; k++) {
            int expected = (int) Math.round(64 + 876 * logOf(LEVELS[k]));
            Log.i(TAG, String.format(Locale.US, "file ring %d: HLG %.2f, log %.4f, 10-bit"
                    + " luma expected %d, recorded %d", k, LEVELS[k], logOf(LEVELS[k]),
                    expected, codes[k]));
            assertEquals("ring " + k + " on the curve", expected, codes[k], CODE_TOLERANCE);
        }
    }

    /**
     * Decodes a frame from the middle of the recording as P010 and reads the 10-bit luma at
     * each ring along its middle row.
     */
    @NonNull
    private static int[] decodeRings(@NonNull MediaExtractor extractor, int track,
            @NonNull MediaFormat format) throws Exception {
        extractor.selectTrack(track);
        extractor.seekTo(1_500_000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        MediaFormat decode = new MediaFormat(format);
        decode.setInteger(MediaFormat.KEY_COLOR_FORMAT, COLOR_FORMAT_P010);
        MediaCodec decoder = MediaCodec.createDecoderByType(
                format.getString(MediaFormat.KEY_MIME));
        decoder.configure(decode, null, null, 0);
        decoder.start();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int[] codes = null;
        boolean inputDone = false;
        long deadline = System.currentTimeMillis() + 10_000;
        try {
            while (codes == null && System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    int in = decoder.dequeueInputBuffer(10_000);
                    if (in >= 0) {
                        ByteBuffer buffer = decoder.getInputBuffer(in);
                        int size = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                        if (size < 0) {
                            decoder.queueInputBuffer(in, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            decoder.queueInputBuffer(in, 0, size, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }
                int out = decoder.dequeueOutputBuffer(info, 10_000);
                if (out >= 0) {
                    if (info.size > 0) {
                        Image image = decoder.getOutputImage(out);
                        if (image != null) {
                            codes = readRings(image);
                            image.close();
                        }
                    }
                    decoder.releaseOutputBuffer(out, false);
                }
            }
        } finally {
            decoder.stop();
            decoder.release();
            extractor.release();
        }
        assertNotNull("a frame was decoded", codes);
        return codes;
    }

    /** The 10-bit luma at each ring along the middle row of a P010 image. */
    @NonNull
    private static int[] readRings(@NonNull Image image) {
        Image.Plane luma = image.getPlanes()[0];
        ByteBuffer buffer = luma.getBuffer().order(ByteOrder.LITTLE_ENDIAN);
        int width = image.getWidth();
        int row = image.getHeight() / 2;
        int[] codes = new int[LEVELS.length];
        for (int k = 0; k < LEVELS.length; k++) {
            int x = Math.min(width - 1,
                    Math.round(width / 2f + (k + 0.5f) / LEVELS.length * width / 2f));
            int at = row * luma.getRowStride() + x * luma.getPixelStride();
            int sample = buffer.getShort(at) & 0xFFFF;
            codes[k] = sample >> 6;
        }
        return codes;
    }
}
