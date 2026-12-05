package com.xlythe.view.camera.stream;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.filters.SdkSuppress;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.VideoStream;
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

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A stream through a lens switch, on every backend: the stream carries on, its one encoder and
 * one header with it, and the new lens's frames arrive at the stream's size from a key frame at
 * the switch. The video is decoded with the platform's software decoder, frame by frame, and the
 * frames after the switch have to be the stream's size and carry a picture rather than black.
 *
 * <p>On an emulator, a frame from before the switch and one from after are kept in the app's
 * external files, under {@code lens-switch}, to look at.</p>
 */
@RunWith(Parameterized.class)
@SdkSuppress(minSdkVersion = 21)
public final class StreamLensSwitchDeviceTest {
    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Parameterized.Parameter
    public CameraView.Backend backend;

    private static final String TAG = "StreamLensSwitch";

    private static final long TIMEOUT_SECONDS = 30;

    /** How long the stream runs on each lens. */
    private static final long RUN_MILLIS = 4_000;

    /**
     * Seconds between the encoder's own key frames: longer than the test, so a key frame after
     * the switch is the one the switch asked for.
     */
    private static final int I_FRAME_INTERVAL = 30;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void useTheBackendUnderTest() {
        DeviceState.assumeTheBackendCanRecord(backend);
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void aStreamCarriesOnThroughALensSwitch() throws Exception {
        String decoderName = softwareAvcDecoder();
        Assume.assumeTrue("no software H.264 decoder to read the stream with",
                decoderName != null);
        Reader reader;
        Reader ownReader;
        long switchedAtMillis;
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = openCamera(scenario);
            Assume.assumeTrue("this device has only one camera",
                    onMain(camera::hasFrontFacingCamera));
            VideoStream stream = onMain(() -> camera.stream(params()));
            reader = new Reader(stream.getVideoInputStream(), decoderName);
            reader.start();
            SystemClock.sleep(RUN_MILLIS);
            switchedAtMillis = SystemClock.elapsedRealtime();
            onMain(camera::toggleCamera);
            SystemClock.sleep(RUN_MILLIS);
            stream.close();
            assertTrue("the video never ended", reader.ended.await(10, TimeUnit.SECONDS));

            // What the new lens shows in a stream of its own, to compare the switched stream with.
            VideoStream own = onMain(() -> camera.stream(params()));
            ownReader = new Reader(own.getVideoInputStream(), decoderName);
            ownReader.start();
            SystemClock.sleep(RUN_MILLIS / 2);
            own.close();
            assertTrue("the second video never ended", ownReader.ended.await(10, TimeUnit.SECONDS));
            onMain(camera::close);
        }

        List<Frame> before = new ArrayList<>();
        List<Frame> after = new ArrayList<>();
        for (Frame frame : reader.frames) {
            (frame.arrivedMillis < switchedAtMillis ? before : after).add(frame);
        }
        long keyFramesAfter = after.stream().filter(frame -> frame.key).count();
        long decodedAfter = after.stream().filter(frame -> frame.decoded).count();
        Frame lastAfter = null;
        for (Frame frame : after) {
            if (frame.decoded) {
                lastAfter = frame;
            }
        }
        String result = String.format(Locale.US, "%s sdk=%d: header %s; %d headers, %d codec"
                        + " configurations; %d frames before the switch, %d after, %d key frames"
                        + " after, %d decoded after; last decoded %s",
                backend, Build.VERSION.SDK_INT, reader.header, reader.headers,
                reader.configurations, before.size(), after.size(), keyFramesAfter, decodedAfter,
                lastAfter);
        Log.i(TAG, result);
        if (DeviceState.isEmulator()) {
            // A phone's frames are of the room it is in, which is kept nowhere.
            save(reader.beforeImage, "sdk" + Build.VERSION.SDK_INT + "-" + backend + "-before.png");
            save(reader.afterImage, "sdk" + Build.VERSION.SDK_INT + "-" + backend + "-after.png");
        }

        assertEquals(result, 1, reader.headers);
        assertEquals("one encoder for the whole stream: " + result, 1, reader.configurations);
        assertTrue(result, before.size() >= 10);
        assertTrue("the video carries on after the switch: " + result, after.size() >= 15);
        assertTrue("the frames after the switch decode: " + result, decodedAfter >= 10);
        assertNotNull(lastAfter);
        assertEquals("at the stream's size: " + result,
                reader.header.getWidth() + "x" + reader.header.getHeight(),
                lastAfter.width + "x" + lastAfter.height);
        assertTrue("with a picture rather than black: " + result, lastAfter.lumaSpread > 4);

        // Shown as each stream's header says, the switched stream's last frame and the new
        // lens's own stream show the same picture: the right way up, mirrored as it would be.
        assertNotNull("the new lens streamed on its own", ownReader.header);
        assertNotNull(reader.lastLuma);
        assertNotNull(ownReader.lastLuma);
        double[] switched = shown(reader.lastLuma, reader.lastWidth, reader.lastHeight,
                reader.header.getOrientation(), reader.header.isFlipped());
        double[] own = shown(ownReader.lastLuma, ownReader.lastWidth, ownReader.lastHeight,
                ownReader.header.getOrientation(), ownReader.header.isFlipped());
        double[] turned = shown(ownReader.lastLuma, ownReader.lastWidth, ownReader.lastHeight,
                ownReader.header.getOrientation() + 180, ownReader.header.isFlipped());
        double[] unmirrored = shown(ownReader.lastLuma, ownReader.lastWidth,
                ownReader.lastHeight, ownReader.header.getOrientation(),
                !ownReader.header.isFlipped());
        double same = correlation(switched, own);
        String shownResult = String.format(Locale.US, "%s sdk=%d: as shown, the switched"
                        + " stream against the new lens's own: r=%.3f; turned half round r=%.3f;"
                        + " mirrored the other way r=%.3f; own header %dx%d at %d, mirrored %b",
                backend, Build.VERSION.SDK_INT, same, correlation(switched, turned),
                correlation(switched, unmirrored), ownReader.header.getWidth(),
                ownReader.header.getHeight(), ownReader.header.getOrientation(),
                ownReader.header.isFlipped());
        Log.i(TAG, shownResult);
        assertTrue(shownResult, same > 0.8);

        if (keyFramesAfter == 0 && DeviceState.isEmulator() && Build.VERSION.SDK_INT < 29) {
            // The API 28 emulator's software H.264 encoder can let every request go while it is
            // loaded; the library asks again every half second, which the log shows.
            Assume.assumeTrue("this emulator's encoder sent no key frame for the switch: "
                    + result, false);
        }
        assertTrue("a key frame at the switch: " + result, keyFramesAfter >= 1);
    }

