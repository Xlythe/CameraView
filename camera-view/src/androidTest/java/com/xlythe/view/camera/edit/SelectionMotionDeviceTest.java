package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.test.DeviceState;
import com.xlythe.view.camera.viewer.ViewerTestActivity;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A finger picks objects out of a photo on a {@link SelectionView}, with MediaPipe's interactive
 * segmenter finding them: a tap on a cup, a loop around a cushion, and a loose loop around the cup
 * that also crosses the laptop and the notebook beside it. The touches go through the system's
 * input at 60 Hz, and a loop is drawn as a hand draws one: uneven, faster in the middle, and
 * overshooting where it started. Paced for a screen recording of the run.
 *
 * <p>The photo is the emulator's own camera picture, {@code emulator/resources/default.jpg} in
 * the SDK, a study with a cup on a desk and cushions on a sofa. Neither it nor the model is in the
 * repository: push {@code interactive_segmentation.task} and the photo, as
 * {@code selection-scene.jpg}, to this test app's external files directory first; without them
 * the test is skipped.</p>
 *
 * <p>Instrumentation arguments: {@code scenes}, a comma-separated list of {@code tap},
 * {@code loop}, {@code loose} and {@code slow} (a tap whose answer is held back for a second and a
 * half, to show the wait), by default all four; and {@code strict}, {@code false} to log what each
 * gesture took rather than fail on it, for recording a build that selects wrongly.</p>
 *
 * <p>By default each selection is worked out by the real model just before its gesture, while
 * the picture is still, and handed over a third of a second after the finger lifts, as a phone's
 * model would answer. The emulator runs the model on its processor alone, for several seconds a
 * selection, which would otherwise stall the very animation being recorded. {@code ahead}
 * {@code false} works each one out live instead.</p>
 *
 * <p>{@code pace}, 1 by default, slows the whole run by that factor: the finger, the answers and
 * the pauses here, with the system's animator duration scale set to match beforehand. A
 * recording made that way and played back that much faster shows the same motion sampled more
 * often, for an emulator that renders fewer frames a second than a phone.</p>
 *
 * <p>Each selection's cutout is kept in the test app's external pictures directory.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class SelectionMotionDeviceTest {
    /** The log tag, for the timings. */
    private static final String TAG = "SelectionMotion";
    /** The photo, in the test app's external files. */
    private static final String PICTURE = "selection-scene.jpg";
    /** MediaPipe's interactive segmentation model, in the test app's external files. */
    private static final String MODEL = "interactive_segmentation.task";
    /** How often a finger reports where it is, as a 60 Hz touch screen does. */
    private static final double FRAME_MILLIS = 1000.0 / 60.0;
    /** How long a selection stays on screen before it is cleared. */
    private static final long HOLD_MILLIS = 2800;
    /** How long the picture rests between scenes. */
    private static final long REST_MILLIS = 1200;
    /** How long after the finger lifts a selection worked out ahead is handed over. */
    private static final long ANSWER_MILLIS = 350;
    /** How long the slow scene's answer takes, to show the wait. */
    private static final long SLOW_ANSWER_MILLIS = 1800;
    /** How many times slower than life the run goes. */
    private static volatile float sPace = 1f;
    /** Whether a wrong selection fails the test, rather than being logged. */
    private static volatile boolean sStrict = true;

    @Before
    public void assumeTheModelAndPhoto() {
        Assume.assumeTrue("MediaPipe needs API 24", ObjectSelector.isInteractiveAvailable());
        Assume.assumeTrue("push the model and photo to " + file("."),
                file(MODEL).isFile() && file(PICTURE).isFile());
    }

    @Test
    public void tapsAndLoopsPickObjectsOutOfAPhoto() throws Exception {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Bundle arguments = InstrumentationRegistry.getArguments();
        String scenes = "," + arguments.getString("scenes", "tap,loop,loose,slow") + ",";
        sStrict = !"false".equals(arguments.getString("strict"));
        boolean ahead = !"false".equals(arguments.getString("ahead"));
        sPace = Float.parseFloat(arguments.getString("pace", "1"));
        Bitmap picture = BitmapFactory.decodeFile(file(PICTURE).getPath());
        assertNotNull(picture);
        ObjectSelector selector = new ObjectSelector(ApplicationProvider.getApplicationContext(),
                picture, file(MODEL));
        Log.i(TAG, "Selecting with " + (selector.isInteractive()
                ? "MediaPipe's interactive segmenter" : "ML Kit's selfie segmenter"));
        ExecutorService worker = Executors.newSingleThreadExecutor();
        Handler main = new Handler(Looper.getMainLooper());
        Host host = new Host(selector, worker, main);
        try (ActivityScenario<ViewerTestActivity> scenario =
                     ActivityScenario.launch(ViewerTestActivity.class)) {
            AtomicReference<SelectionView> selectionView = new AtomicReference<>();
            AtomicReference<ImageView> imageView = new AtomicReference<>();
            scenario.onActivity(activity -> {
                if (Build.VERSION.SDK_INT >= 30) {
                    WindowInsetsController insets = activity.getWindow().getInsetsController();
                    if (insets != null) {
                        insets.hide(WindowInsets.Type.systemBars());
                        insets.setSystemBarsBehavior(
                                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    }
                }
                ViewGroup root = (ViewGroup) ((ViewGroup) activity.findViewById(
                        android.R.id.content)).getChildAt(0);
                ImageView image = new ImageView(activity);
                image.setScaleType(ImageView.ScaleType.FIT_CENTER);
                image.setImageBitmap(picture);
                SelectionView view = new SelectionView(activity);
                view.setCanvasSize(picture.getWidth(), picture.getHeight());
                view.setOnSelectListener(host);
                root.addView(image, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                root.addView(view, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                selectionView.set(view);
                imageView.set(image);
                host.view = view;
            });
            instrumentation.waitForIdleSync();
            DeviceState.awaitInputFocus(scenario);
            // The model reads the picture once, on its first question, away from the recording.
            worker.submit(() -> selector.selectAt(1, 1)).get(30, TimeUnit.SECONDS);
            SystemClock.sleep(paced(1500));
            Placement place = new Placement(imageView.get(), picture);

            if (scenes.contains(",tap,")) {
                host.expect(ahead ? paced(ANSWER_MILLIS) : 0);
                if (ahead) {
                    host.ahead(() -> selector.selectAt(478, 838));
                }
                tap(instrumentation, place, 478, 838);
                assertCup(host.await());
                hold(scenario, selectionView);
            }
            if (scenes.contains(",loop,")) {
                float[] loop = handLoop(790, 650, 92, 74, -14, 1150, 7);
                host.expect(ahead ? paced(ANSWER_MILLIS) : 0);
                if (ahead) {
                    host.ahead(() -> selector.selectWithin(loop));
                }
                draw(instrumentation, place, loop);
                Selection cushion = host.await();
                check("the loop took the cushion", cushion != null
                        && cushion.alphaAt(790, 650) > 128);
                hold(scenario, selectionView);
            }
            if (scenes.contains(",loose,")) {
                float[] loop = handLoop(492, 822, 150, 118, 8, 1250, 23);
                host.expect(ahead ? paced(ANSWER_MILLIS) : 0);
                if (ahead) {
                    host.ahead(() -> selector.selectWithin(loop));
                }
                draw(instrumentation, place, loop);
                assertCup(host.await());
                hold(scenario, selectionView);
            }
            if (scenes.contains(",slow,")) {
                host.expect(paced(SLOW_ANSWER_MILLIS));
                if (ahead) {
                    host.ahead(() -> selector.selectAt(478, 838));
                }
                tap(instrumentation, place, 478, 838);
                assertCup(host.await());
                hold(scenario, selectionView);
            }
        } finally {
            worker.shutdown();
            worker.awaitTermination(10, TimeUnit.SECONDS);
            selector.close();
        }
    }

    /** The cup is taken, and the laptop beside it is not. */
    private static void assertCup(@Nullable Selection cup) {
        check("the cup is taken, and not the laptop", cup != null
                && cup.alphaAt(490, 830) > 128 && cup.alphaAt(400, 700) < 128);
    }

    /** Fails on a wrong selection, or only logs it when recording a build that selects wrongly. */
    private static void check(@NonNull String what, boolean held) {
        if (sStrict) {
            assertTrue(what, held);
        } else {
            Log.i(TAG, what + ": " + held);
        }
    }

    /** A span of time slowed by the run's pace. */
    private static long paced(long millis) {
        return Math.round(millis * sPace);
    }

    /** Leaves the selection on screen for a while, then clears it and rests. */
    private static void hold(@NonNull ActivityScenario<ViewerTestActivity> scenario,
            @NonNull AtomicReference<SelectionView> view) {
        SystemClock.sleep(paced(HOLD_MILLIS));
        scenario.onActivity(activity -> view.get().setSelection(null));
        SystemClock.sleep(paced(REST_MILLIS));
    }

    /** A finger tapping a point of the picture. */
    private static void tap(@NonNull Instrumentation instrumentation, @NonNull Placement place,
            float x, float y) {
        float[] at = place.toScreen(x, y);
        long down = SystemClock.uptimeMillis();
        send(instrumentation, down, down, MotionEvent.ACTION_DOWN, at[0], at[1]);
        SystemClock.sleep(paced(70));
        send(instrumentation, down, down + paced(70), MotionEvent.ACTION_UP, at[0] + 0.6f,
                at[1] - 0.4f);
    }

    /**
     * A loop around a point of the picture as a hand draws one, sampled at 60 Hz: it starts up and
     * to the left, goes clockwise, speeds up and slows down again, wobbles a little, drifts
     * outwards, and overshoots where it started.
     *
     * @param tiltDegrees how far the loop's long axis leans
     * @param millis how long the loop takes to draw
     * @param seed the wobble's seed, so a scene draws the same loop every run
     * @return the finger's place at each sample, x then y, in the picture's pixels
     */
    @NonNull
    private static float[] handLoop(float cx, float cy, float rx, float ry, float tiltDegrees,
            long millis, long seed) {
        Random random = new Random(seed);
        double phase1 = random.nextDouble() * Math.PI * 2;
        double phase2 = random.nextDouble() * Math.PI * 2;
        double phase3 = random.nextDouble() * Math.PI * 2;
        double start = Math.toRadians(-135);
        double sweep = Math.toRadians(360 + 32);
        double tilt = Math.toRadians(tiltDegrees);
        int samples = (int) Math.round(millis / FRAME_MILLIS);
        float[] points = new float[(samples + 1) * 2];
        for (int i = 0; i <= samples; i++) {
            double t = i / (double) samples;
            // Slow to start and to finish, quickest halfway round.
            double eased = t - 0.75 * Math.sin(2 * Math.PI * t) / (2 * Math.PI);
            double angle = start + sweep * eased;
            double wobble = 1 + 0.05 * Math.sin(2 * angle + phase1)
                    + 0.03 * Math.sin(3 * angle + phase2) + 0.012 * Math.sin(7 * angle + phase3);
            double drift = 1 + 0.08 * eased;
            double ex = rx * wobble * drift * Math.cos(angle);
            double ey = ry * wobble * drift * Math.sin(angle);
            points[i * 2] = (float) (cx + ex * Math.cos(tilt) - ey * Math.sin(tilt)
                    + random.nextGaussian() * 0.5);
            points[i * 2 + 1] = (float) (cy + ex * Math.sin(tilt) + ey * Math.cos(tilt)
                    + random.nextGaussian() * 0.5);
        }
        return points;
    }

    /** A finger drawing a line through the picture, one point every 60th of a second. */
    private static void draw(@NonNull Instrumentation instrumentation, @NonNull Placement place,
            @NonNull float[] points) {
        int samples = points.length / 2 - 1;
        long down = SystemClock.uptimeMillis();
        for (int i = 0; i <= samples; i++) {
            float[] at = place.toScreen(points[i * 2], points[i * 2 + 1]);
            long due = down + Math.round(i * FRAME_MILLIS * sPace);
            long wait = due - SystemClock.uptimeMillis();
            if (wait > 0) {
                SystemClock.sleep(wait);
            }
            int action = i == 0 ? MotionEvent.ACTION_DOWN
                    : i == samples ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            send(instrumentation, down, due, action, at[0], at[1]);
        }
    }

    private static void send(@NonNull Instrumentation instrumentation, long down, long time,
            int action, float x, float y) {
        MotionEvent.PointerProperties properties = new MotionEvent.PointerProperties();
        properties.id = 0;
        properties.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        coords.pressure = 1f;
        coords.size = 0.1f;
        MotionEvent event = MotionEvent.obtain(down, time, action, 1,
                new MotionEvent.PointerProperties[] {properties},
                new MotionEvent.PointerCoords[] {coords}, 0, 0, 1f, 1f, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0);
        // Handed over without waiting for the app, as a touch screen does, so the samples keep
        // their 60 Hz pace whatever a frame costs.
        instrumentation.getUiAutomation().injectInputEvent(event, false);
        event.recycle();
    }

    /** Keeps a bitmap for the proof to pull off the device. */
    private static void keep(@NonNull Bitmap bitmap, @NonNull String name) {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES);
        if (directory == null) {
            return;
        }
        try (FileOutputStream out = new FileOutputStream(new File(directory, name))) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (IOException e) {
            Log.w(TAG, "Unable to keep " + name, e);
        }
    }

    @NonNull
    private static File file(@NonNull String name) {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(null);
        return new File(directory == null ? context.getFilesDir() : directory, name);
    }

    /** Where the picture sits on the screen: fitted inside its view and centred. */
    private static final class Placement {
        /** The picture's left edge on the screen. */
        private final float mLeft;
        /** The picture's top edge on the screen. */
        private final float mTop;
        /** Screen pixels per pixel of the picture. */
        private final float mScale;

        Placement(@NonNull ImageView view, @NonNull Bitmap picture) {
            int[] at = new int[2];
            view.getLocationOnScreen(at);
            mScale = Math.min(view.getWidth() / (float) picture.getWidth(),
                    view.getHeight() / (float) picture.getHeight());
            mLeft = at[0] + (view.getWidth() - picture.getWidth() * mScale) / 2f;
            mTop = at[1] + (view.getHeight() - picture.getHeight() * mScale) / 2f;
        }

        @NonNull
        float[] toScreen(float x, float y) {
            return new float[] {mLeft + x * mScale, mTop + y * mScale};
        }
    }

    /**
     * Stands in for an app: hands each tap or loop to the selector on a worker thread and shows
     * what it returns, optionally late, as a slower model would.
     */
    private static final class Host implements SelectionView.OnSelectListener {
        /** Picks the objects out. */
        private final ObjectSelector mSelector;
        /** Where the selector runs. */
        private final ExecutorService mWorker;
        /** The main thread, where the view is told. */
        private final Handler mMain;
        /** The view, once it is laid out. */
        volatile SelectionView view;
        /** How long the next answer is held back. */
        private volatile long mDelayMillis;
        /** Counts down when the next answer is shown. */
        private volatile CountDownLatch mShown = new CountDownLatch(1);
        /** The last answer shown. */
        private final AtomicReference<Selection> mLast = new AtomicReference<>();
        /** How many selections have come back, which names their cutouts. */
        private int mAnswers;
        /** The next gesture's selection, worked out before it, or null to work it out live. */
        @Nullable
        private volatile Future<Selection> mAhead;

        Host(@NonNull ObjectSelector selector, @NonNull ExecutorService worker,
                @NonNull Handler main) {
            mSelector = selector;
            mWorker = worker;
            mMain = main;
        }

        /** Readies for the next answer, held back by that long. */
        void expect(long delayMillis) {
            mDelayMillis = delayMillis;
            mShown = new CountDownLatch(1);
            mLast.set(null);
        }

        /** Waits for the answer to be shown, and returns it. */
        @Nullable
        Selection await() throws InterruptedException {
            assertTrue("no answer came", mShown.await(30, TimeUnit.SECONDS));
            return mLast.get();
        }

        /**
         * Works out the next gesture's selection now, while the picture is still, and waits for
         * it, so the model's work doesn't share the processor with the gesture's animation.
         */
        void ahead(@NonNull Callable<Selection> select) throws Exception {
            long start = SystemClock.elapsedRealtime();
            Future<Selection> ahead = mWorker.submit(select);
            ahead.get(60, TimeUnit.SECONDS);
            Log.i(TAG, "the model worked the next selection out ahead in "
                    + (SystemClock.elapsedRealtime() - start) + " ms");
            mAhead = ahead;
        }

        @Override
        public void onTap(float x, float y) {
            long start = SystemClock.elapsedRealtime();
            Future<Selection> ahead = mAhead;
            mAhead = null;
            mWorker.execute(() -> show(ahead != null ? done(ahead) : mSelector.selectAt(x, y),
                    "tap", start));
        }

        @Override
        public void onLoop(@NonNull float[] loop) {
            long start = SystemClock.elapsedRealtime();
            Future<Selection> ahead = mAhead;
            mAhead = null;
            mWorker.execute(() -> show(ahead != null ? done(ahead)
                    : mSelector.selectWithin(loop), "loop of " + loop.length / 2 + " points",
                    start));
        }

        @Nullable
        private static Selection done(@NonNull Future<Selection> ahead) {
            try {
                return ahead.get();
            } catch (ExecutionException | InterruptedException e) {
                throw new AssertionError(e);
            }
        }

        private void show(@Nullable Selection selection, @NonNull String what, long start) {
            Log.i(TAG, what + " took " + (SystemClock.elapsedRealtime() - start) + " ms: "
                    + (selection == null ? "nothing" : "bounds " + selection.getBounds()));
            if (selection != null) {
                keep(selection.getCutout(), "selection-" + (++mAnswers) + "-cutout.png");
            }
            CountDownLatch shown = mShown;
            mMain.postDelayed(() -> {
                view.setSelection(selection);
                mLast.set(selection);
                shown.countDown();
            }, mDelayMillis);
        }
    }
}
