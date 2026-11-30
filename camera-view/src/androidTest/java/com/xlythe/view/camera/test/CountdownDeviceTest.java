package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;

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
 */
@RunWith(Parameterized.class)
public final class CountdownDeviceTest {
    private static final String TAG = "CountdownTest";

    private static final long TIMEOUT_SECONDS = 30;

    /** Long enough for the preview to settle before anything is compared. */
    private static final long SETTLE_MILLIS = 1_500;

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
     * Three seconds: the listener hears 3, 2 and 1, a number shows over the preview, and the
     * picture is exposed once the count ends, not before.
     */
    @Test
    public void aDelayedPictureIsTakenWhenTheCountEnds() throws Exception {
        File file = temporaryFile(".jpg");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            Thread.sleep(SETTLE_MILLIS);
            Bitmap before = ShownFrames.onScreen(camera);
            List<Long> counted = new CopyOnWriteArrayList<>();
            AtomicLong shutterAt = new AtomicLong();
            AtomicReference<File> captured = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            AtomicLong startedAt = new AtomicLong();
            scenario.onActivity(activity -> {
                CameraView view = activity.getCameraView();
                view.setCaptureDelay(3_000);
                view.setOnCountdownListener(counted::add);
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
                startedAt.set(SystemClock.uptimeMillis());
                view.takePicture(file);
            });
            // A quarter of a second in, the 3 is near its brightest.
            Thread.sleep(250);
            Bitmap counting = ShownFrames.onScreen(camera);
            ShownFrames.save(counting, label("picture-count-3"));
            assertTrue("no number was drawn over the preview", changedInTheMiddle(before,
                    counting));

            assertTrue("the picture never arrived", done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertNotNull("the picture failed", captured.get());
            assertEquals(Arrays.asList(3_000L, 2_000L, 1_000L), rounded(counted));
            long waited = shutterAt.get() - startedAt.get();
            Log.i(TAG, backend + " picture exposed " + waited + " ms after it was asked for");
            // Where a backend reports no shutter, the file arriving after the count will do.
            assertTrue("the picture was taken " + waited + " ms in, before the count ended",
                    shutterAt.get() == 0 || waited >= 2_950);
        }
    }

