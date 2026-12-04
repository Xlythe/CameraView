package com.xlythe.view.camera.test;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Starting and stopping a recording leaves the preview where it was.
 *
 * <p>Each backend rebuilds its camera session to record, and the new session may crop its stream
 * differently. The test compares what is on screen before the recording, during it and after it,
 * by finding the zoom and shift that best line one screenshot up with the other, and reports how
 * far that moves a corner of the view, in pixels. It also samples the view's transform on every
 * frame across the switch, which says whether a change that does happen is a snap or a glide.</p>
 *
 * <p>Every screenshot waits for the session it is meant to show to draw, and for its exposure to
 * settle, rather than for a time: an emulator on a shared CI runner can take seconds to rebuild a
 * session, and a new session starts metering from scratch. One drawn overexposed, with most of
 * the frame clipped white, cannot be lined up with anything.</p>
 *
 * <p>Each comparison is between moments rather than single screenshots, a few screenshots
 * averaged, because the emulator's camera shakes its scene like a hand on every frame, by up to
 * about a fifth of one of the scene's blocks each way: tens of pixels on a phone's screen. Two
 * screenshots of the same session can be that far apart, which is past the return limit; the
 * averages of several taken at uneven intervals are not. A crop the library changed moves every
 * screenshot alike, and shows as before.</p>
 */
@RunWith(Parameterized.class)
public final class SteadyModeSwitchDeviceTest {
    private static final String TAG = "SteadyModeSwitch";

    private static final long TIMEOUT_SECONDS = 30;

    /** Long enough for exposure and white balance to settle before anything is compared. */
    private static final long SETTLE_MILLIS = 2_500;

    /** The height of the 4:3 view over its width. */
    private static final float FOUR_BY_THREE = 4f / 3f;

    /** How far a crop may differ and be held, as a fraction of the view's half-diagonal. */
    private static final float HOLD_LIMIT = 0.05f;

    /**
     * How far the preview may be from where it was framed once the recording is over, as a
     * fraction of the view's half-diagonal: two screenshots of one still scene, which match to
     * within the search's step.
     */
    private static final float RETURN_LIMIT = 0.02f;

    /** How many new frames show that the new session is drawing. */
    private static final int FRESH_FRAMES = 3;

    /** How long the transform must stay put to count as settled. */
    private static final long STEADY_MILLIS = 1_500;

    /**
     * How long each of the two stretches is whose average brightness is compared to decide that
     * the exposure has settled. Long enough to average out the flicker of the emulator's shaking
     * scene, which brings bright parts of it in and out of view a few times a second.
     */
    private static final long EXPOSURE_WINDOW_MILLIS = 1_000;

    /**
     * How far apart, out of 255, the two stretches' average brightness may be for the exposure to
     * count as settled. A session still metering moves it by tens of levels a second.
     */
    private static final double EXPOSURE_TOLERANCE = 3;

    /** How many screenshots make up a moment. */
    private static final int SHOTS = 6;

    /**
     * The longest pause between a moment's screenshots. Pauses of random length keep the
     * screenshots from falling in step with the scene's shake, which repeats a few times a second.
     */
    private static final long MAX_SHOT_GAP_MILLIS = 150;

    @Parameterized.Parameters(name = "{0} {1}")
    public static Collection<Object[]> parameters() {
        List<Object[]> parameters = new ArrayList<>();
        for (CameraView.Backend backend : Arrays.asList(CameraView.Backend.CAMERA2,
                CameraView.Backend.CAMERA_X, CameraView.Backend.LEGACY)) {
            parameters.add(new Object[] {backend, "full"});
            parameters.add(new Object[] {backend, "4:3"});
        }
        return parameters;
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
    );

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;
    private final String shape;

