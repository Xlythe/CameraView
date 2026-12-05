package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Shader;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Steadying a video with no motion track from its frames, through a real export on a device: a
 * made-up scene is filmed by a shaking, slowly panning, rolling camera and written with the
 * device's own encoder, with nothing of the room it sits in. It is then exported through
 * {@link VideoEditor}'s whole pipeline with {@code setStabilized(true)}, which steadies a
 * recording with no motion track from its frames, and again with {@code setStabilized(false)},
 * which leaves it as it is.
 *
 * <p>Two balloons in the scene's sky, one magenta and one green, are found in every frame of
 * each file by their colour alone, so the shake is measured without the stabilizer's own
 * measuring: where the middle between them is, and the angle of the line through them.</p>
 */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 23)
public final class VideoEditStabilizationDeviceTest {
    private static final String TAG = "FrameStabilization";

    /** The recording's size and rate, and its length: three seconds. */
    private static final int WIDTH = 640;
    private static final int HEIGHT = 360;
    private static final int FPS = 30;
    private static final int FRAMES = 90;

    /** How long to wait for the codec each time, in microseconds. */
    private static final long TIMEOUT_US = 10_000;

    /** How long an export may take. */
    private static final long EXPORT_TIMEOUT_SECONDS = 300;

    /**
     * Where the balloons are in the first frame, from its top left: far apart, so the angle of the
     * line through them is measured to well under the roll.
     */
    private static final float[] MAGENTA_BALLOON = {130, 86};
    private static final float[] GREEN_BALLOON = {530, 112};

    /** The balloons' radius, in pixels. */
    private static final float BALLOON = 17;

    /**
     * The formats the shaky recording is tried in, in turn, until one is written that this process
     * decodes: some emulators' own H.264 decoder fails in an app's process.
     */
    private static final String[] FORMATS = {"video/av01",
            MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC};

    private Context mContext;

    /** Where the recordings are kept, to pull from the device. */
    private File mKept;

    @Before
    public void setUp() {
        mContext = InstrumentationRegistry.getInstrumentation().getTargetContext();
        mKept = new File(mContext.getExternalFilesDir(null), "stabilize");
        assertTrue(mKept.isDirectory() || mKept.mkdirs());
    }

    @Test
    public void aVideoWithNoMotionTrackIsSteadiedFromItsFrames() throws Exception {
        File shaky = new File(mKept, "shaky.mp4");
        String why = "no encoder at " + WIDTH + "x" + HEIGHT;
        boolean written = false;
        for (String mime : FORMATS) {
            if (writeShaky(shaky, mime)) {
                why = VideoEditSyntheticRecording.whyNotDecodable(shaky);
                if (why == null) {
                    written = true;
                    Log.i(TAG, "shaky.mp4 is " + mime);
                    break;
                }
            }
        }
        assumeTrue(why, written);

        File steadied = export(shaky, new VideoEdits.Builder().setStabilized(true).build(),
                "steadied.mp4");
        File notSteadied = export(shaky, new VideoEdits.Builder().setStabilized(false).build(),
                "not-steadied.mp4");

        Motion input = measure(shaky);
        Motion output = measure(steadied);
        Motion unchanged = measure(notSteadied);
        Log.i(TAG, "shaky: " + input);
        Log.i(TAG, "steadied from its frames: " + output);
        Log.i(TAG, "not steadied: " + unchanged);

        assertEquals("every frame is kept", input.frames, output.frames);
        assertTrue(output + " against " + input, output.shake < input.shake * 0.3);
        assertTrue(output + " against " + input, output.roll < input.roll * 0.4);
        // The pan is kept, a ninth larger for the crop.
        double kept = output.pan / input.pan;
        assertTrue(output + " against " + input, kept > 0.85 && kept < 1.35);
        // Not asked to steady it, the export leaves the shake as it is.
        assertEquals(unchanged + " against " + input, input.shake, unchanged.shake,
                input.shake * 0.15);
        assertEquals(unchanged + " against " + input, input.pan, unchanged.pan, 3);
    }

