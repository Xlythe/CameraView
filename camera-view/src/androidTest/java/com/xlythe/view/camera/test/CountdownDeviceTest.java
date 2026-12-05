package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.MediaMetadataRetriever;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CountdownAccess;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.io.IOException;
import java.text.NumberFormat;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A delayed picture and recording on a real camera: counted down on screen, taken when the count
 * ends and not before, and cancelled by a tap, by the activity being recreated, or by stopping a
 * recording that has not started.
 *
 * <p>Everything is timed on the main thread, where the count runs, from the moment the capture
 * is asked for: each second the listener hears, the number on screen once that second's tick is
 * over, and when the camera is first seen recording. A slow emulator can hold the main thread for
 * a second or more, and a system dialog can cover the screen; neither changes what these record.
 * Captures are asked for and stopped by posting to the view rather than through the scenario,
 * which first waits for the main thread to go idle, and a running count and preview can hold that
 * off until the count is over. One check reads the screen, for a number: the test layout
 * draws the count in magenta, which no emulator scene has, so the number is found by its colour
 * whatever the camera shows behind it.</p>
 */
@RunWith(Parameterized.class)
public final class CountdownDeviceTest {
    private static final String TAG = "CountdownTest";

    private static final long TIMEOUT_SECONDS = 30;

    /** Long enough for the preview to settle before anything is compared. */
    private static final long SETTLE_MILLIS = 1_500;

    /** How long after a number appears the screen is read: past its fade-in, near its brightest. */
    private static final long NUMBER_SHOWN_MILLIS = 200;

    /**
     * How long the screen is read again for a number that isn't there yet: the whole count. The
     * first count in a process draws its first frame late, while the text's shaders are made: one
     * to two seconds on a software-rendered API 28 emulator, against 30 to 110 ms on a Pixel 6
     * Pro, where a later count's first frame takes under 10 ms.
     */
    private static final long NUMBER_DEADLINE_MILLIS = 3_000;

    /**
     * How much more of the middle of the preview is in the count's colour once the number shows
     * than before it. A number covers about a tenth of it; the scene, none.
     */
    private static final float NUMBER_SHARE = 0.03f;

    /** How often the main thread looks at whether the camera is recording. */
    private static final long RECORDING_POLL_MILLIS = 20;

    /**
     * How far a second's report may stray from the clock. The count reads the clock just before
     * it tells the listener, which reads it again, so only a pause between the two, such as a
     * garbage collection, separates them; a wrong second would be out by a whole one.
     */
    private static final long REPORT_SLACK_MILLIS = 250;

    /** How long a recording may run on past its stop as the encoder drains, in ms. */
    private static final long DRAIN_SLACK_MILLIS = 500;

    /** The seconds in the last stretch of a count, every one of which is shown. */
    private static final int SHOWN_EVERY_SECOND_FROM = 10;