    public SteadyModeSwitchDeviceTest(CameraView.Backend backend, String shape) {
        this.backend = backend;
        this.shape = shape;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeTheBackendCanRecord(backend);
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void recordingLeavesThePreviewWhereItWas() throws Exception {
        File file = File.createTempFile("steady", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        TransformSampler sampler = new TransformSampler();
        Moment still;
        Moment before;
        Moment during;
        Moment after;
        long startedAt;
        long stoppedAt;
        float[] recorded;
        int steps;
        float halfDiagonal;
        float change;
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CountDownLatch opened = new CountDownLatch(1);
            CountDownLatch captured = new CountDownLatch(1);
            AtomicReference<CameraView> held = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                held.set(camera);
                layOut(camera);
                // The back camera by default; -e steady_lens front for a device whose back camera
                // faces a table, where a dark frame shows nothing either way.
                if ("front".equals(InstrumentationRegistry.getArguments().getString("steady_lens"))) {
                    camera.setLensFacing(CameraView.LensFacing.FRONT);
                }
                DeviceState.turnTheFlashOff(camera);
                camera.setShutterSoundEnabled(false);
                camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                    @Override public void onVideoConfirmation() {}

                    @Override public void onVideoCaptured(File saved) {
                        captured.countDown();
                    }

                    @Override public void onFailure() {
                        captured.countDown();
                    }
                });
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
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
            assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                    opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            CameraView camera = held.get();
            assertNotNull(camera);
            Thread.sleep(SETTLE_MILLIS);
            waitForSteadyExposure(camera, "opened");
            // A moment to measure how far the scene moves on its own before anything changes.
            still = Moment.of(camera);
            Thread.sleep(SETTLE_MILLIS);

            scenario.onActivity(activity -> sampler.start(activity.getCameraView()));
            float[] framed = sampler.latest();
            waitForSteadyExposure(camera, "before");
            before = Moment.of(camera);
            startedAt = SystemClock.uptimeMillis();
            scenario.onActivity(activity -> activity.getCameraView().startRecording(file));
            // A backend says it is recording before its new session is built, but writes nothing
            // until that session streams to the recorder.
            waitUntil(() -> file.length() > 0 || !camera.isRecording());
            waitForFreshFrames(camera);
            sampler.waitUntilSteady();
            waitForSteadyExposure(camera, "recording");
            during = Moment.of(camera);
            recorded = sampler.latest();
            stoppedAt = SystemClock.uptimeMillis();
            scenario.onActivity(activity -> activity.getCameraView().stopRecording());
            assertTrue("the recording never reported",
                    captured.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // The recording's session is gone once it reports, but until the next one draws, the
            // screen still shows the recording's last frame.
            waitForFreshFrames(camera);
            // Back where it was framed, which a slow emulator can take seconds over.
            waitUntil(() -> Arrays.equals(sampler.current(), framed));
            sampler.waitUntilSteady();
            waitForSteadyExposure(camera, "after");
            after = Moment.of(camera);
            steps = sampler.stepsBetween(startedAt, stoppedAt);
            scenario.onActivity(activity -> {
                sampler.stop();
                activity.getCameraView().close();
            });
            halfDiagonal = (float) Math.hypot(camera.getWidth(), camera.getHeight()) / 2f;
            change = displacement(framed, recorded, camera.getWidth(), camera.getHeight());
        }
        boolean animated = animatorsRun();

        save(before.first, "before");
        save(during.first, "during");
        save(after.first, "after");
        Zoom toVideo = Zoom.between(before, during);
        Zoom back = Zoom.between(before, after);
        Log.i(TAG, String.format(Locale.US, "%s %s view %dx%d: to video %s; back %s;"
                        + " the transform moved the corners %.1f px in %d steps, animators %s",
                backend, shape, before.first.getWidth(), before.first.getHeight(), toVideo, back,
                change, steps, animated ? "on" : "off"));
        sampler.report(startedAt, stoppedAt);

        // A camera facing a table or a wall sees too little to line two screenshots up by, and
        // is judged by its transform alone, which was waited on to come back above.
        // A scene that moves on its own, as the emulator's pre-29 fake camera shakes like a hand,
        // can't be lined up to within the limit even when nothing changes, and is judged the same way.
        Zoom drift = Zoom.between(still, before);
        if (!Zoom.hasDetail(before.first)) {
            Log.i(TAG, "The scene is too plain to compare screenshots of");
        } else if (DeviceState.isEmulator() && Build.VERSION.SDK_INT < 29) {
            // The fake camera before 29 shakes at random, so one quiet baseline proves nothing.
            Log.i(TAG, "The pre-29 emulator's camera shakes, so screenshots aren't compared");
        } else if (drift.cornerPixels() > RETURN_LIMIT * halfDiagonal) {
            Log.i(TAG, "The scene moves on its own (" + drift + "), so screenshots aren't compared");
        } else {
            assertTrue("the preview did not come back to where it was framed: " + back,
                    back.cornerPixels() <= RETURN_LIMIT * halfDiagonal);
        }
        if (animated) {
            // A change of crop past the hold limit is glided, which leaves at least one transform
            // between where the preview was and where it went; within it, nothing moves.
            assertTrue(String.format(Locale.US, "the preview snapped %.1f px", change),
                    change <= HOLD_LIMIT * halfDiagonal || steps >= 2);
        } else {
            // With animations off, as Gradle's managed devices run, the preview goes straight to
            // the new crop: one step, or none within the hold limit.
            assertTrue(String.format(Locale.US,
                            "the preview moved %.1f px in %d steps with animations off",
                            change, steps),
                    steps <= 1);
        }
    }