    /**
     * Where the camera's picture is at a frame, from the first: {shift x, shift y, roll, scale},
     * as {@link FrameShake} measures it. The camera pans right slowly, shakes by up to about 9
     * pixels and rolls by up to 1.2°.
     */
    @NonNull
    private static double[] cameraAt(int frame) {
        double t = frame / (double) FPS;
        double x = -0.6 * frame + 6 * Math.sin(2 * Math.PI * 3.1 * t)
                + 3 * Math.sin(2 * Math.PI * 6.7 * t + 1);
        double y = 5 * Math.sin(2 * Math.PI * 4.3 * t + 0.5);
        double roll = Math.toRadians(1.2) * Math.sin(2 * Math.PI * 2.3 * t);
        return new double[] {x, y, roll, 1};
    }

    /**
     * Writes the shaky recording with the device's own encoder for a type.
     *
     * @return false if the device has no encoder for it
     */
    private boolean writeShaky(@NonNull File file, @NonNull String mime) throws IOException {
        MediaFormat format = MediaFormat.createVideoFormat(mime, WIDTH, HEIGHT);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        String name = new MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .findEncoderForFormat(format);
        if (name == null) {
            return false;
        }
        Bitmap scene = scene();
        Bitmap frame = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(frame);
        Paint filter = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        int[] pixels = new int[WIDTH * HEIGHT];
        MediaCodec codec = MediaCodec.createByCodecName(name);
        MediaMuxer muxer = new MediaMuxer(file.getPath(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int track = -1;
        boolean muxing = false;
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int queued = 0;
            boolean inputDone = false;
            while (true) {
                if (!inputDone) {
                    int in = codec.dequeueInputBuffer(TIMEOUT_US);
                    if (in >= 0) {
                        long timeUs = Math.round(queued * 1_000_000.0 / FPS);
                        if (queued == FRAMES) {
                            codec.queueInputBuffer(in, 0, 0, timeUs,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            ByteBuffer buffer = codec.getInputBuffer(in);
                            int size = buffer == null ? 0 : buffer.capacity();
                            Image image = codec.getInputImage(in);
                            if (image == null) {
                                throw new IOException(name + " gave no input image");
                            }
                            film(scene, cameraAt(queued), canvas, filter);
                            frame.getPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT);
                            toYuv(pixels, image);
                            codec.queueInputBuffer(in, 0, size, timeUs, 0);
                            queued++;
                        }
                    }
                }
                int out = codec.dequeueOutputBuffer(info, TIMEOUT_US);
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                    muxing = true;
                } else if (out >= 0) {
                    ByteBuffer data = codec.getOutputBuffer(out);
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (data != null && info.size > 0 && !config && muxing) {
                        data.position(info.offset);
                        data.limit(info.offset + info.size);
                        muxer.writeSampleData(track, data, info);
                    }
                    codec.releaseOutputBuffer(out, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break;
                    }
                }
            }
        } finally {
            codec.stop();
            codec.release();
            if (muxing) {
                muxer.stop();
            }
            muxer.release();
            scene.recycle();
            frame.recycle();
        }
        return true;
    }