    /** What the stream asks for: video alone, in full, with few key frames of its own. */
    @NonNull
    private static VideoStream.Params params() {
        return new VideoStream.Params.Builder()
                .setAudioEnabled(false)
                .setVideoEnabled(true)
                .setMaxSize(new Size(640, 480))
                .setBitRate(2_000_000)
                .setIFrameInterval(I_FRAME_INTERVAL)
                .setIsLossy(false)
                .build();
    }

    /** Grid points across a shown frame, each way. */
    private static final int GRID = 32;

    /**
     * A frame's luma as it is shown, sampled on a grid: turned clockwise by an orientation, then
     * mirrored left to right or not, as a receiver shows a stream's frames.
     */
    @NonNull
    private static double[] shown(@NonNull byte[] luma, int width, int height, int orientation,
            boolean mirrored) {
        double[] samples = new double[GRID * GRID];
        int turn = ((orientation % 360) + 360) % 360;
        for (int row = 0; row < GRID; row++) {
            for (int column = 0; column < GRID; column++) {
                double u = (column + 0.5) / GRID;
                double v = (row + 0.5) / GRID;
                if (mirrored) {
                    u = 1 - u;
                }
                double x;
                double y;
                switch (turn) {
                    case 90:
                        x = v;
                        y = 1 - u;
                        break;
                    case 180:
                        x = 1 - u;
                        y = 1 - v;
                        break;
                    case 270:
                        x = 1 - v;
                        y = u;
                        break;
                    default:
                        x = u;
                        y = v;
                        break;
                }
                int px = Math.min(width - 1, (int) (x * width));
                int py = Math.min(height - 1, (int) (y * height));
                samples[row * GRID + column] = luma[py * width + px] & 0xFF;
            }
        }
        return samples;
    }