    /**
     * Whether animators run at all, which a test runner can turn off. The preview glides only
     * when they do.
     */
    private static boolean animatorsRun() {
        if (Build.VERSION.SDK_INT >= 33) {
            return ValueAnimator.getDurationScale() > 0f;
        }
        if (Build.VERSION.SDK_INT >= 26) {
            return ValueAnimator.areAnimatorsEnabled();
        }
        // Older platforms can't say, and the preview glides there regardless.
        return true;
    }

    /** Waits for a condition the main thread decides, for as long as a slow emulator needs. */
    private static void waitUntil(@NonNull Condition condition) throws InterruptedException {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        boolean[] met = new boolean[1];
        while (SystemClock.uptimeMillis() < deadline) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(
                    () -> met[0] = condition.isMet());
            if (met[0]) {
                return;
            }
            Thread.sleep(100);
        }
    }

    /**
     * Waits for the preview to show a few new frames, which after a switch come from the new
     * session: by then its transform has been set.
     */
    private static void waitForFreshFrames(@NonNull CameraView camera)
            throws InterruptedException {
        long[] last = new long[1];
        int[] fresh = new int[1];
        waitUntil(() -> {
            SurfaceTexture texture = camera.asTextureView().getSurfaceTexture();
            long timestamp = texture == null ? 0 : texture.getTimestamp();
            if (timestamp != last[0]) {
                last[0] = timestamp;
                fresh[0]++;
            }
            return fresh[0] > FRESH_FRAMES;
        });
    }

    /**
     * Waits for the preview's brightness to stop changing, which a session that has just started
     * takes a second or two to do while it meters the scene: until the average brightness over the
     * last stretch matches the stretch before it.
     */
    private static void waitForSteadyExposure(@NonNull CameraView camera, @NonNull String moment)
            throws InterruptedException {
        long startedAt = SystemClock.uptimeMillis();
        long deadline = startedAt + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        List<Long> times = new ArrayList<>();
        List<Double> means = new ArrayList<>();
        while (SystemClock.uptimeMillis() < deadline) {
            Bitmap shot = ShownFrames.onScreen(camera);
            long now = SystemClock.uptimeMillis();
            times.add(now);
            means.add(Moment.meanBrightness(shot));
            shot.recycle();
            if (now - startedAt >= 2 * EXPOSURE_WINDOW_MILLIS) {
                double latest = average(times, means, now - EXPOSURE_WINDOW_MILLIS, now);
                double previous = average(times, means, now - 2 * EXPOSURE_WINDOW_MILLIS,
                        now - EXPOSURE_WINDOW_MILLIS);
                if (Math.abs(latest - previous) <= EXPOSURE_TOLERANCE) {
                    Log.i(TAG, String.format(Locale.US, "Exposure %s settled at %.1f after %d ms",
                            moment, latest, now - startedAt));
                    return;
                }
            }
            Thread.sleep(100);
        }
        Log.i(TAG, "Exposure " + moment + " never settled: " + means);
    }

    /** The average of the readings taken after one time, up to and including another. */
    private static double average(@NonNull List<Long> times, @NonNull List<Double> readings,
            long after, long until) {
        double sum = 0;
        int count = 0;
        for (int i = 0; i < times.size(); i++) {
            if (times.get(i) > after && times.get(i) <= until) {
                sum += readings.get(i);
                count++;
            }
        }
        return count == 0 ? Double.NaN : sum / count;
    }

    /** Something to wait for. */
    private interface Condition {
        boolean isMet();
    }

    /** How far going from one transform to another moves a corner of the view. */
    private static float displacement(@NonNull float[] from, @NonNull float[] to,
            int width, int height) {
        Matrix fromMatrix = new Matrix();
        fromMatrix.setValues(from);
        Matrix toMatrix = new Matrix();
        toMatrix.setValues(to);
        Matrix change = new Matrix();
        if (!fromMatrix.invert(change)) {
            return Float.POSITIVE_INFINITY;
        }
        change.postConcat(toMatrix);
        float[] corners = {0, 0, width, 0, 0, height, width, height};
        float[] moved = corners.clone();
        change.mapPoints(moved);
        float furthest = 0f;
        for (int i = 0; i < corners.length; i += 2) {
            furthest = Math.max(furthest,
                    (float) Math.hypot(moved[i] - corners[i], moved[i + 1] - corners[i + 1]));
        }
        return furthest;
    }

    /** Keeps a screenshot where adb can pull it, for the record. */
    private void save(@NonNull Bitmap bitmap, @NonNull String moment) {
        File directory = new File(ApplicationProvider.getApplicationContext()
                .getExternalFilesDir(null), "steady");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            return;
        }
        File file = new File(directory,
                backend + "_" + shape.replace(':', 'x') + "_" + moment + ".png");
        try (FileOutputStream out = new FileOutputStream(file)) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (IOException error) {
            Log.w(TAG, "Unable to save " + file, error);
        }
    }

    /** Lays the view out full screen, or 4:3 across the middle of it. */
    private void layOut(@NonNull CameraView camera) {
        if (!"4:3".equals(shape)) {
            return;
        }
        int width = camera.getResources().getDisplayMetrics().widthPixels;
        ViewGroup.LayoutParams params = camera.getLayoutParams();
        params.width = width;
        params.height = Math.round(width * FOUR_BY_THREE);
        if (params instanceof FrameLayout.LayoutParams) {
            ((FrameLayout.LayoutParams) params).gravity = Gravity.CENTER;
        }
        camera.setLayoutParams(params);
    }

    /** The transform the preview was drawn with on each frame, with when. */
    private static final class TransformSampler implements Choreographer.FrameCallback {
        private final List<Long> times = new ArrayList<>();
        private final List<float[]> values = new ArrayList<>();
        private TextureView view;
        private boolean running;

        void start(@NonNull CameraView camera) {
            view = camera.asTextureView();
            running = true;
            Choreographer.getInstance().postFrameCallback(this);
        }

        void stop() {
            running = false;
        }

        /** The transform on screen, read from the test's thread. */
        @NonNull
        float[] latest() {
            float[][] latest = new float[1][];
            InstrumentationRegistry.getInstrumentation().runOnMainSync(
                    () -> latest[0] = current());
            return latest[0];
        }

        /** The transform on screen, read on the main thread. */
        @NonNull
        float[] current() {
            float[] matrix = new float[9];
            view.getTransform(new Matrix()).getValues(matrix);
            return matrix;
        }

        /** Waits until the transform has not changed for a while. */
        void waitUntilSteady() throws InterruptedException {
            long deadline = SystemClock.uptimeMillis()
                    + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
            while (SystemClock.uptimeMillis() < deadline) {
                long[] last = new long[1];
                InstrumentationRegistry.getInstrumentation().runOnMainSync(
                        () -> last[0] = times.isEmpty() ? 0 : times.get(times.size() - 1));
                if (SystemClock.uptimeMillis() - last[0] >= STEADY_MILLIS) {
                    return;
                }
                Thread.sleep(100);
            }
        }

        /** How many times the transform changed between two moments. */
        int stepsBetween(long from, long to) {
            int[] steps = new int[1];
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                for (long time : times) {
                    if (time > from && time <= to) {
                        steps[0]++;
                    }
                }
            });
            return steps[0];
        }

        @Override
        public void doFrame(long frameTimeNanos) {
            if (!running) {
                return;
            }
            float[] matrix = new float[9];
            view.getTransform(new Matrix()).getValues(matrix);
            if (values.isEmpty() || !Arrays.equals(values.get(values.size() - 1), matrix)) {
                times.add(SystemClock.uptimeMillis());
                values.add(matrix);
            }
            Choreographer.getInstance().postFrameCallback(this);
        }

        void report(long startedAt, long stoppedAt) {
            for (int i = 0; i < values.size(); i++) {
                Log.i(TAG, String.format(Locale.US, "transform at %+d ms (stop %+d ms): %s",
                        times.get(i) - startedAt, times.get(i) - stoppedAt,
                        Arrays.toString(values.get(i))));
            }
        }
    }

    /**
     * What the view showed over a moment: a few screenshots, each reduced to its brightness,
     * averaged. The first is kept whole, for the record and to judge the scene's detail by.
     */
    static final class Moment {
        /** The first screenshot, whole. */
        final Bitmap first;

        /** The average brightness, brought to a common mean and spread, at the reduced size. */
        final float[] luma;

        /** The reduced width and height of {@link #luma}. */
        final int width;
        final int height;

        private Moment(@NonNull Bitmap first, @NonNull float[] luma, int width, int height) {
            this.first = first;
            this.luma = luma;
            this.width = width;
            this.height = height;
        }

        /** Takes the screenshots. */
        @NonNull
        static Moment of(@NonNull CameraView camera) throws InterruptedException {
            Random gaps = new Random();
            Bitmap first = ShownFrames.onScreen(camera);
            int width = first.getWidth() / Zoom.REDUCTION;
            int height = first.getHeight() / Zoom.REDUCTION;
            float[] sum = Zoom.luma(first, width, height);
            for (int i = 1; i < SHOTS; i++) {
                Thread.sleep(gaps.nextInt((int) MAX_SHOT_GAP_MILLIS + 1));
                Bitmap shot = ShownFrames.onScreen(camera);
                float[] luma = Zoom.luma(shot, width, height);
                shot.recycle();
                for (int j = 0; j < sum.length; j++) {
                    sum[j] += luma[j];
                }
            }
            for (int j = 0; j < sum.length; j++) {
                sum[j] /= SHOTS;
            }
            return new Moment(first, sum, width, height);
        }

        /** The mean brightness of a screenshot, out of 255. */
        static double meanBrightness(@NonNull Bitmap frame) {
            int width = frame.getWidth() / Zoom.REDUCTION;
            int height = frame.getHeight() / Zoom.REDUCTION;
            Bitmap small = Bitmap.createScaledBitmap(frame, width, height, true);
            double sum = 0;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int pixel = small.getPixel(x, y);
                    sum += 0.299 * Color.red(pixel) + 0.587 * Color.green(pixel)
                            + 0.114 * Color.blue(pixel);
                }
            }
            return sum / (width * height);
        }
    }

    /** The zoom about the centre, and the shift after it, that best maps one moment on another. */
    static final class Zoom {
        /** Each frame is reduced by this much before being compared. */
        static final int REDUCTION = 6;

        /** The spread of brightness, out of 255, below which a frame is too plain to compare. */
        private static final double MIN_DETAIL = 8;

        final float scale;
        final float dx;
        final float dy;
        final int width;
        final int height;
        final double error;

        private Zoom(float scale, float dx, float dy, int width, int height, double error) {
            this.scale = scale;
            this.dx = dx;
            this.dy = dy;
            this.width = width;
            this.height = height;
            this.error = error;
        }

        /** How far the move takes a corner of the view, in pixels: the most anything moves. */
        float cornerPixels() {
            float halfWidth = width / 2f;
            float halfHeight = height / 2f;
            float x = Math.abs((scale - 1f) * halfWidth) + Math.abs(dx);
            float y = Math.abs((scale - 1f) * halfHeight) + Math.abs(dy);
            return (float) Math.hypot(x, y);
        }

        @NonNull
        @Override
        public String toString() {
            return String.format(Locale.US, "scale %.3f shift (%.1f, %.1f) px, corner moves %.1f px"
                    + " (error %.1f)", scale, dx, dy, cornerPixels(), error);
        }

        /** Whether a frame has enough in it to be lined up with another. */
        static boolean hasDetail(@NonNull Bitmap frame) {
            int width = frame.getWidth() / REDUCTION;
            int height = frame.getHeight() / REDUCTION;
            Bitmap small = Bitmap.createScaledBitmap(frame, width, height, true);
            double sum = 0;
            double squares = 0;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int pixel = small.getPixel(x, y);
                    double luma = 0.299 * Color.red(pixel) + 0.587 * Color.green(pixel)
                            + 0.114 * Color.blue(pixel);
                    sum += luma;
                    squares += luma * luma;
                }
            }
            double mean = sum / (width * height);
            double deviation = Math.sqrt(Math.max(squares / (width * height) - mean * mean, 0));
            return deviation >= MIN_DETAIL;
        }

        /** Searches zoom first, with no shift, then the shift at that zoom. */
        @NonNull
        static Zoom between(@NonNull Moment from, @NonNull Moment to) {
            if (from.width != to.width || from.height != to.height) {
                throw new AssertionError("the view changed size between screenshots");
            }
            int width = from.width;
            int height = from.height;
            float[] a = from.luma;
            float[] b = to.luma;
            float bestScale = 1f;
            double best = Double.MAX_VALUE;
            for (int step = -120; step <= 180; step++) {
                float scale = 1f + step * 0.0025f;
                double error = error(a, b, width, height, scale, 0, 0);
                if (error < best) {
                    best = error;
                    bestScale = scale;
                }
            }
            int bestX = 0;
            int bestY = 0;
            for (int y = -8; y <= 8; y++) {
                for (int x = -8; x <= 8; x++) {
                    double error = error(a, b, width, height, bestScale, x, y);
                    if (error < best) {
                        best = error;
                        bestX = x;
                        bestY = y;
                    }
                }
            }
            return new Zoom(bestScale, bestX * REDUCTION, bestY * REDUCTION,
                    width * REDUCTION, height * REDUCTION, best);
        }

        /**
         * Mean absolute difference between {@code to} and {@code from} zoomed by {@code scale}
         * about the centre and shifted, over the middle of the frame both cover.
         */
        private static double error(float[] from, float[] to, int width, int height,
                float scale, int dx, int dy) {
            float centreX = width / 2f;
            float centreY = height / 2f;
            double sum = 0;
            int count = 0;
            for (int y = height / 8; y < height * 7 / 8; y++) {
                for (int x = width / 8; x < width * 7 / 8; x++) {
                    // Where this pixel of the new frame was in the old one.
                    int sx = Math.round(centreX + (x - dx - centreX) / scale);
                    int sy = Math.round(centreY + (y - dy - centreY) / scale);
                    if (sx < 0 || sy < 0 || sx >= width || sy >= height) {
                        continue;
                    }
                    sum += Math.abs(to[y * width + x] - from[sy * width + sx]);
                    count++;
                }
            }
            return count == 0 ? Double.MAX_VALUE : sum / count;
        }

        @NonNull
        static float[] luma(@NonNull Bitmap bitmap, int width, int height) {
            Bitmap small = Bitmap.createScaledBitmap(bitmap, width, height, true);
            float[] luma = new float[width * height];
            double sum = 0;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int pixel = small.getPixel(x, y);
                    luma[y * width + x] = 0.299f * Color.red(pixel) + 0.587f * Color.green(pixel)
                            + 0.114f * Color.blue(pixel);
                    sum += luma[y * width + x];
                }
            }
            // Brought to a common mean and spread, because a recording's session meters
            // differently, and a change of exposure is not a change of crop.
            float mean = (float) (sum / luma.length);
            double variance = 0;
            for (float value : luma) {
                variance += (value - mean) * (value - mean);
            }
            float deviation = (float) Math.max(Math.sqrt(variance / luma.length), 1e-3);
            for (int i = 0; i < luma.length; i++) {
                luma[i] = (luma[i] - mean) / deviation * 100f;
            }
            return luma;
        }
    }
}