    /**
     * A made-up scene larger than a frame by the camera's reach: a sky with two balloons, hills,
     * a town of lit windows and autumn trees.
     */
    @NonNull
    private static Bitmap scene() {
        int width = WIDTH + 160;
        int height = HEIGHT + 120;
        Bitmap scene = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(scene);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setShader(new LinearGradient(0, 0, 0, height * 0.6f, Color.rgb(96, 160, 230),
                Color.rgb(200, 226, 245), Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, width, height, paint);
        paint.setShader(null);
        Random random = new Random(125);
        // Clouds.
        paint.setColor(Color.argb(200, 255, 255, 255));
        for (int i = 0; i < 9; i++) {
            float x = random.nextFloat() * width;
            float y = 20 + random.nextFloat() * height * 0.3f;
            for (int puff = 0; puff < 5; puff++) {
                canvas.drawCircle(x + puff * 14 - 28, y + (puff % 2) * 6,
                        12 + random.nextFloat() * 10, paint);
            }
        }
        // Far hills, then near ones.
        drawHills(canvas, paint, width, height * 0.55f, 40, Color.rgb(120, 140, 170), random);
        drawHills(canvas, paint, width, height * 0.68f, 30, Color.rgb(170, 150, 110), random);
        // The town: blocks of grey with lit windows.
        float ground = height * 0.86f;
        for (float x = 10; x < width - 30; ) {
            float blockWidth = 30 + random.nextFloat() * 40;
            float top = ground - 40 - random.nextFloat() * 90;
            int grey = 70 + random.nextInt(60);
            paint.setColor(Color.rgb(grey, grey, grey + 10));
            canvas.drawRect(x, top, x + blockWidth, ground, paint);
            for (float wy = top + 6; wy < ground - 10; wy += 12) {
                for (float wx = x + 5; wx < x + blockWidth - 8; wx += 10) {
                    paint.setColor(random.nextFloat() < 0.6f ? Color.rgb(255, 214, 110)
                            : Color.rgb(40, 40, 60));
                    canvas.drawRect(wx, wy, wx + 5, wy + 7, paint);
                }
            }
            x += blockWidth + 4 + random.nextFloat() * 12;
        }
        // Autumn trees along the street.
        for (float x = 8; x < width; x += 22 + random.nextFloat() * 20) {
            paint.setColor(Color.rgb(90, 60, 40));
            canvas.drawRect(x - 2, ground - 4, x + 2, ground + 14, paint);
            paint.setColor(random.nextBoolean() ? Color.rgb(230, 120, 30)
                    : Color.rgb(200, 70, 40));
            canvas.drawCircle(x, ground - 8, 9 + random.nextFloat() * 5, paint);
        }
        paint.setColor(Color.rgb(80, 80, 85));
        canvas.drawRect(0, ground + 14, width, height, paint);
        paint.setColor(Color.rgb(230, 230, 230));
        for (float x = 0; x < width; x += 40) {
            canvas.drawRect(x, ground + 40, x + 20, ground + 44, paint);
        }
        // The balloons, each on a string, where the first frame shows them.
        float left = (width - WIDTH) / 2f;
        float top = (height - HEIGHT) / 2f;
        drawBalloon(canvas, paint, left + MAGENTA_BALLOON[0], top + MAGENTA_BALLOON[1],
                Color.rgb(255, 0, 200));
        drawBalloon(canvas, paint, left + GREEN_BALLOON[0], top + GREEN_BALLOON[1],
                Color.rgb(0, 200, 60));
        return scene;
    }

    private static void drawHills(@NonNull Canvas canvas, @NonNull Paint paint, int width,
            float base, float rise, int color, @NonNull Random random) {
        Path hills = new Path();
        hills.moveTo(0, base);
        for (float x = 0; x <= width + 60; x += 60) {
            hills.quadTo(x + 30, base - rise * (0.4f + random.nextFloat()), x + 60, base);
        }
        hills.lineTo(width, canvas.getHeight());
        hills.lineTo(0, canvas.getHeight());
        hills.close();
        paint.setColor(color);
        canvas.drawPath(hills, paint);
    }

    private static void drawBalloon(@NonNull Canvas canvas, @NonNull Paint paint, float x,
            float y, int color) {
        paint.setColor(Color.rgb(60, 60, 60));
        paint.setStrokeWidth(1.5f);
        canvas.drawLine(x, y + BALLOON, x + 4, y + BALLOON + 40, paint);
        paint.setColor(color);
        canvas.drawCircle(x, y, BALLOON, paint);
    }

    /**
     * Draws what the camera sees: each point of the scene, from where the first frame's middle
     * shows it, moved by the camera's similarity, then put about the frame's middle.
     */
    private static void film(@NonNull Bitmap scene, @NonNull double[] camera,
            @NonNull Canvas canvas, @NonNull Paint filter) {
        Matrix matrix = new Matrix();
        matrix.postTranslate(-scene.getWidth() / 2f, -scene.getHeight() / 2f);
        matrix.postScale((float) camera[3], (float) camera[3]);
        matrix.postRotate((float) Math.toDegrees(camera[2]));
        matrix.postTranslate((float) camera[0] + WIDTH / 2f, (float) camera[1] + HEIGHT / 2f);
        canvas.drawColor(Color.BLACK);
        canvas.drawBitmap(scene, matrix, filter);
    }

    /** Writes colours into an encoder's input as limited-range BT.601 Y'CbCr. */
    private static void toYuv(@NonNull int[] pixels, @NonNull Image image) {
        Rect crop = image.getCropRect();
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer luma = planes[0].getBuffer();
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                int c = pixels[y * WIDTH + x];
                double value = 16 + 0.257 * Color.red(c) + 0.504 * Color.green(c)
                        + 0.098 * Color.blue(c);
                luma.put((crop.top + y) * planes[0].getRowStride()
                        + (crop.left + x) * planes[0].getPixelStride(), (byte) Math.round(value));
            }
        }
        for (int y = 0; y < HEIGHT / 2; y++) {
            for (int x = 0; x < WIDTH / 2; x++) {
                int r = 0;
                int g = 0;
                int b = 0;
                for (int k = 0; k < 4; k++) {
                    int c = pixels[(2 * y + k / 2) * WIDTH + 2 * x + k % 2];
                    r += Color.red(c);
                    g += Color.green(c);
                    b += Color.blue(c);
                }
                double u = 128 + (-0.148 * r - 0.291 * g + 0.439 * b) / 4;
                double v = 128 + (0.439 * r - 0.368 * g - 0.071 * b) / 4;
                planes[1].getBuffer().put((crop.top / 2 + y) * planes[1].getRowStride()
                        + (crop.left / 2 + x) * planes[1].getPixelStride(), (byte) Math.round(u));
                planes[2].getBuffer().put((crop.top / 2 + y) * planes[2].getRowStride()
                        + (crop.left / 2 + x) * planes[2].getPixelStride(), (byte) Math.round(v));
            }
        }
    }

    /** Exports a recording with edits, keeping the result under a name. */
    @NonNull
    private File export(@NonNull File input, @NonNull VideoEdits edits, @NonNull String name)
            throws Exception {
        File output = new File(mKept, name);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<File> result = new AtomicReference<>();
        long start = System.currentTimeMillis();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            VideoEditor editor = new VideoEditor(mContext, input, output, edits);
            editor.setOnVideoEditedListener(new VideoEditor.OnVideoEditedListener() {
                @Override
                public void onVideoEdited(File file) {
                    result.set(file);
                    done.countDown();
                }

                @Override
                public void onFailure() {
                    done.countDown();
                }
            });
            editor.start();
        });
        assertTrue("the export finishes", done.await(EXPORT_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertNotNull("the export succeeds", result.get());
        Log.i(TAG, name + " took " + (System.currentTimeMillis() - start) + " ms");
        return output;
    }

    /** How a recording's picture moves, as the balloons show it. */
    private static final class Motion {
        /** How many frames were measured. */
        int frames;

        /**
         * The root mean square of the second differences of where the middle between the
         * balloons is, frame to frame, in pixels: the shake.
         */
        double shake;

        /** The same of the angle of the line through the balloons, in radians. */
        double roll;

        /**
         * How far the middle between them moved, from the second quarter of the frames to the
         * third, in pixels: away from the ends, where a smoothing that cannot see past them lags
         * the pan.
         */
        double pan;

        @NonNull
        @Override
        public String toString() {
            return String.format(Locale.US, "%d frames, shake %.3f px, roll %.5f rad, pan %.1f px",
                    frames, shake, roll, pan);
        }
    }

    /** Decodes a recording and measures how its picture moves, from the balloons. */
    @NonNull
    private static Motion measure(@NonNull File file) throws IOException {
        List<double[]> points = new ArrayList<>();
        MediaExtractor extractor = new MediaExtractor();
        extractor.setDataSource(file.getPath());
        MediaFormat format = null;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                extractor.selectTrack(i);
                format = extractor.getTrackFormat(i);
                break;
            }
        }
        assertNotNull("a video track in " + file, format);
        MediaCodec codec = MediaCodec.createByCodecName(
                softwareDecoder(format.getString(MediaFormat.KEY_MIME)));
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        codec.configure(format, null, null, 0);
        codec.start();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        try {
            while (true) {
                if (!inputDone) {
                    int in = codec.dequeueInputBuffer(TIMEOUT_US);
                    if (in >= 0) {
                        ByteBuffer buffer = codec.getInputBuffer(in);
                        int size = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(in, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(in, 0, size, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }
                int out = codec.dequeueOutputBuffer(info, TIMEOUT_US);
                if (out < 0) {
                    continue;
                }
                if (info.size > 0) {
                    Image image = codec.getOutputImage(out);
                    assertNotNull(image);
                    points.add(balloons(image));
                    image.close();
                }
                codec.releaseOutputBuffer(out, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            }
        } finally {
            codec.stop();
            codec.release();
            extractor.release();
        }
        Motion motion = new Motion();
        motion.frames = points.size();
        double shake = 0;
        double roll = 0;
        for (int i = 1; i < points.size() - 1; i++) {
            double[] a = points.get(i - 1);
            double[] b = points.get(i);
            double[] c = points.get(i + 1);
            double dx = c[0] - 2 * b[0] + a[0];
            double dy = c[1] - 2 * b[1] + a[1];
            shake += dx * dx + dy * dy;
            double turn = c[2] - 2 * b[2] + a[2];
            roll += turn * turn;
        }
        int count = Math.max(1, points.size() - 2);
        motion.shake = Math.sqrt(shake / count);
        motion.roll = Math.sqrt(roll / count);
        int quarter = points.size() / 4;
        double[] second = new double[2];
        double[] third = new double[2];
        for (int i = 0; i < quarter; i++) {
            for (int k = 0; k < 2; k++) {
                second[k] += points.get(quarter + i)[k] / quarter;
                third[k] += points.get(2 * quarter + i)[k] / quarter;
            }
        }
        motion.pan = Math.hypot(third[0] - second[0], third[1] - second[1]);
        return motion;
    }

    /**
     * A software decoder for a type, which decodes in this process on every emulator, where some
     * emulators' own decoders do not.
     */
    @NonNull
    private static String softwareDecoder(@NonNull String mime) {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .getCodecInfos()) {
            if (info.isEncoder() || !(info.getName().startsWith("c2.android.")
                    || info.getName().startsWith("OMX.google."))) {
                continue;
            }
            for (String type : info.getSupportedTypes()) {
                if (type.equalsIgnoreCase(mime)) {
                    return info.getName();
                }
            }
        }
        throw new AssertionError("No software decoder for " + mime);
    }

    /**
     * Where the balloons are in a decoded frame, by their colour: {the middle between them x,
     * y, the angle of the line from the magenta one to the green one}.
     */
    @NonNull
    private static double[] balloons(@NonNull Image image) {
        Rect crop = image.getCropRect();
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer u = planes[1].getBuffer();
        ByteBuffer v = planes[2].getBuffer();
        double[] magenta = new double[3];
        double[] green = new double[3];
        for (int y = 0; y < crop.height() / 2; y++) {
            for (int x = 0; x < crop.width() / 2; x++) {
                int cb = (u.get((crop.top / 2 + y) * planes[1].getRowStride()
                        + (crop.left / 2 + x) * planes[1].getPixelStride()) & 0xFF) - 128;
                int cr = (v.get((crop.top / 2 + y) * planes[2].getRowStride()
                        + (crop.left / 2 + x) * planes[2].getPixelStride()) & 0xFF) - 128;
                double[] into = cb > 25 && cr > 50 ? magenta : cb < -15 && cr < -45 ? green
                        : null;
                if (into != null) {
                    into[0] += 2 * x + 1;
                    into[1] += 2 * y + 1;
                    into[2]++;
                }
            }
        }
        assertTrue("both balloons in sight: " + magenta[2] + ", " + green[2],
                magenta[2] > 50 && green[2] > 50);
        double mx = magenta[0] / magenta[2];
        double my = magenta[1] / magenta[2];
        double gx = green[0] / green[2];
        double gy = green[1] / green[2];
        return new double[] {(mx + gx) / 2, (my + gy) / 2, Math.atan2(gy - my, gx - mx)};
    }
}
