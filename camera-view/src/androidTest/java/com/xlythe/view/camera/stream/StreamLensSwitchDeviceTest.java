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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A stream through a lens switch, on every backend: the stream carries on under its one header,
 * and the new lens's frames arrive at the stream's size from a key frame at the switch, shown as
 * the new lens shows them in a stream of its own. The video is decoded with the platform's
 * software decoder once it has ended, and the frames after the switch have to be the stream's
 * size and carry a picture rather than black.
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
        reader.decodeAll();
        ownReader.decodeAll();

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
            save(reader.lastPicture(),
                    "sdk" + Build.VERSION.SDK_INT + "-" + backend + "-after.png");
        }

        assertEquals(result, 1, reader.headers);
        // An encoder for each lens whose frames differ, each opening with its configuration.
        assertTrue(result, reader.configurations >= 1 && reader.configurations <= 2);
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

    /**
     * Reads the stream as a transport would, keeping each frame as it arrives, and decodes them
     * once the stream has ended.
     *
     * <p>Reading does nothing else, so a frame arrives as soon as the encoder puts it out: a
     * reader that decoded as it went would fall behind and hold the encoder back, and then a
     * frame from before the switch would arrive after it.</p>
     */
    private static final class Reader extends Thread {
        private final DataInputStream mIn;
        private final String mDecoderName;
        final List<Frame> frames = new ArrayList<>();
        /** The video frames that arrived, in order, header and configurations included. */
        private final List<VideoFrame> mArrived = new ArrayList<>();
        /** What each of {@link #mArrived} is measured into, or null for a header. */
        private final List<Frame> mMeasured = new ArrayList<>();
        final CountDownLatch ended = new CountDownLatch(1);
        volatile VideoFrame header;
        volatile int headers;
        volatile int configurations;
        /** The first frame decoded, as a picture. */
        Bitmap beforeImage;
        /** The last decoded frame's luma, sampled a row at a time, and the samples' size. */
        byte[] lastLuma;
        int lastWidth;
        int lastHeight;

        Reader(@NonNull InputStream in, @NonNull String decoderName) {
            super("StreamLensSwitchReader");
            mIn = new DataInputStream(in);
            mDecoderName = decoderName;
        }

        @Override
        public void run() {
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
                    Frame arrived = null;
                    if (frame.getType() == VideoFrame.Type.HEADER) {
                        headers++;
                        header = frame;
                    } else {
                        if ((frame.getFlags() & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            configurations++;
                        }
                        arrived = new Frame();
                        arrived.arrivedMillis = SystemClock.elapsedRealtime();
                        arrived.key = (frame.getFlags() & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        synchronized (frames) {
                            frames.add(arrived);
                        }
                    }
                    synchronized (mArrived) {
                        mArrived.add(frame);
                        mMeasured.add(arrived);
                    }
                }
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "The stream stopped being read", e);
            } finally {
                ended.countDown();
            }
        }

        /**
         * Decodes what arrived, in order, with a decoder made at each header, and measures each
         * picture into the frame it came from.
         */
        void decodeAll() throws IOException {
            List<VideoFrame> arrived;
            List<Frame> measured;
            synchronized (mArrived) {
                arrived = new ArrayList<>(mArrived);
                measured = new ArrayList<>(mMeasured);
            }
            MediaCodec decoder = null;
            Map<Long, Frame> byTime = new HashMap<>();
            try {
                for (int i = 0; i < arrived.size(); i++) {
                    VideoFrame frame = arrived.get(i);
                    if (frame.getType() == VideoFrame.Type.HEADER) {
                        if (decoder != null) {
                            drain(decoder, byTime);
                            decoder.release();
                        }
                        MediaFormat format = MediaFormat.createVideoFormat(
                                MediaFormat.MIMETYPE_VIDEO_AVC, frame.getWidth(),
                                frame.getHeight());
                        decoder = MediaCodec.createByCodecName(mDecoderName);
                        decoder.configure(format, null, null, 0);
                        decoder.start();
                        byTime.clear();
                        continue;
                    }
                    if (decoder == null) {
                        continue;
                    }
                    int in = decoder.dequeueInputBuffer(1_000_000);
                    if (in < 0) {
                        continue;
                    }
                    ByteBuffer input = decoder.getInputBuffer(in);
                    input.clear();
                    input.put(frame.getData());
                    if ((frame.getFlags() & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        byTime.put(frame.getPresentationTimeUs(), measured.get(i));
                    }
                    decoder.queueInputBuffer(in, 0, frame.getData().length,
                            frame.getPresentationTimeUs(), frame.getFlags());
                    takePictures(decoder, byTime, 10_000);
                }
                if (decoder != null) {
                    drain(decoder, byTime);
                }
            } finally {
                if (decoder != null) {
                    decoder.release();
                }
            }
        }

        /** Ends a decoder's input and measures every picture still to come out of it. */
        private void drain(@NonNull MediaCodec decoder, @NonNull Map<Long, Frame> byTime) {
            int in = decoder.dequeueInputBuffer(1_000_000);
            if (in >= 0) {
                decoder.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                takePictures(decoder, byTime, 1_000_000);
            }
            decoder.stop();
        }

        /**
         * Measures the pictures the decoder has put out, waiting up to a time for each, until
         * none comes or the decoder says its stream has ended.
         */
        private void takePictures(@NonNull MediaCodec decoder, @NonNull Map<Long, Frame> byTime,
                long waitUs) {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (true) {
                int out = decoder.dequeueOutputBuffer(info, waitUs);
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                        || out == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                    continue;
                }
                if (out < 0) {
                    return;
                }
                Frame frame = byTime.remove(info.presentationTimeUs);
                if (frame != null && info.size > 0) {
                    try (Image image = decoder.getOutputImage(out)) {
                        if (image != null) {
                            measure(image, frame);
                        }
                    }
                }
                decoder.releaseOutputBuffer(out, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    return;
                }
            }
        }

        /**
         * The decoded picture's size, how much its luma spreads, and the picture itself, sampled
         * every few pixels.
         */
        private void measure(@NonNull Image image, @NonNull Frame frame) {
            frame.decoded = true;
            frame.width = image.getCropRect().width();
            frame.height = image.getCropRect().height();
            Image.Plane luma = image.getPlanes()[0];
            ByteBuffer buffer = luma.getBuffer();
            int step = 4;
            int columns = frame.width / step;
            int rows = frame.height / step;
            double sum = 0;
            double squares = 0;
            byte[] samples = new byte[columns * rows];
            for (int row = 0; row < rows; row++) {
                for (int column = 0; column < columns; column++) {
                    int at = (image.getCropRect().top + row * step) * luma.getRowStride()
                            + (image.getCropRect().left + column * step) * luma.getPixelStride();
                    byte value = buffer.get(at);
                    samples[row * columns + column] = value;
                    sum += value & 0xFF;
                    squares += (double) (value & 0xFF) * (value & 0xFF);
                }
            }
            int count = columns * rows;
            double mean = sum / count;
            frame.lumaSpread = Math.sqrt(Math.max(0, squares / count - mean * mean));
            lastLuma = samples;
            lastWidth = columns;
            lastHeight = rows;
            if (beforeImage == null) {
                beforeImage = picture(samples, columns, rows);
            }
        }

        /** The last decoded frame as a picture, or null for none. */
        @Nullable
        Bitmap lastPicture() {
            return lastLuma == null ? null : picture(lastLuma, lastWidth, lastHeight);
        }

        /** Luma samples as a grey picture. */
        @NonNull
        private static Bitmap picture(@NonNull byte[] samples, int columns, int rows) {
            int[] pixels = new int[samples.length];
            for (int i = 0; i < samples.length; i++) {
                int value = samples[i] & 0xFF;
                pixels[i] = Color.rgb(value, value, value);
            }
            return Bitmap.createBitmap(pixels, columns, rows, Bitmap.Config.ARGB_8888);
        }
    }
}
