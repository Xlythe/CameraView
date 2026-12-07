package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Printer;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FaceTracker;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.gl.BackgroundReplacer;
import com.xlythe.view.camera.gl.EffectAccess;
import com.xlythe.view.camera.gl.FaceMask;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Turning off a face mask, a background replacement or frame analysis hands the camera's own
 * frames back at once: the call returns without waiting for the model behind the effect to be
 * released, and the same effect started again straight after works.
 *
 * <p>Each effect is started with its real model and turned off once the model reads the camera's
 * frames, a few times in a row, and how long each call holds the main thread is logged, with
 * where the main thread was meanwhile, sampled every few milliseconds, and the longest the main
 * thread then spends on any one message in the second after, as on the work the call posted. The
 * face mask needs Google's {@code face_landmarker.task} pushed to this test app's external files
 * directory, as {@link FaceMaskDeviceTest} does, and is skipped without it.</p>
 */
@RunWith(Parameterized.class)
public final class EffectsOffDeviceTest {
    /** Both backends that draw frames and read them, the effects' only homes. */
    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X);
    }

    /** The backend under test. */
    @Parameterized.Parameter
    public CameraView.Backend backend;

    /** Every sampled place where turning an effect off waited for its frames or its model. */
    private final List<String> waitedAt = new ArrayList<>();

    /** The tag this logs under. */
    private static final String TAG = "EffectsOff";
    /** How long a camera is given to open. */
    private static final long TIMEOUT_SECONDS = 30;
    /** How long a model is given to load and read its first frame. */
    private static final long MODEL_WAIT_MILLIS = 20_000;
    /** How often a model is checked on while waiting for it. */
    private static final long POLL_MILLIS = 50;
    /** How many times each effect is turned on and off in a row. */
    private static final int ROUNDS = 3;
    /**
     * The longest turning an effect off may hold the main thread: long enough for CameraX to
     * drop the effect's stream, a rebind that takes up to about 110 ms on an emulator, and short
     * of waiting out a frame being read or a model being released, 300 to 500 ms there.
     */
    private static final long MAX_HOLD_MILLIS = 250;
    /**
     * How long after the call the main thread is watched for the work it posted, such as the
     * next session being built once the one before has stopped.
     */
    private static final long FOLLOW_UP_MILLIS = 1000;
    /**
     * Where the main thread would wait for an effect's frames or its model, joining the thread
     * that reads them or MediaPipe's graph winding down, or for the camera to flush the session
     * the effect's stream leaves, which Camera2 does on a thread of its own. No sample may find
     * it there.
     */
    private static final String[] WAITS = {"Thread.join", "TaskRunner.close",
            "Graph.waitUntilGraphDone", "abortCaptures", "ICameraDeviceUser$Stub$Proxy.flush"};
    /** How long the slow analyzer reads each frame, longer than any wait for it to notice. */
    private static final long SLOW_FRAME_MILLIS = 600;
    /** How often the main thread's stack is sampled while an effect is turned off. */
    private static final long SAMPLE_MILLIS = 5;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void useTheBackendUnderTest() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeYuvBuffersWork();
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void turningAFaceMaskOffReturnsAtOnce() throws Exception {
        Assume.assumeTrue("MediaPipe needs API 24 and tasks-vision", FaceTracker.isAvailable());
        Assume.assumeTrue("push face_landmarker.task to " + faceModel(), faceModel().isFile());
        List<Long> held = new ArrayList<>();
        withOpenCamera((scenario, camera) -> {
            for (int round = 0; round < ROUNDS; round++) {
                FaceMask mask = new FaceMask(Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888));
                mask.setModel(faceModel());
                AtomicBoolean applied = new AtomicBoolean();
                scenario.onActivity(activity ->
                        applied.set(activity.getCameraView().applyFaceMask(mask)));
                assertTrue("the mask would not go on in round " + round, applied.get());
                // The round before was let go of just now, so this one loads as that releases.
                assertTrue("the mask's model never read a frame in round " + round,
                        await(() -> EffectAccess.hasTrackedAFrame(mask)));
                held.add(timeOnMain("applyFaceMask(null)",
                        () -> camera.applyFaceMask(null)));
                AtomicBoolean showing = new AtomicBoolean(true);
                scenario.onActivity(activity ->
                        showing.set(activity.getCameraView().isShowingFaceMask()));
                assertTrue("the mask should be off once the call returns", !showing.get());
            }
        });
        assertHeldBriefly("applyFaceMask(null)", held);
    }

    @Test
    public void turningABackgroundReplacementOffReturnsAtOnce() throws Exception {
        List<Long> held = new ArrayList<>();
        withOpenCamera((scenario, camera) -> {
            for (int round = 0; round < ROUNDS; round++) {
                BackgroundReplacer replacer = new BackgroundReplacer();
                AtomicBoolean entered = new AtomicBoolean();
                scenario.onActivity(activity -> entered.set(
                        activity.getCameraView().enterBackgroundReplacement(replacer)));
                if (round == 0) {
                    Assume.assumeTrue("this device cannot segment", entered.get());
                }
                assertTrue("the background would not be replaced in round " + round,
                        entered.get());
                assertTrue("the segmenter never read a frame in round " + round,
                        await(() -> EffectAccess.hasSegmentedAFrame(replacer)));
                held.add(timeOnMain("exitBackgroundReplacement()",
                        camera::exitBackgroundReplacement));
                AtomicBoolean replacing = new AtomicBoolean(true);
                scenario.onActivity(activity ->
                        replacing.set(activity.getCameraView().isReplacingBackground()));
                assertTrue("the background should be the camera's once the call returns",
                        !replacing.get());
            }
        });
        assertHeldBriefly("exitBackgroundReplacement()", held);
    }

    /**
     * An analyzer that takes longer over each frame than anything waits for it: stopping returns
     * while it reads, and it is handed no frame after the call returns.
     */
    @Test
    public void stoppingFrameAnalysisReturnsAtOnce() throws Exception {
        List<Long> held = new ArrayList<>();
        AtomicInteger lateFrames = new AtomicInteger();
        withOpenCamera((scenario, camera) -> {
            for (int round = 0; round < ROUNDS; round++) {
                CountDownLatch reading = new CountDownLatch(1);
                AtomicBoolean stopped = new AtomicBoolean();
                FrameStream.Analyzer analyzer = frame -> {
                    if (stopped.get()) {
                        lateFrames.incrementAndGet();
                    }
                    reading.countDown();
                    SystemClock.sleep(SLOW_FRAME_MILLIS);
                };
                AtomicBoolean started = new AtomicBoolean();
                scenario.onActivity(activity ->
                        started.set(activity.getCameraView().startFrameAnalysis(analyzer)));
                assertTrue("frame analysis would not start in round " + round, started.get());
                assertTrue("the analyzer was handed no frame in round " + round,
                        reading.await(MODEL_WAIT_MILLIS, TimeUnit.MILLISECONDS));
                held.add(timeOnMain("stopFrameAnalysis()", () -> {
                    camera.stopFrameAnalysis();
                    stopped.set(true);
                }));
                // The frame being read ends, and nothing else is handed over meanwhile.
                Thread.sleep(2 * SLOW_FRAME_MILLIS);
            }
        });
        assertEquals("frames handed to an analyzer after it was stopped", 0, lateFrames.get());
        assertHeldBriefly("stopFrameAnalysis()", held);
    }

    /**
     * Asserts every round of turning an effect off held the main thread only briefly, and never
     * to wait for the effect's frames or its model.
     */
    private void assertHeldBriefly(@NonNull String what, @NonNull List<Long> held) {
        Log.i(TAG, backend + " " + what + " held the main thread for " + held + " ms");
        assertEquals(backend + " " + what + " waited on the main thread at",
                Collections.emptyList(), waitedAt);
        assertTrue(backend + " " + what + " held the main thread for " + held + " ms",
                Collections.max(held) <= MAX_HOLD_MILLIS);
    }

    /**
     * Runs a call on the main thread and returns how long it held it, in milliseconds, logging
     * where the main thread spent that time: its stack is sampled meanwhile, and the commonest
     * places it was found are logged.
     */
    private long timeOnMain(@NonNull String what, @NonNull Runnable call)
            throws InterruptedException {
        Thread main = Looper.getMainLooper().getThread();
        AtomicBoolean calling = new AtomicBoolean(true);
        AtomicBoolean sampling = new AtomicBoolean(true);
        Map<String, Integer> places = new HashMap<>();
        Map<String, Integer> followUpPlaces = new HashMap<>();
        LongestMessage followUp = new LongestMessage();
        Thread sampler = new Thread(() -> {
            while (sampling.get()) {
                boolean during = calling.get();
                if (during || followUp.isDispatching()) {
                    count(during ? places : followUpPlaces, place(main.getStackTrace()));
                }
                SystemClock.sleep(SAMPLE_MILLIS);
            }
        }, "MainThreadSampler");
        AtomicLong took = new AtomicLong();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            // From here, so the message this call runs in is not counted, and the first that
            // follows it is.
            Looper.getMainLooper().setMessageLogging(followUp);
            sampler.start();
            long start = SystemClock.elapsedRealtimeNanos();
            try {
                call.run();
            } finally {
                took.set(SystemClock.elapsedRealtimeNanos() - start);
                calling.set(false);
            }
        });
        SystemClock.sleep(FOLLOW_UP_MILLIS);
        sampling.set(false);
        sampler.join();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                Looper.getMainLooper().setMessageLogging(null));
        List<Map.Entry<String, Integer>> after = commonest(followUpPlaces);
        StringBuilder afterLog = new StringBuilder(String.format(Locale.US,
                "%s %s: the longest message on the main thread in the %d ms after took %d ms;"
                        + " messages sampled at:",
                backend, what, FOLLOW_UP_MILLIS, followUp.longestMillis()));
        for (int i = 0; i < Math.min(5, after.size()); i++) {
            afterLog.append("\n  ").append(after.get(i).getValue()).append("x ")
                    .append(after.get(i).getKey());
        }
        Log.i(TAG, afterLog.toString());
        long millis = TimeUnit.NANOSECONDS.toMillis(took.get());
        List<Map.Entry<String, Integer>> commonest = commonest(places);
        for (Map.Entry<String, Integer> place : commonest) {
            for (String wait : WAITS) {
                if (place.getKey().contains(wait)) {
                    waitedAt.add(place.getKey());
                    break;
                }
            }
        }
        StringBuilder log = new StringBuilder(String.format(Locale.US,
                "%s %s held the main thread %d ms; sampled at:", backend, what, millis));
        for (int i = 0; i < Math.min(5, commonest.size()); i++) {
            log.append("\n  ").append(commonest.get(i).getValue()).append("x ")
                    .append(commonest.get(i).getKey());
        }
        Log.i(TAG, log.toString());
        return millis;
    }

    /** Counts one more sample at a place. */
    private static void count(@NonNull Map<String, Integer> places, @NonNull String place) {
        synchronized (places) {
            Integer count = places.get(place);
            places.put(place, count == null ? 1 : count + 1);
        }
    }

    /** The places sampled, the commonest first. */
    @NonNull
    private static List<Map.Entry<String, Integer>> commonest(
            @NonNull Map<String, Integer> places) {
        List<Map.Entry<String, Integer>> commonest;
        synchronized (places) {
            commonest = new ArrayList<>(places.entrySet());
        }
        Collections.sort(commonest, (a, b) -> b.getValue() - a.getValue());
        return commonest;
    }

    /**
     * Where a stack is, as its top few frames from the libraries that do the work: the camera,
     * the models and the platform below them, past the test's own frames and the sampler's.
     */
    @NonNull
    private static String place(@NonNull StackTraceElement[] stack) {
        StringBuilder place = new StringBuilder();
        int shown = 0;
        for (StackTraceElement frame : stack) {
            if (frame.getClassName().startsWith(EffectsOffDeviceTest.class.getName())) {
                break;
            }
            if (place.length() > 0) {
                place.append(" < ");
            }
            place.append(frame.getClassName().substring(frame.getClassName().lastIndexOf('.') + 1))
                    .append('.').append(frame.getMethodName()).append(':')
                    .append(frame.getLineNumber());
            if (++shown == 4) {
                break;
            }
        }
        // And the library's own frame the work is under, when the top frames are the platform's.
        for (StackTraceElement frame : stack) {
            if (frame.getClassName().startsWith(EffectsOffDeviceTest.class.getName())) {
                break;
            }
            if (frame.getClassName().startsWith("com.xlythe.view.camera.")) {
                if (place.indexOf(frame.getClassName()
                        .substring(frame.getClassName().lastIndexOf('.') + 1) + ".") < 0) {
                    place.append(" ... ").append(frame.getClassName()
                            .substring(frame.getClassName().lastIndexOf('.') + 1))
                            .append('.').append(frame.getMethodName()).append(':')
                            .append(frame.getLineNumber());
                }
                break;
            }
        }
        return place.length() == 0 ? "(the test)" : place.toString();
    }

    /** Waits for a condition, checked every so often, and says whether it came true. */
    private static boolean await(@NonNull Condition condition) throws InterruptedException {
        long deadline = SystemClock.uptimeMillis() + MODEL_WAIT_MILLIS;
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition.isTrue()) {
                return true;
            }
            Thread.sleep(POLL_MILLIS);
        }
        return condition.isTrue();
    }

    /** Something a test waits for. */
    private interface Condition {
        boolean isTrue();
    }

    /** Where the face model is pushed: the test app's external files, which it reads unasked. */
    @NonNull
    private static File faceModel() {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(null);
        return new File(directory == null ? context.getFilesDir() : directory,
                "face_landmarker.task");
    }

    /** What a test does with the camera once it is open. */
    private interface CameraAction {
        void run(@NonNull ActivityScenario<CameraTestActivity> scenario,
                @NonNull CameraView camera) throws Exception;
    }

    /** Opens the camera, runs the action and turns every effect off again. */
    private void withOpenCamera(@NonNull CameraAction action) throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CountDownLatch opened = new CountDownLatch(1);
            AtomicReference<CameraView> held = new AtomicReference<>();
            AtomicBoolean effects = new AtomicBoolean();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                held.set(camera);
                effects.set(camera.isFrameEffectSupported());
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
            Assume.assumeTrue("this build reports no frame effects", effects.get());
            assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                    opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            CameraView camera = held.get();
            assertNotNull(camera);
            DeviceState.turnTheFlashOff(camera);
            try {
                action.run(scenario, camera);
            } finally {
                scenario.onActivity(activity -> {
                    CameraView view = activity.getCameraView();
                    view.applyFaceMask(null);
                    view.exitBackgroundReplacement();
                    view.stopFrameAnalysis();
                    view.close();
                });
            }
        }
    }

    /**
     * Times each message the main looper dispatches, from the lines it logs before and after
     * one, and keeps the longest. Main thread only, but for {@link #isDispatching}.
     */
    private static final class LongestMessage implements Printer {
        /** When the message being dispatched started, or 0 between messages. */
        private volatile long mStartedNanos;
        /** The longest message timed so far. */
        private long mLongestNanos;

        @Override
        public void println(String line) {
            long now = SystemClock.elapsedRealtimeNanos();
            if (line.startsWith(">>>>>")) {
                mStartedNanos = now;
            } else if (line.startsWith("<<<<<") && mStartedNanos != 0) {
                mLongestNanos = Math.max(mLongestNanos, now - mStartedNanos);
                mStartedNanos = 0;
            }
        }

        /** Whether the main thread is running a message, for a thread sampling it. */
        @AnyThread
        boolean isDispatching() {
            return mStartedNanos != 0;
        }

        /** The longest message timed, in milliseconds. */
        long longestMillis() {
            return TimeUnit.NANOSECONDS.toMillis(mLongestNanos);
        }
    }
}