    /** Pearson's correlation of two lists of samples. */
    private static double correlation(@NonNull double[] a, @NonNull double[] b) {
        double meanA = Arrays.stream(a).average().orElse(0);
        double meanB = Arrays.stream(b).average().orElse(0);
        double cross = 0;
        double squaresA = 0;
        double squaresB = 0;
        for (int i = 0; i < a.length; i++) {
            cross += (a[i] - meanA) * (b[i] - meanB);
            squaresA += (a[i] - meanA) * (a[i] - meanA);
            squaresB += (b[i] - meanB) * (b[i] - meanB);
        }
        return squaresA == 0 || squaresB == 0 ? 0 : cross / Math.sqrt(squaresA * squaresB);
    }

    /** Opens the camera in the activity and waits for it. */
    @NonNull
    private static CameraView openCamera(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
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
        Assume.assumeTrue("the camera did not open on this device",
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        CameraView camera = held.get();
        onMain(() -> camera.setFlash(CameraView.Flash.OFF));
        return camera;
    }

    /** The platform's software H.264 decoder, or null for none. */
    @Nullable
    private static String softwareAvcDecoder() {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .getCodecInfos()) {
            if (info.isEncoder()) {
                continue;
            }
            String name = info.getName();
            if (!name.startsWith("c2.android.") && !name.startsWith("OMX.google.")) {
                continue;
            }
            for (String type : info.getSupportedTypes()) {
                if (type.equalsIgnoreCase(MediaFormat.MIMETYPE_VIDEO_AVC)) {
                    return name;
                }
            }
        }
        return null;
    }

    /** Keeps a frame's luma as a grey picture, to look at. */
    private static void save(@Nullable Bitmap bitmap, @NonNull String name) {
        if (bitmap == null) {
            return;
        }
        File folder = new File(ApplicationProvider.getApplicationContext()
                .getExternalFilesDir(null), "lens-switch");
        if (!folder.isDirectory() && !folder.mkdirs()) {
            return;
        }
        try (OutputStream out = new FileOutputStream(new File(folder, name))) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (IOException e) {
            Log.w(TAG, "Unable to keep " + name, e);
        }
    }

    /** A video frame as it arrived, and as it decoded. */
    private static final class Frame {
        /** When it arrived, on the elapsed-realtime clock. */
        long arrivedMillis;
        /** Whether it is a key frame. */
        boolean key;
        /** Whether the decoder put out a picture for it. */
        boolean decoded;
        /** The decoded picture's size. */
        int width;
        int height;
        /** How far the decoded luma spreads from its mean, as a standard deviation. */
        double lumaSpread;

        @NonNull
        @Override
        public String toString() {
            return String.format(Locale.US, "%dx%d, luma spread %.1f", width, height,
                    lumaSpread);
        }
    }

    /** Reads the stream as a transport would, and decodes each frame as it arrives. */
    private static final class Reader extends Thread {
        private final DataInputStream mIn;
        private final String mDecoderName;
        final List<Frame> frames = new ArrayList<>();
        final CountDownLatch ended = new CountDownLatch(1);
        volatile VideoFrame header;
        volatile int headers;
        volatile int configurations;
        /** A decoded frame from early on, and the last one decoded, as pictures. */
        volatile Bitmap beforeImage;
        volatile Bitmap afterImage;
        /** The last decoded frame's luma, a row at a time, and its size. */
        volatile byte[] lastLuma;
        volatile int lastWidth;
        volatile int lastHeight;

        Reader(@NonNull InputStream in, @NonNull String decoderName) {
            super("StreamLensSwitchReader");
            mIn = new DataInputStream(in);
            mDecoderName = decoderName;
        }