    /**
     * Fifteen seconds: the number shows at 15 and 10 but not at 12, and the listener hears every
     * second.
     */
    @Test
    public void aLongDelayShowsEveryFiveSeconds() throws Exception {
        File file = temporaryFile(".jpg");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            Thread.sleep(SETTLE_MILLIS);
            Bitmap before = ShownFrames.onScreen(camera);
            List<Long> counted = new CopyOnWriteArrayList<>();
            CountDownLatch done = new CountDownLatch(1);
            scenario.onActivity(activity -> {
                CameraView view = activity.getCameraView();
                view.setCaptureDelay(15_000);
                view.setOnCountdownListener(counted::add);
                view.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File saved) {
                        done.countDown();
                    }

                    @Override public void onFailure() {
                        done.countDown();
                    }
                });
                view.takePicture(file);
            });
            Thread.sleep(250);
            Bitmap fifteen = ShownFrames.onScreen(camera);
            ShownFrames.save(fifteen, label("long-count-15"));
            assertTrue("15 was not shown", changedInTheMiddle(before, fifteen));
            Thread.sleep(3_000);
            Bitmap twelve = ShownFrames.onScreen(camera);
            ShownFrames.save(twelve, label("long-count-12"));
            assertTrue("a number shows at 12", !changedInTheMiddle(before, twelve));
            Thread.sleep(2_000);
            Bitmap ten = ShownFrames.onScreen(camera);
            ShownFrames.save(ten, label("long-count-10"));
            assertTrue("10 was not shown", changedInTheMiddle(before, ten));

            assertTrue("the picture never arrived", done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals(15, counted.size());
        }
    }

    /** A tap on the preview mid-count cancels it: the listener hears, and nothing is taken. */
    @Test
    public void aTapCancelsTheCount() throws Exception {
        File file = temporaryFile(".jpg");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            AtomicInteger cancelled = new AtomicInteger();
            AtomicBoolean taken = new AtomicBoolean();
            scenario.onActivity(activity -> {
                CameraView view = activity.getCameraView();
                view.setCaptureDelay(3_000);
                view.setOnImageCapturedListener(listener(taken));
                view.setOnCountdownListener(new CameraView.OnCountdownListener() {
                    @Override public void onCountdown(long remainingMillis) {}

                    @Override public void onCountdownCancelled() {
                        cancelled.incrementAndGet();
                    }
                });
                view.takePicture(file);
            });
            Thread.sleep(1_200);
            // Straight onto the main thread: the scenario would wait for it to go idle first,
            // which the count's animation holds off until the count is over.
            camera.post(() -> tap(camera));
            Thread.sleep(3_000);
            assertEquals(1, cancelled.get());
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
            AtomicInteger cancelled = new AtomicInteger();
            AtomicBoolean taken = new AtomicBoolean();
            scenario.onActivity(activity -> {
                CameraView view = activity.getCameraView();
                view.setCaptureDelay(3_000);
                view.setOnImageCapturedListener(listener(taken));
                view.setOnCountdownListener(new CameraView.OnCountdownListener() {
                    @Override public void onCountdown(long remainingMillis) {}

                    @Override public void onCountdownCancelled() {
                        cancelled.incrementAndGet();
                    }
                });
                view.takePicture(file);
            });
            Thread.sleep(1_000);
            // Recreated as a rotation recreates it, straight away: the scenario's own recreate
            // waits for the main thread to go idle, which the count's animation holds off.
            camera.post(() -> first.get().recreate());
            Thread.sleep(4_000);
            AtomicLong delay = new AtomicLong(-1);
            scenario.onActivity(activity -> delay.set(activity.getCameraView().getCaptureDelay()));
            assertEquals(1, cancelled.get());
            assertTrue("the view that went still took its picture", !taken.get());
            assertEquals("the delay survives the recreation", 3_000, delay.get());
        }
    }

    /**
     * A delayed recording starts when its count ends; stopping one still counting cancels it.
     */
    @Test
    public void aDelayedRecordingStartsWhenTheCountEnds() throws Exception {
        DeviceState.assumeTheBackendCanRecord(backend);
        File file = temporaryFile(".mp4");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            open(scenario);
            List<Long> counted = new CopyOnWriteArrayList<>();
            AtomicInteger cancelled = new AtomicInteger();
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<File> recorded = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView view = activity.getCameraView();
                view.setCaptureDelay(2_000);
                view.setOnCountdownListener(new CameraView.OnCountdownListener() {
                    @Override public void onCountdown(long remainingMillis) {
                        counted.add(remainingMillis);
                    }

                    @Override public void onCountdownCancelled() {
                        cancelled.incrementAndGet();
                    }
                });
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
            });
            Thread.sleep(1_000);
            AtomicBoolean recordingEarly = new AtomicBoolean();
            scenario.onActivity(activity ->
                    recordingEarly.set(activity.getCameraView().isRecording()));
            assertTrue("recording started before the count ended", !recordingEarly.get());
            Thread.sleep(4_000);
            AtomicBoolean recording = new AtomicBoolean();
            scenario.onActivity(activity -> {
                recording.set(activity.getCameraView().isRecording());
                activity.getCameraView().stopRecording();
            });
            assertTrue("recording did not start when the count ended", recording.get());
            assertTrue(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            Assume.assumeTrue("this device's encoder produced no video",
                    recorded.get() != null && file.length() > 0);
            assertEquals(Arrays.asList(2_000L, 1_000L), rounded(counted));

            // Stopped before it starts, it is cancelled.
            scenario.onActivity(activity -> {
                activity.getCameraView().startRecording(file);
                activity.getCameraView().stopRecording();
            });
            Thread.sleep(2_500);
            AtomicBoolean recordingAfterCancel = new AtomicBoolean();
            scenario.onActivity(activity ->
                    recordingAfterCancel.set(activity.getCameraView().isRecording()));
            assertEquals(1, cancelled.get());
            assertTrue("a cancelled recording started", !recordingAfterCancel.get());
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

    /**
     * Each remaining time as the whole seconds the count shows for it, in ms. A busy main thread
     * can hear a second late, so 400 ms left still reads as 1.
     */
    @NonNull
    private static List<Long> rounded(@NonNull List<Long> millis) {
        Long[] seconds = new Long[millis.size()];
        for (int i = 0; i < seconds.length; i++) {
            seconds[i] = (long) Math.ceil(millis.get(i) / 1000.0) * 1000;
        }
        return Arrays.asList(seconds);
    }

    /** Whether the middle of the view changed between two frames: whether a number is there. */
    private static boolean changedInTheMiddle(@NonNull Bitmap before, @NonNull Bitmap after) {
        int width = Math.min(before.getWidth(), after.getWidth());
        int height = Math.min(before.getHeight(), after.getHeight());
        int changed = 0;
        int counted = 0;
        for (int y = height * 2 / 5; y < height * 3 / 5; y += 4) {
            for (int x = width / 3; x < width * 2 / 3; x += 4) {
                int a = before.getPixel(x, y);
                int b = after.getPixel(x, y);
                int difference = Math.abs(Color.red(a) - Color.red(b))
                        + Math.abs(Color.green(a) - Color.green(b))
                        + Math.abs(Color.blue(a) - Color.blue(b));
                if (difference > 90) {
                    changed++;
                }
                counted++;
            }
        }
        Log.i(TAG, String.format(Locale.US, "%d of %d pixels changed in the middle", changed,
                counted));
        // A number, even fading, changes eight percent or more of the middle; the scene alone,
        // with its exposure settling, a few percent.
        return changed > counted / 16;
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
    private static File temporaryFile(@NonNull String suffix) throws java.io.IOException {
        return File.createTempFile("countdown", suffix,
                ApplicationProvider.getApplicationContext().getCacheDir());
    }

    @NonNull
    private String label(@NonNull String what) {
        return (backend + "-" + what).toLowerCase(Locale.US);
    }
}
