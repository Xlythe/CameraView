package com.xlythe.view.camera.test;

import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Debug;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.google.android.gms.tasks.Tasks;
import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.ByteBufferExtractor;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.framework.image.MediaImageBuilder;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.core.Delegate;
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.segmentation.Segmentation;
import com.google.mlkit.vision.segmentation.SegmentationMask;
import com.google.mlkit.vision.segmentation.Segmenter;
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.MediaPipeModels;
import com.xlythe.view.camera.UprightFrames;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Times the selfie segmenter background replacement uses, ML Kit's, against MediaPipe's image
 * segmenter with Google's {@code selfie_segmenter.tflite}, on this device, for the record in
 * #94. It asserts only that each ran; the numbers are logged under {@value #TAG}.
 *
 * <p>The model is not in the repository. Push it to this test app's external files directory
 * first; without it the test is skipped. The timed pictures are drawn, not photographed, so the
 * timings say nothing of how good either mask is; the masks are compared on MediaPipe's sample
 * photo of people, {@code segmentation_input_rotation0.jpg}, pushed beside the model. Pictures
 * pushed beside it as {@code segbench-NAME.png} have both masks written to {@code segbench-out},
 * for the host to score against their true outlines, and {@link #memoryOfOneSegmenter} measures
 * what one segmenter costs in memory, in a process of its own.</p>
 */
public final class SegmenterBenchmarkDeviceTest {
    /** The log tag the timings are under. */
    private static final String TAG = "SegmenterBenchmark";
    /** Frames run before timing starts, while each model warms up. */
    private static final int WARM_UP = 10;
    /** Frames timed. */
    private static final int TIMED = 100;
    /** How long each model reads the camera's frames in the live comparison. */
    private static final long LIVE_MILLIS = 10_000;
    /** How the pictures to score are named, beside the model: segbench-NAME.png. */
    private static final String PICTURE_PREFIX = "segbench-";
    /** How long the camera is given to open. */
    private static final long TIMEOUT_SECONDS = 30;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void assumeTheModel() {
        Assume.assumeTrue("MediaPipe needs API 24", MediaPipeModels.isAvailable(
                "com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter"));
        Assume.assumeTrue("push selfie_segmenter.tflite to " + model(), model().isFile());
    }

    /** Each segmenter on the same drawn pictures, at the size the camera's frames are capped to. */
    @Test
    public void bothSegmentersOnTheSamePictures() throws Exception {
        List<Bitmap> pictures = pictures(480, 640, 8);
        long[] mlKit = timeMlKit(pictures);
        long[] cpu = timeMediaPipe(pictures, Delegate.CPU);
        long[] gpu = null;
        try {
            gpu = timeMediaPipe(pictures, Delegate.GPU);
        } catch (RuntimeException error) {
            Log.w(TAG, "MediaPipe's GPU delegate would not run here", error);
        }
        Log.i(TAG, "pictures 480x640: ML Kit " + summary(mlKit) + "; MediaPipe CPU "
                + summary(cpu) + "; MediaPipe GPU " + (gpu == null ? "unavailable"
                : summary(gpu)));
        assertTrue(mlKit.length == TIMED && cpu.length == TIMED);
    }

    /**
     * Each segmenter on the camera's own frames, as background replacement feeds it: ML Kit reads
     * the YUV frame, MediaPipe a bitmap converted from it, which is timed with it.
     */
    @Test
    public void bothSegmentersOnTheCamerasFrames() throws Exception {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeYuvBuffersWork();
        Segmenter mlKit = Segmentation.getClient(new SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).build());
        ImageSegmenter mediaPipe = mediaPipe(Delegate.CPU);
        List<Long> mlKitTimes = Collections.synchronizedList(new ArrayList<>());
        List<Long> mediaPipeTimes = Collections.synchronizedList(new ArrayList<>());
        List<Long> directTimes = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<RuntimeException> directError = new AtomicReference<>();
        long[] lastMillis = {0};
        try {
            run(frame -> {
                long start = SystemClock.elapsedRealtimeNanos();
                try {
                    Tasks.await(mlKit.process(InputImage.fromMediaImage(frame.getImage(),
                            frame.getRotationDegrees())));
                } catch (InterruptedException stopping) {
                    // The stream stopping interrupts a frame still being segmented; it isn't timed.
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception error) {
                    throw new AssertionError(error);
                }
                mlKitTimes.add(SystemClock.elapsedRealtimeNanos() - start);
            });
            run(frame -> {
                long start = SystemClock.elapsedRealtimeNanos();
                Bitmap upright = UprightFrames.toBitmap(frame.getImage(),
                        frame.getRotationDegrees(), 640);
                lastMillis[0] = Math.max(frame.getImage().getTimestamp() / 1_000_000L,
                        lastMillis[0] + 1);
                mediaPipe.segmentForVideo(new BitmapImageBuilder(upright).build(),
                        lastMillis[0]);
                mediaPipeTimes.add(SystemClock.elapsedRealtimeNanos() - start);
            });
            // MediaPipe handed the camera's YUV image itself, with no conversion of ours.
            run(frame -> {
                if (directError.get() != null) {
                    return;
                }
                long start = SystemClock.elapsedRealtimeNanos();
                lastMillis[0] = Math.max(frame.getImage().getTimestamp() / 1_000_000L,
                        lastMillis[0] + 1);
                try {
                    mediaPipe.segmentForVideo(new MediaImageBuilder(frame.getImage()).build(),
                            ImageProcessingOptions.builder()
                                    .setRotationDegrees(frame.getRotationDegrees()).build(),
                            lastMillis[0]);
                    directTimes.add(SystemClock.elapsedRealtimeNanos() - start);
                } catch (RuntimeException error) {
                    directError.set(error);
                }
            });
        } finally {
            mlKit.close();
            mediaPipe.close();
        }
        Log.i(TAG, "camera frames: ML Kit " + summary(toArray(mlKitTimes)) + " over "
                + mlKitTimes.size() + " frames; MediaPipe CPU with conversion "
                + summary(toArray(mediaPipeTimes)) + " over " + mediaPipeTimes.size()
                + " frames; MediaPipe CPU from the YUV image " + (directError.get() != null
                ? "refused: " + directError.get() : summary(toArray(directTimes)) + " over "
                + directTimes.size() + " frames"));
        assertTrue(!mlKitTimes.isEmpty() && !mediaPipeTimes.isEmpty());
    }

    /**
     * How far the two masks agree on a photo of real people, MediaPipe's own sample of riders on
     * a horse: each one's share of the photo taken as people, and the intersection over union
     * of the two at a confidence of a half. Neither is scored against a true outline.
     */
    @Test
    public void bothMasksOnAPhotoOfPeople() throws Exception {
        File photo = file("segmentation_input_rotation0.jpg");
        Assume.assumeTrue("push segmentation_input_rotation0.jpg to " + photo, photo.isFile());
        Bitmap picture = BitmapFactory.decodeFile(photo.getPath());
        int width = picture.getWidth();
        int height = picture.getHeight();

        Segmenter mlKit = Segmentation.getClient(new SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build());
        boolean[] fromMlKit;
        try {
            SegmentationMask mask =
                    Tasks.await(mlKit.process(InputImage.fromBitmap(picture, 0)));
            FloatBuffer values = mask.getBuffer().duplicate().order(ByteOrder.nativeOrder())
                    .asFloatBuffer();
            fromMlKit = threshold(values, mask.getWidth(), mask.getHeight(), width, height);
        } finally {
            mlKit.close();
        }

        ImageSegmenter mediaPipe = mediaPipe(Delegate.CPU);
        boolean[] fromMediaPipe;
        try {
            MPImage mask = mediaPipe.segmentForVideo(new BitmapImageBuilder(picture).build(), 1)
                    .confidenceMasks().get().get(0);
            FloatBuffer values = ByteBufferExtractor.extract(mask).duplicate()
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            fromMediaPipe = threshold(values, mask.getWidth(), mask.getHeight(), width, height);
        } finally {
            mediaPipe.close();
        }

        int both = 0;
        int either = 0;
        int mlKitCount = 0;
        int mediaPipeCount = 0;
        for (int i = 0; i < fromMlKit.length; i++) {
            if (fromMlKit[i]) mlKitCount++;
            if (fromMediaPipe[i]) mediaPipeCount++;
            if (fromMlKit[i] && fromMediaPipe[i]) both++;
            if (fromMlKit[i] || fromMediaPipe[i]) either++;
        }
        float iou = either == 0 ? 1f : (float) both / either;
        Log.i(TAG, String.format(Locale.US, "people photo %dx%d: ML Kit takes %.1f%%, MediaPipe"
                        + " %.1f%%, intersection over union %.3f", width, height,
                100f * mlKitCount / fromMlKit.length, 100f * mediaPipeCount / fromMlKit.length,
                iou));
        assertTrue("both found someone", mlKitCount > 0 && mediaPipeCount > 0);
    }

    /**
     * Each segmenter's confidence mask on every picture pushed to segbench-in, written to
     * segbench-out as raw floats for the host to score against the pictures' true outlines.
     * ML Kit runs in its single-picture mode and MediaPipe in its picture mode, as a still is
     * segmented. Each picture's time is logged too.
     */
    @Test
    public void masksOfPicturesForScoring() throws Exception {
        // Beside the model, in the directory the app made: a directory the shell made is one the
        // app can read files from by name but not list.
        File in = model().getParentFile();
        File[] pictures = in == null ? null : in.listFiles((dir, name) ->
                name.startsWith(PICTURE_PREFIX) && name.endsWith(".png"));
        Assume.assumeTrue("push " + PICTURE_PREFIX + "*.png to " + in,
                pictures != null && pictures.length > 0);
        Arrays.sort(pictures);
        File out = file("segbench-out");
        assertTrue(out.isDirectory() || out.mkdirs());

        Segmenter mlKit = Segmentation.getClient(new SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build());
        ImageSegmenter mediaPipe = ImageSegmenter.createFromOptions(
                ApplicationProvider.getApplicationContext(),
                ImageSegmenter.ImageSegmenterOptions.builder()
                        .setBaseOptions(BaseOptions.builder()
                                .setModelAssetBuffer(MediaPipeModels.direct(readModel()))
                                .setDelegate(Delegate.CPU)
                                .build())
                        .setRunningMode(RunningMode.IMAGE)
                        .setOutputConfidenceMasks(true)
                        .setOutputCategoryMask(false)
                        .build());
        try {
            for (File picture : pictures) {
                Bitmap bitmap = BitmapFactory.decodeFile(picture.getPath());
                String name = picture.getName().substring(PICTURE_PREFIX.length())
                        .replace(".png", "");
                // Each runs once unseen, so the time logged is a warm one.
                Tasks.await(mlKit.process(InputImage.fromBitmap(bitmap, 0)));
                long start = SystemClock.elapsedRealtimeNanos();
                SegmentationMask fromMlKit =
                        Tasks.await(mlKit.process(InputImage.fromBitmap(bitmap, 0)));
                long mlKitNanos = SystemClock.elapsedRealtimeNanos() - start;
                write(new File(out, name + "-mlkit.f32"), fromMlKit.getWidth(),
                        fromMlKit.getHeight(), fromMlKit.getBuffer());

                MPImage image = new BitmapImageBuilder(bitmap).build();
                mediaPipe.segment(image);
                start = SystemClock.elapsedRealtimeNanos();
                MPImage fromMediaPipe = mediaPipe.segment(image).confidenceMasks().get().get(0);
                long mediaPipeNanos = SystemClock.elapsedRealtimeNanos() - start;
                write(new File(out, name + "-mediapipe.f32"), fromMediaPipe.getWidth(),
                        fromMediaPipe.getHeight(), ByteBufferExtractor.extract(fromMediaPipe));
                Log.i(TAG, String.format(Locale.US, "picture %s %dx%d: ML Kit %.1f ms (mask %dx%d),"
                                + " MediaPipe %.1f ms (mask %dx%d)", name, bitmap.getWidth(),
                        bitmap.getHeight(), mlKitNanos / 1e6, fromMlKit.getWidth(),
                        fromMlKit.getHeight(), mediaPipeNanos / 1e6, fromMediaPipe.getWidth(),
                        fromMediaPipe.getHeight()));
            }
        } finally {
            mlKit.close();
            mediaPipe.close();
        }
    }

    /**
     * What one segmenter costs in memory: the process's proportional set size and native heap
     * before it is made, once it has run 100 frames, and at the most it reached between. Run
     * each in a process of its own (the {@code segmenter} argument: mlkit, mediapipe-cpu or
     * mediapipe-gpu), so that one's libraries and caches don't count against the other.
     */
    @Test
    public void memoryOfOneSegmenter() throws Exception {
        String which = InstrumentationRegistry.getArguments().getString("segmenter");
        Assume.assumeTrue("say which segmenter, with -e segmenter", which != null);
        List<Bitmap> pictures = pictures(480, 640, 8);
        Runtime.getRuntime().gc();
        SystemClock.sleep(500);
        long[] before = memory();
        long[] peak = before.clone();
        AutoCloseable segmenter;
        Runnable step;
        int[] index = {0};
        if (which.equals("mlkit")) {
            Segmenter mlKit = Segmentation.getClient(new SelfieSegmenterOptions.Builder()
                    .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).build());
            segmenter = mlKit::close;
            step = () -> {
                try {
                    Tasks.await(mlKit.process(InputImage.fromBitmap(
                            pictures.get(index[0] % pictures.size()), 0)));
                } catch (Exception error) {
                    throw new AssertionError(error);
                }
            };
        } else {
            ImageSegmenter mediaPipe = mediaPipe(which.endsWith("gpu") ? Delegate.GPU
                    : Delegate.CPU);
            segmenter = mediaPipe::close;
            step = () -> mediaPipe.segmentForVideo(new BitmapImageBuilder(
                    pictures.get(index[0] % pictures.size())).build(), index[0] + 1);
        }
        long[] loaded = memory();
        try {
            for (index[0] = 0; index[0] < TIMED; index[0]++) {
                step.run();
                if (index[0] % 10 == 9) {
                    long[] now = memory();
                    peak[0] = Math.max(peak[0], now[0]);
                    peak[1] = Math.max(peak[1], now[1]);
                }
            }
        } finally {
            long[] ran = memory();
            segmenter.close();
            Log.i(TAG, String.format(Locale.US, "memory %s: PSS %d KB before, +%d KB made,"
                            + " +%d KB after %d frames (peak +%d KB); native heap +%d KB made,"
                            + " +%d KB after (peak +%d KB)", which, before[0],
                    loaded[0] - before[0], ran[0] - before[0], TIMED, peak[0] - before[0],
                    (loaded[1] - before[1]) / 1024, (ran[1] - before[1]) / 1024,
                    (peak[1] - before[1]) / 1024));
        }
    }

    /** The process's proportional set size in KB, and its native heap in bytes. */
    @NonNull
    private static long[] memory() {
        Debug.MemoryInfo info = new Debug.MemoryInfo();
        Debug.getMemoryInfo(info);
        return new long[] {info.getTotalPss(), Debug.getNativeHeapAllocatedSize()};
    }

    /** A mask as its width and height, then its floats, little-endian. */
    private static void write(@NonNull File file, int width, int height,
            @NonNull ByteBuffer values) throws IOException {
        FloatBuffer floats = values.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer();
        ByteBuffer out = ByteBuffer.allocate(8 + 4 * width * height)
                .order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(width).putInt(height);
        for (int i = 0; i < width * height; i++) {
            out.putFloat(floats.get(i));
        }
        try (FileOutputStream stream = new FileOutputStream(file)) {
            stream.write(out.array());
        }
    }

    /** A mask of any size read onto the photo's pixels, nearest sample, at a half. */
    @NonNull
    private static boolean[] threshold(@NonNull FloatBuffer values, int maskWidth,
            int maskHeight, int width, int height) {
        boolean[] taken = new boolean[width * height];
        for (int y = 0; y < height; y++) {
            int my = Math.min(maskHeight - 1, y * maskHeight / height);
            for (int x = 0; x < width; x++) {
                int mx = Math.min(maskWidth - 1, x * maskWidth / width);
                taken[y * width + x] = values.get(my * maskWidth + mx) >= 0.5f;
            }
        }
        return taken;
    }

    @NonNull
    private static File file(@NonNull String name) {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(null);
        return new File(directory == null ? context.getFilesDir() : directory, name);
    }

    /** Opens the camera, hands its frames to the analyzer for a while, and closes it. */
    private static void run(@NonNull FrameStream.Analyzer analyzer) throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CountDownLatch opened = new CountDownLatch(1);
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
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
            assertTrue("the camera did not open", opened.await(TIMEOUT_SECONDS,
                    TimeUnit.SECONDS));
            AtomicBoolean started = new AtomicBoolean();
            scenario.onActivity(activity -> started.set(activity.getCameraView()
                    .startFrameAnalysis(analyzer,
                            new FrameStream.Params().setMaxSize(new Size(640, 640)))));
            assertTrue(started.get());
            Thread.sleep(LIVE_MILLIS);
            scenario.onActivity(activity -> {
                activity.getCameraView().stopFrameAnalysis();
                activity.getCameraView().close();
            });
        }
    }

    @NonNull
    private static long[] timeMlKit(@NonNull List<Bitmap> pictures) throws Exception {
        Segmenter segmenter = Segmentation.getClient(new SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).build());
        try {
            long[] times = new long[TIMED];
            for (int i = 0; i < WARM_UP + TIMED; i++) {
                Bitmap picture = pictures.get(i % pictures.size());
                long start = SystemClock.elapsedRealtimeNanos();
                Tasks.await(segmenter.process(InputImage.fromBitmap(picture, 0)));
                if (i >= WARM_UP) {
                    times[i - WARM_UP] = SystemClock.elapsedRealtimeNanos() - start;
                }
            }
            return times;
        } finally {
            segmenter.close();
        }
    }

    @NonNull
    private static long[] timeMediaPipe(@NonNull List<Bitmap> pictures,
            @NonNull Delegate delegate) {
        ImageSegmenter segmenter = mediaPipe(delegate);
        try {
            long[] times = new long[TIMED];
            for (int i = 0; i < WARM_UP + TIMED; i++) {
                MPImage image = new BitmapImageBuilder(pictures.get(i % pictures.size())).build();
                long start = SystemClock.elapsedRealtimeNanos();
                segmenter.segmentForVideo(image, i + 1);
                if (i >= WARM_UP) {
                    times[i - WARM_UP] = SystemClock.elapsedRealtimeNanos() - start;
                }
            }
            return times;
        } finally {
            segmenter.close();
        }
    }

    @NonNull
    private static ImageSegmenter mediaPipe(@NonNull Delegate delegate) {
        return ImageSegmenter.createFromOptions(ApplicationProvider.getApplicationContext(),
                ImageSegmenter.ImageSegmenterOptions.builder()
                        .setBaseOptions(BaseOptions.builder()
                                .setModelAssetBuffer(MediaPipeModels.direct(readModel()))
                                .setDelegate(delegate)
                                .build())
                        .setRunningMode(RunningMode.VIDEO)
                        .setOutputConfidenceMasks(true)
                        .setOutputCategoryMask(false)
                        .build());
    }

    @NonNull
    private static byte[] readModel() {
        try {
            return MediaPipeModels.read(ApplicationProvider.getApplicationContext(), model(),
                    "unused");
        } catch (IOException error) {
            throw new AssertionError(error);
        }
    }

    /** Drawn pictures, each a figure of a head and shoulders on a busy background. */
    @NonNull
    private static List<Bitmap> pictures(int width, int height, int count) {
        List<Bitmap> pictures = new ArrayList<>();
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        for (int i = 0; i < count; i++) {
            Bitmap picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(picture);
            canvas.drawColor(Color.rgb(40 + i * 20, 120, 200 - i * 15));
            paint.setColor(Color.rgb(220, 180, 150));
            canvas.drawCircle(width / 2f + i * 4, height * 0.35f, width * 0.15f, paint);
            paint.setColor(Color.rgb(30, 30, 90));
            canvas.drawRect(width * 0.25f + i * 4, height * 0.5f, width * 0.75f + i * 4, height,
                    paint);
            pictures.add(picture);
        }
        return pictures;
    }

    @NonNull
    private static String summary(@NonNull long[] nanos) {
        if (nanos.length == 0) {
            return "no frames";
        }
        long[] sorted = nanos.clone();
        Arrays.sort(sorted);
        return String.format(Locale.US, "median %.1f ms, p90 %.1f ms",
                sorted[sorted.length / 2] / 1e6, sorted[(int) (sorted.length * 0.9)] / 1e6);
    }

    @NonNull
    private static long[] toArray(@NonNull List<Long> list) {
        synchronized (list) {
            long[] array = new long[list.size()];
            for (int i = 0; i < array.length; i++) {
                array[i] = list.get(i);
            }
            return array;
        }
    }

    /** Where the model is pushed: the test app's external files, which it reads unasked. */
    @NonNull
    private static File model() {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(null);
        return new File(directory == null ? context.getFilesDir() : directory,
                "selfie_segmenter.tflite");
    }
}