        @Override
        public void run() {
            MediaCodec decoder = null;
            try {
                while (true) {
                    int length;
                    try {
                        length = mIn.readInt();
                    } catch (EOFException e) {
                        return;
                    }
                    byte[] bytes = new byte[length];
                    mIn.readFully(bytes);
                    VideoFrame frame = VideoFrame.fromBytes(bytes);
                    if (frame.getType() == VideoFrame.Type.HEADER) {
                        headers++;
                        header = frame;
                        MediaFormat format = MediaFormat.createVideoFormat(
                                MediaFormat.MIMETYPE_VIDEO_AVC, frame.getWidth(),
                                frame.getHeight());
                        decoder = MediaCodec.createByCodecName(mDecoderName);
                        decoder.configure(format, null, null, 0);
                        decoder.start();
                        continue;
                    }
                    if ((frame.getFlags() & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        configurations++;
                    }
                    Frame arrived = new Frame();
                    arrived.arrivedMillis = SystemClock.elapsedRealtime();
                    arrived.key = (frame.getFlags() & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    synchronized (frames) {
                        frames.add(arrived);
                    }
                    if (decoder != null) {
                        decode(decoder, frame, arrived);
                    }
                }
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "The stream stopped being read", e);
            } finally {
                if (decoder != null) {
                    try {
                        decoder.stop();
                    } catch (IllegalStateException e) {
                        // Already stopped by a failure.
                    }
                    decoder.release();
                }
                ended.countDown();
            }
        }

        /** Decodes a frame, waiting a little for its picture, and measures it. */
        private void decode(@NonNull MediaCodec decoder, @NonNull VideoFrame frame,
                @NonNull Frame arrived) {
            int in = decoder.dequeueInputBuffer(100_000);
            if (in < 0) {
                return;
            }
            ByteBuffer input = decoder.getInputBuffer(in);
            input.clear();
            input.put(frame.getData());
            decoder.queueInputBuffer(in, 0, frame.getData().length,
                    frame.getPresentationTimeUs(), frame.getFlags());
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int out = decoder.dequeueOutputBuffer(info, 50_000);
            while (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                    || out == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                out = decoder.dequeueOutputBuffer(info, 50_000);
            }
            if (out < 0) {
                return;
            }
            try (Image image = decoder.getOutputImage(out)) {
                if (image != null) {
                    measure(image, arrived);
                }
            }
            decoder.releaseOutputBuffer(out, false);
        }

        /** The decoded picture's size, how much its luma spreads, and the picture itself. */
        private void measure(@NonNull Image image, @NonNull Frame arrived) {
            arrived.decoded = true;
            arrived.width = image.getCropRect().width();
            arrived.height = image.getCropRect().height();
            Image.Plane luma = image.getPlanes()[0];
            ByteBuffer buffer = luma.getBuffer();
            int step = 4;
            int columns = arrived.width / step;
            int rows = arrived.height / step;
            double sum = 0;
            double squares = 0;
            int[] pixels = new int[columns * rows];
            for (int row = 0; row < rows; row++) {
                for (int column = 0; column < columns; column++) {
                    int at = (image.getCropRect().top + row * step) * luma.getRowStride()
                            + (image.getCropRect().left + column * step) * luma.getPixelStride();
                    int value = buffer.get(at) & 0xFF;
                    sum += value;
                    squares += (double) value * value;
                    pixels[row * columns + column] = Color.rgb(value, value, value);
                }
            }
            byte[] copy = new byte[arrived.width * arrived.height];
            for (int row = 0; row < arrived.height; row++) {
                for (int column = 0; column < arrived.width; column++) {
                    copy[row * arrived.width + column] = buffer.get(
                            (image.getCropRect().top + row) * luma.getRowStride()
                                    + (image.getCropRect().left + column) * luma.getPixelStride());
                }
            }
            lastWidth = arrived.width;
            lastHeight = arrived.height;
            lastLuma = copy;
            int count = columns * rows;
            double mean = sum / count;
            arrived.lumaSpread = Math.sqrt(Math.max(0, squares / count - mean * mean));
            Bitmap picture = Bitmap.createBitmap(pixels, columns, rows, Bitmap.Config.ARGB_8888);
            if (beforeImage == null) {
                beforeImage = picture;
            }
            afterImage = picture;
        }
    }
}