    /** Before the last stretch, a count shows the seconds that are a multiple of this. */
    private static final int SHOWN_EVERY = 5;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
    );

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend this run of the tests drives. */
    private final CameraView.Backend backend;

    public CountdownDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /**
     * Three seconds: the listener hears 3, 2 and 1, each is shown, the count reaches the screen,
     * and the picture is exposed once the count ends, not before.
     */
    @Test
    public void aDelayedPictureIsTakenWhenTheCountEnds() throws Exception {
        File file = temporaryFile(".jpg");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            // Nothing may stand over the preview while it is read.
            DeviceState.awaitInputFocus(scenario);
            Thread.sleep(SETTLE_MILLIS);
            float sceneShare = numberColorShare(ShownFrames.onScreen(camera));
            Count count = new Count(camera);
            AtomicLong shutterAt = new AtomicLong();
            AtomicReference<File> captured = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            long askedAt = ask(camera, view -> {
                view.setCaptureDelay(3_000);
                view.setOnCountdownListener(count);
                view.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onShutter() {
                        shutterAt.set(SystemClock.uptimeMillis());
                    }

                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File saved) {
                        captured.set(saved);
                        done.countDown();
                    }

                    @Override public void onFailure() {
                        done.countDown();
                    }
                });
                view.takePicture(file);
            });
            sleepUntil(askedAt + NUMBER_SHOWN_MILLIS);
            long readAt = SystemClock.uptimeMillis();
            Bitmap counting = ShownFrames.onScreen(camera);
            float numberShare = numberColorShare(counting);
            while (numberShare - sceneShare < NUMBER_SHARE
                    && SystemClock.uptimeMillis() < askedAt + NUMBER_DEADLINE_MILLIS) {
                counting.recycle();
                readAt = SystemClock.uptimeMillis();
                counting = ShownFrames.onScreen(camera);
                numberShare = numberColorShare(counting);
            }
            ShownFrames.save(counting, label("picture-count"));
            Log.i(TAG, String.format(Locale.US, "%s: %.3f of the middle in the count's colour"
                    + " before the count, %.3f with a number showing, read %d ms in", backend,
                    sceneShare, numberShare, readAt - askedAt));
            assertTrue("no number was drawn over the preview",
                    numberShare - sceneShare >= NUMBER_SHARE);

            assertTrue("the picture never arrived", done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertNotNull("the picture failed", captured.get());
            count.assertCountedDownFrom(3_000, askedAt);
            count.assertShownAsDue();
            long waited = shutterAt.get() - askedAt;
            Log.i(TAG, backend + " picture exposed " + waited + " ms after it was asked for");
            // Where a backend reports no shutter, the file arriving after the count will do.
            assertTrue("the picture was taken " + waited + " ms in, before the count ended",
                    shutterAt.get() == 0 || waited >= 3_000);
        }
    }

    /**
     * Fifteen seconds: the listener hears every second, and the count shows 15, then nothing
     * new until 10, then every second to 1.
     */
    @Test
    public void aLongDelayShowsEveryFiveSeconds() throws Exception {
        File file = temporaryFile(".jpg");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            Count count = new Count(camera);
            AtomicLong takenAt = new AtomicLong();
            CountDownLatch done = new CountDownLatch(1);
            long askedAt = ask(camera, view -> {
                view.setCaptureDelay(15_000);
                view.setOnCountdownListener(count);
                view.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File saved) {
                        takenAt.compareAndSet(0, SystemClock.uptimeMillis());
                        done.countDown();
                    }

                    @Override public void onFailure() {
                        takenAt.compareAndSet(0, SystemClock.uptimeMillis());
                        done.countDown();
                    }
                });
                view.takePicture(file);
            });

            assertTrue("the picture never arrived", done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            count.assertCountedDownFrom(15_000, askedAt);
            count.assertShownAsDue();
            // The rule above, said for the seconds the old screen-reading test looked at.
            assertEquals("15 shows first", format(15), count.shownAfter(15));
            assertShownIfHeard(count, 12, format(15));
            assertShownIfHeard(count, 10, format(10));
            assertTrue("the picture arrived " + (takenAt.get() - askedAt) + " ms in",
                    takenAt.get() - askedAt >= 15_000);
        }
    }

    /** A tap on the preview mid-count cancels it: the listener hears, and nothing is taken. */
    @Test
    public void aTapCancelsTheCount() throws Exception {
        File file = temporaryFile(".jpg");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            Count count = new Count(camera);
            AtomicBoolean taken = new AtomicBoolean();
            ask(camera, view -> {
                view.setCaptureDelay(3_000);
                view.setOnImageCapturedListener(listener(taken));
                view.setOnCountdownListener(count);
                view.takePicture(file);
            });
            Thread.sleep(1_200);
            camera.post(() -> tap(camera));
            Thread.sleep(3_000);
            assertEquals(1, count.cancelled.get());
            assertTrue("a cancelled count took a picture", !taken.get());
        }
    }

    /**
     * Recreating the activity mid-count, as rotating it does, closes the view, which cancels the
     * count: nothing is taken by the view that went.
     */
    @Test
    public void recreatingTheActivityCancelsTheCount() throws Exception {
        File file = temporaryFile(".jpg");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            AtomicReference<Activity> first = new AtomicReference<>();
            scenario.onActivity(first::set);
            Count count = new Count(camera);
            AtomicBoolean taken = new AtomicBoolean();
            ask(camera, view -> {
                view.setCaptureDelay(3_000);
                view.setOnImageCapturedListener(listener(taken));
                view.setOnCountdownListener(count);
                view.takePicture(file);
            });
            Thread.sleep(1_000);
            // Recreated as a rotation recreates it, straight away, rather than through the
            // scenario, which would wait for the main thread to go idle.
            camera.post(() -> first.get().recreate());
            Thread.sleep(4_000);
            AtomicLong delay = new AtomicLong(-1);
            scenario.onActivity(activity -> delay.set(activity.getCameraView().getCaptureDelay()));
            assertEquals(1, count.cancelled.get());
            assertTrue("the view that went still took its picture", !taken.get());
            assertEquals("the delay survives the recreation", 3_000, delay.get());
        }
    }

    /**
     * A delayed recording starts when its count ends, not before, and holds nothing from before
     * then; stopping one still counting cancels it.
     */
    @Test
    public void aDelayedRecordingStartsWhenTheCountEnds() throws Exception {
        DeviceState.assumeTheBackendCanRecord(backend);
        File file = temporaryFile(".mp4");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            Count count = new Count(camera);
            Recording recording = new Recording(camera);
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<File> recorded = new AtomicReference<>();
            long askedAt = ask(camera, view -> {
                view.setCaptureDelay(2_000);
                view.setOnCountdownListener(count);
                view.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                    @Override public void onVideoConfirmation() {}

                    @Override public void onVideoCaptured(File saved) {
                        recorded.set(saved);
                        done.countDown();
                    }

                    @Override public void onFailure() {
                        done.countDown();
                    }
                });
                view.startRecording(file);
                recording.watch();
            });
            long countEndsAt = askedAt + 2_000;

            long startedAt = recording.awaitStart(TIMEOUT_SECONDS);
            assertTrue("recording did not start when the count ended", startedAt != 0);
            Log.i(TAG, backend + " recording first seen " + (startedAt - askedAt)
                    + " ms after it was asked for, last seen not recording at "
                    + (recording.lastStoppedAt - askedAt) + " ms");
            assertTrue("recording was under way " + (startedAt - askedAt)
                    + " ms in, before the count ended", startedAt >= countEndsAt);
            // A second and a half of recording, then stopped.
            Thread.sleep(1_500);
            AtomicLong stoppedAt = new AtomicLong();
            camera.post(() -> {
                recording.stop();
                stoppedAt.set(SystemClock.uptimeMillis());
                camera.stopRecording();
            });
            assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            Assume.assumeTrue("this device's encoder produced no video",
                    recorded.get() != null && file.length() > 0);
            count.assertCountedDownFrom(2_000, askedAt);
            count.assertShownAsDue();
            // The file holds what the camera recorded, from when it really started.
            long duration = durationOf(file);
            long sinceTheCount = stoppedAt.get() - countEndsAt;
            Log.i(TAG, backend + " recorded " + duration + " ms in the " + sinceTheCount
                    + " ms between the count ending and the stop");
            assertTrue("the recording holds " + duration + " ms, more than the " + sinceTheCount
                            + " ms from the count's end to the stop",
                    duration <= sinceTheCount + DRAIN_SLACK_MILLIS);

            // Stopped before it starts, it is cancelled.
            Count cancelledCount = new Count(camera);
            Recording cancelledRecording = new Recording(camera);
            ask(camera, view -> {
                view.setOnCountdownListener(cancelledCount);
                view.startRecording(file);
                view.stopRecording();
                cancelledRecording.watch();
            });
            Thread.sleep(2_500);
            camera.post(cancelledRecording::stop);
            assertEquals(1, cancelledCount.cancelled.get());
            assertEquals("a cancelled recording started", 0, cancelledRecording.startedAt);
        }
    }

    /** Something done to the view on the main thread. */
    private interface ViewAction {
        void run(@NonNull CameraView view);
    }

    /**
     * Runs an action on the main thread as soon as it is free, rather than once it has gone idle,
     * and returns when it ran, in {@link SystemClock#uptimeMillis()}.
     */
    private static long ask(@NonNull CameraView camera, @NonNull ViewAction action)
            throws InterruptedException {
        AtomicLong at = new AtomicLong();
        CountDownLatch ran = new CountDownLatch(1);
        camera.post(() -> {
            at.set(SystemClock.uptimeMillis());
            action.run(camera);
            ran.countDown();
        });
        assertTrue("the main thread never ran the request",
                ran.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        return at.get();
    }

    /** Checks the number on screen after a second, where that second was heard at all. */
    private static void assertShownIfHeard(@NonNull Count count, int seconds,
            @NonNull String expected) {
        String shown = count.shownAfter(seconds);
        if (shown == null) {
            Log.w(TAG, seconds + " went unheard behind a busy main thread");
            return;
        }
        assertEquals("on screen after " + seconds + " seconds left", expected, shown);
    }

    /**
     * What a count did, heard on the main thread: each second the listener heard, when, and the
     * number on screen once that second's tick was over.
     */
    private static final class Count implements CameraView.OnCountdownListener {
        /** The view counting. */
        private final CameraView view;
        /** The main thread, where the count runs. */
        private final Handler main = new Handler(Looper.getMainLooper());
        /** Each time left the listener heard, in ms. */
        final List<Long> remaining = new CopyOnWriteArrayList<>();
        /** When each of {@link #remaining} was heard. */
        final List<Long> heardAt = new CopyOnWriteArrayList<>();
        /** The number on screen once each of {@link #remaining}'s ticks was over, or "null". */
        final List<String> shown = new CopyOnWriteArrayList<>();
        /** How many times the count was cancelled. */
        final AtomicInteger cancelled = new AtomicInteger();

        Count(@NonNull CameraView view) {
            this.view = view;
        }

        @Override
        public void onCountdown(long remainingMillis) {
            remaining.add(remainingMillis);
            heardAt.add(SystemClock.uptimeMillis());
            // A tick tells the listener first and shows its number after, so the number is read
            // the moment the tick is over, before anything else runs.
            main.postAtFrontOfQueue(() -> shown.add(String.valueOf(
                    CountdownAccess.shownNumber(view))));
        }

        @Override
        public void onCountdownCancelled() {
            cancelled.incrementAndGet();
        }

        /**
         * The count started at the delay, and every second heard was true to the clock and fewer
         * than the one before. A main thread held up for over a second can leave a second
         * unheard, which is no fault of the count's, so a gap is logged rather than failed.
         */
        void assertCountedDownFrom(long delayMillis, long askedAt) {
            Log.i(TAG, "heard " + remaining + ", showing " + shown);
            assertFalse("the listener heard nothing", remaining.isEmpty());
            assertEquals("the count starts at the delay", secondsOf(delayMillis),
                    secondsOf(remaining.get(0)));
            int previous = secondsOf(delayMillis) + 1;
            for (int i = 0; i < remaining.size(); i++) {
                long left = remaining.get(i);
                long elapsed = heardAt.get(i) - askedAt;
                assertTrue("heard " + left + " ms left " + elapsed + " ms into a "
                                + delayMillis + " ms count",
                        Math.abs(left + elapsed - delayMillis) <= REPORT_SLACK_MILLIS);
                int seconds = secondsOf(left);
                assertTrue("heard " + seconds + " after " + previous, seconds < previous);
                if (seconds < previous - 1) {
                    Log.w(TAG, "seconds between " + previous + " and " + seconds
                            + " went unheard behind a busy main thread");
                }
                previous = seconds;
            }
        }

        /**
         * Each second heard put its number on screen if it is one shown, the first always, and
         * otherwise left the number before it.
         */
        void assertShownAsDue() {
            assertEquals("a number was read for each second heard", remaining.size(),
                    shown.size());
            String before = String.valueOf((Object) null);
            for (int i = 0; i < remaining.size(); i++) {
                int seconds = secondsOf(remaining.get(i));
                boolean due = i == 0 || seconds <= SHOWN_EVERY_SECOND_FROM
                        || seconds % SHOWN_EVERY == 0;
                String expected = due ? format(seconds) : before;
                assertEquals("on screen after " + seconds + " seconds left", expected,
                        shown.get(i));
                before = shown.get(i);
            }
        }

        /**
         * The number on screen once the second with this many seconds left was over, or null if
         * that second went unheard.
         */
        @Nullable
        String shownAfter(int seconds) {
            for (int i = 0; i < remaining.size(); i++) {
                if (secondsOf(remaining.get(i)) == seconds) {
                    return shown.get(i);
                }
            }
            return null;
        }
    }

    /**
     * Watches, on the main thread, whether the camera is recording: when it was last seen not
     * recording, and when first seen recording.
     */
    private static final class Recording implements Runnable {
        /** The view recording. */
        private final CameraView view;
        /** The main thread, where it is watched. */
        private final Handler main = new Handler(Looper.getMainLooper());
        /** When the camera was last seen not recording, before it was first seen recording. */
        volatile long lastStoppedAt;
        /** When the camera was first seen recording, or 0 while it has not been. */
        volatile long startedAt;
        /** Whether watching is over. */
        private volatile boolean stopped;

        Recording(@NonNull CameraView view) {
            this.view = view;
        }

        /** Starts watching. Main thread only. */
        void watch() {
            run();
        }

        /** Stops watching. Main thread only. */
        void stop() {
            stopped = true;
            main.removeCallbacks(this);
        }

        @Override
        public void run() {
            if (stopped) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (startedAt == 0) {
                if (view.isRecording()) {
                    startedAt = now;
                } else {
                    lastStoppedAt = now;
                }
            }
            main.postDelayed(this, RECORDING_POLL_MILLIS);
        }

        /** When the camera was first seen recording, or 0 if it was not within the timeout. */
        long awaitStart(long timeoutSeconds) throws InterruptedException {
            long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(timeoutSeconds);
            while (startedAt == 0 && SystemClock.uptimeMillis() < deadline) {
                Thread.sleep(RECORDING_POLL_MILLIS);
            }
            return startedAt;
        }
    }

    @NonNull
    private static CameraView.OnImageCapturedListener listener(@NonNull AtomicBoolean taken) {
        return new CameraView.OnImageCapturedListener() {
            @Override public void onImageConfirmation() {}

            @Override public void onShutter() {
                taken.set(true);
            }

            @Override public void onImageCaptured(File saved) {
                taken.set(true);
            }

            @Override public void onFailure() {
                taken.set(true);
            }
        };
    }

    /** A tap in the middle of the view, as a finger gives it. */
    private static void tap(@NonNull CameraView view) {
        long now = SystemClock.uptimeMillis();
        float x = view.getWidth() / 2f;
        float y = view.getHeight() / 2f;
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        MotionEvent up = MotionEvent.obtain(now, now + 60, MotionEvent.ACTION_UP, x, y, 0);
        view.dispatchTouchEvent(down);
        view.dispatchTouchEvent(up);
        down.recycle();
        up.recycle();
    }

    /** The whole seconds the count shows for a time left, rounded up as it rounds them. */
    private static int secondsOf(long remainingMillis) {
        return (int) ((remainingMillis + 999) / 1000);
    }

    /** A number of seconds as the count draws it, formatted for the locale. */
    @NonNull
    private static String format(int seconds) {
        return NumberFormat.getIntegerInstance().format(seconds);
    }

    /** Sleeps until a moment in {@link SystemClock#uptimeMillis()}, if it has not passed. */
    private static void sleepUntil(long uptimeMillis) throws InterruptedException {
        long wait = uptimeMillis - SystemClock.uptimeMillis();
        if (wait > 0) {
            Thread.sleep(wait);
        }
    }

    /** A video's length, as its file gives it, in ms. */
    private static long durationOf(@NonNull File file) throws IOException {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            String duration = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION);
            assertNotNull("the video gives no duration", duration);
            return Long.parseLong(duration);
        } finally {
            retriever.release();
        }
    }

    /**
     * The share of the middle of a frame in the count's colour, magenta, as the test layout sets
     * it. Drawn near its brightest, the number keeps red and blue high and green low over any
     * scene.
     */
    private static float numberColorShare(@NonNull Bitmap frame) {
        int width = frame.getWidth();
        int height = frame.getHeight();
        int coloured = 0;
        int counted = 0;
        for (int y = height * 2 / 5; y < height * 3 / 5; y += 4) {
            for (int x = width / 3; x < width * 2 / 3; x += 4) {
                int pixel = frame.getPixel(x, y);
                if (Color.red(pixel) > 160 && Color.blue(pixel) > 160
                        && Color.green(pixel) < 110) {
                    coloured++;
                }
                counted++;
            }
        }
        return coloured / (float) counted;
    }

    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
            DeviceState.turnTheFlashOff(camera);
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
        assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertNotNull(held.get());
        return held.get();
    }

    @NonNull
    private static File temporaryFile(@NonNull String suffix) throws IOException {
        return File.createTempFile("countdown", suffix,
                ApplicationProvider.getApplicationContext().getCacheDir());
    }

    @NonNull
    private String label(@NonNull String what) {
        return (backend + "-" + what).toLowerCase(Locale.US);
    }
}
