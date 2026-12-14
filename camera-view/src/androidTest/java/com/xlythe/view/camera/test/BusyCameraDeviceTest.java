package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.BusyCameraRetry;
import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraView;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A camera another app is still holding opens once that app lets it go.
 *
 * <p>Another process, {@link CameraHolderActivity}, comes to the front and takes the camera. The
 * camera service ranks the front process first, so the view, asking from behind it, is turned
 * away as busy. The other process lets go a second later, and the view has to be open soon
 * after.</p>
 *
 * <p>CameraX opens only for a host that is started, so on that backend the view asks once the
 * holder has gone, and this checks only that it opens; the retrying is CameraX's own.</p>
 *
 * <p>The rest put the view in a process of its own, {@link OtherProcessCameraActivity}, behind a
 * see-through holder, {@link SeeThroughCameraHolderActivity}. Its activity stays started, so
 * every backend asks while the camera is held, as an app beside another in split screen does: one
 * let go soon opens, and one kept for longer than a handover takes is reported busy.</p>
 */
@RunWith(Parameterized.class)
public final class BusyCameraDeviceTest {
    /** Where the timing of each handover is logged. */
    private static final String TAG = "BusyCameraDeviceTest";

    /**
     * How long after the view asks that the other process lets the camera go: half the time a
     * view keeps asking, so the camera is free with time to spare.
     */
    private static final long LET_GO_AFTER_MILLIS = 1_000;

    /** The longest the other process holds the camera, should the test never get to say. */
    private static final long MAX_HOLD_MILLIS = 10_000;

    /** The longest to wait for the view's activity to stop behind the other process. */
    private static final long STOP_TIMEOUT_MILLIS = 5_000;

    /**
     * How long the view's process takes, once its activity has stopped, to be ranked below the
     * process in front. Asked before then, the camera service hands the view the camera.
     */
    private static final long RANKING_MILLIS = 500;

    /** Long enough for the other process to start and take the camera. */
    private static final long HOLDER_TIMEOUT_SECONDS = 15;

    /** Long enough for the camera to be let go and then opened. */
    private static final long OPEN_TIMEOUT_SECONDS = 8;

    /** How often to look whether the view's activity has stopped behind the other process. */
    private static final long STOP_POLL_MILLIS = 20;

    /**
     * How long the see-through process keeps the camera, should the test never get to say: well
     * past the window a backend waits for a busy camera before reporting it.
     */
    private static final long KEEP_MILLIS = 15_000;

    /**
     * The longest from asking for a kept camera to its being reported busy: the window, and room
     * for CameraX, which publishes a busy camera from its second refused open, half a second after
     * the first.
     */
    private static final long REPORT_TIMEOUT_MILLIS = BusyCameraRetry.WINDOW_MILLIS + 4_000;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(
                CameraView.Backend.LEGACY, CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X);
    }

    /** The camera, which is all this test opens. */
    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend backend;

    public BusyCameraDeviceTest(CameraView.Backend backend) {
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

    @Test
    public void aCameraAnotherAppHoldsOpensOnceItIsLetGo() throws Exception {
        CountDownLatch holding = new CountDownLatch(1);
        AtomicReference<ResultReceiver> letGo = new AtomicReference<>();
        CountDownLatch released = new CountDownLatch(1);
        AtomicBoolean holderFailed = new AtomicBoolean();
        AtomicLong releasedAt = new AtomicLong(Long.MAX_VALUE);
        ResultReceiver receiver = new ResultReceiver(new Handler(Looper.getMainLooper())) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                switch (resultCode) {
                    case CameraHolderActivity.RESULT_HOLDING:
                        // The receiver is the other process's own subclass, which only this
                        // APK's class loader can find.
                        resultData.setClassLoader(BusyCameraDeviceTest.class.getClassLoader());
                        letGo.set(resultData.getParcelable(CameraHolderActivity.EXTRA_LET_GO));
                        holding.countDown();
                        break;
                    case CameraHolderActivity.RESULT_RELEASED:
                        releasedAt.set(resultData.getLong(
                                CameraHolderActivity.EXTRA_LETTING_GO_AT));
                        released.countDown();
                        break;
                    case CameraHolderActivity.RESULT_FAILED:
                    default:
                        holderFailed.set(true);
                        holding.countDown();
                        break;
                }
            }
        };
        CountDownLatch opened = new CountDownLatch(1);
        AtomicLong askedAt = new AtomicLong();
        AtomicLong openedAt = new AtomicLong();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> activity.startActivity(
                    new Intent(activity, CameraHolderActivity.class)
                            .putExtra(CameraHolderActivity.EXTRA_MAX_HOLD_MILLIS, MAX_HOLD_MILLIS)
                            .putExtra(CameraHolderActivity.EXTRA_RECEIVER, receiver)));
            assertTrue("the other process never took the camera",
                    holding.await(HOLDER_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            Assume.assumeFalse("the camera would not open in the other process",
                    holderFailed.get());
            // Asked once the activity is stopped, since stopping it closes the view.
            long stopDeadline = SystemClock.elapsedRealtime() + STOP_TIMEOUT_MILLIS;
            while (scenario.getState() != Lifecycle.State.CREATED
                    && SystemClock.elapsedRealtime() < stopDeadline) {
                Thread.sleep(STOP_POLL_MILLIS);
            }
            Thread.sleep(RANKING_MILLIS);

            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                DeviceState.turnTheFlashOff(camera);
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override public void onCameraOpened() {
                                openedAt.set(SystemClock.elapsedRealtime());
                                opened.countDown();
                            }

                            @Override public void onCameraClosed() {}
                        });
                askedAt.set(SystemClock.elapsedRealtime());
                camera.open();
            });
            Thread.sleep(LET_GO_AFTER_MILLIS);
            letGo.get().send(0, null);
            boolean didOpen = opened.await(OPEN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            assertTrue("the other process never let the camera go",
                    released.await(HOLDER_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            Assume.assumeTrue("the camera was let go before the view asked for it",
                    askedAt.get() < releasedAt.get());
            assertTrue("the " + backend + " backend did not open the camera once it was let go "
                    + DeviceState.whyTheCameraMightNotOpen(), didOpen);
            Assume.assumeTrue("the camera service gave the view the camera while the other"
                    + " process still held it", openedAt.get() >= releasedAt.get());
            Log.i(TAG, backend + " asked " + (releasedAt.get() - askedAt.get())
                    + " ms before the camera was let go and opened "
                    + (openedAt.get() - releasedAt.get()) + " ms after");
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
    }

    /**
     * A camera another app keeps is reported busy, as {@link CameraError.CameraBusy}, by every
     * backend, CameraX included (#634), and opens when asked again once it is let go.
     */
    @Test
    public void aCameraAnotherAppKeepsIsReportedBusy() throws Exception {
        try (OtherProcessView view = OtherProcessView.start(backend)) {
            HolderLink holder = HolderLink.start(KEEP_MILLIS);
            Bundle result = view.open(REPORT_TIMEOUT_MILLIS);
            boolean stillHeld = holder.releasedAt.get() == Long.MAX_VALUE;
            holder.letGo();
            assertTrue("the view's activity stays started behind a see-through one",
                    result.getBoolean(OtherProcessCameraActivity.EXTRA_STARTED));
            assertTrue("the camera was let go before the view gave up on it", stillHeld);
            assertEquals("the " + backend + " backend's report for a camera another app kept: "
                            + describe(view.lastResult.get(), result),
                    OtherProcessCameraActivity.RESULT_FAILED, view.lastResult.get());
            String error = result.getString(OtherProcessCameraActivity.EXTRA_ERROR);
            assertTrue("the " + backend + " backend reported " + error,
                    error != null && error.startsWith(CameraError.CameraBusy.class.getName()));
            Log.i(TAG, backend + " reported a kept camera busy "
                    + result.getLong(OtherProcessCameraActivity.EXTRA_MILLIS)
                    + " ms after asking for it");

            Bundle again = view.open(BusyCameraRetry.WINDOW_MILLIS + LET_GO_AFTER_MILLIS);
            assertEquals("the " + backend + " backend, asked again once the camera was let go: "
                            + describe(view.lastResult.get(), again),
                    OtherProcessCameraActivity.RESULT_OPENED, view.lastResult.get());
        }
    }

    /**
     * A camera another app lets go soon after the view asks opens, with no failure reported, on
     * every backend: a backend keeps asking for longer than a handover takes. Unlike {@link
     * #aCameraAnotherAppHoldsOpensOnceItIsLetGo}, the view's activity stays started, so CameraX
     * asks while the camera is held too.
     */
    @Test
    public void aCameraAnotherAppLetsGoSoonOpens() throws Exception {
        try (OtherProcessView view = OtherProcessView.start(backend)) {
            HolderLink holder = HolderLink.start(MAX_HOLD_MILLIS);
            long askedAt = SystemClock.elapsedRealtime();
            view.ask(LET_GO_AFTER_MILLIS + BusyCameraRetry.WINDOW_MILLIS);
            Thread.sleep(LET_GO_AFTER_MILLIS);
            holder.letGo();
            Bundle result = view.await();
            Assume.assumeTrue("the camera was let go before the view asked for it",
                    askedAt < holder.releasedAt.get());
            assertTrue("the view's activity stays started behind a see-through one",
                    result.getBoolean(OtherProcessCameraActivity.EXTRA_STARTED));
            assertEquals("the " + backend + " backend, asked while another app held the camera"
                            + " for " + LET_GO_AFTER_MILLIS + " ms: "
                            + describe(view.lastResult.get(), result),
                    OtherProcessCameraActivity.RESULT_OPENED, view.lastResult.get());
        }
    }

    /** What a result from the view's process says, for a failure message. */
    @NonNull
    private static String describe(int resultCode, @NonNull Bundle result) {
        switch (resultCode) {
            case OtherProcessCameraActivity.RESULT_OPENED:
                return "opened";
            case OtherProcessCameraActivity.RESULT_FAILED:
                return "failed with " + result.getString(OtherProcessCameraActivity.EXTRA_ERROR);
            case OtherProcessCameraActivity.RESULT_NOTHING:
                return "neither opened nor failed";
            default:
                return "result " + resultCode;
        }
    }

    /** A view in {@link OtherProcessCameraActivity}'s process, and what it reports. */
    private static final class OtherProcessView implements AutoCloseable {
        /** Long enough for the other process to start and make the view. */
        private static final long READY_TIMEOUT_SECONDS = 15;

        /** The view's results, in the order it sends them. */
        private final LinkedBlockingQueue<Bundle> results = new LinkedBlockingQueue<>();
        /** The code of the view's last result. */
        final AtomicInteger lastResult = new AtomicInteger();
        /** Takes commands, once the view is made. */
        private final AtomicReference<ResultReceiver> commands = new AtomicReference<>();
        /** Counted down once the view is made. */
        private final CountDownLatch ready = new CountDownLatch(1);
        /** Counted down once the activity is destroyed. */
        private final CountDownLatch gone = new CountDownLatch(1);
        /** How long the last open looks for a failure. Test thread. */
        private long waitMillis;

        /**
         * Starts the activity, in a task of its own made afresh, so one a test before is still
         * finishing isn't brought back instead, and waits for its view.
         */
        @NonNull
        static OtherProcessView start(@NonNull CameraView.Backend backend) throws Exception {
            OtherProcessView view = new OtherProcessView();
            ResultReceiver receiver = new ResultReceiver(new Handler(Looper.getMainLooper())) {
                @Override
                protected void onReceiveResult(int resultCode, Bundle resultData) {
                    if (resultCode == OtherProcessCameraActivity.RESULT_READY) {
                        // The receiver is the other process's own subclass, which only this
                        // APK's class loader can find.
                        resultData.setClassLoader(BusyCameraDeviceTest.class.getClassLoader());
                        view.commands.set(resultData.getParcelable(
                                OtherProcessCameraActivity.EXTRA_COMMANDS));
                        view.ready.countDown();
                        return;
                    }
                    if (resultCode == OtherProcessCameraActivity.RESULT_GONE) {
                        view.gone.countDown();
                        return;
                    }
                    view.lastResult.set(resultCode);
                    view.results.add(resultData);
                }
            };
            Context context = ApplicationProvider.getApplicationContext();
            context.startActivity(new Intent(context, OtherProcessCameraActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .putExtra(OtherProcessCameraActivity.EXTRA_BACKEND, backend.name())
                    .putExtra(OtherProcessCameraActivity.EXTRA_RECEIVER, receiver));
            assertTrue("the view's process never made the view",
                    view.ready.await(READY_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            return view;
        }

        /** Asks the view to open, and returns what it reports. */
        @NonNull
        Bundle open(long waitMillis) throws InterruptedException {
            ask(waitMillis);
            return await();
        }

        /** Asks the view to open, reporting a failure or, after the wait, whether it opened. */
        void ask(long waitMillis) {
            this.waitMillis = waitMillis;
            Bundle open = new Bundle();
            open.putLong(OtherProcessCameraActivity.EXTRA_WAIT_MILLIS, waitMillis);
            commands.get().send(OtherProcessCameraActivity.COMMAND_OPEN, open);
        }

        /** Waits for what the view reports about the last open. */
        @NonNull
        Bundle await() throws InterruptedException {
            Bundle result = results.poll(waitMillis + READY_TIMEOUT_SECONDS * 1000,
                    TimeUnit.MILLISECONDS);
            if (result == null) {
                throw new AssertionError("the view's process reported nothing");
            }
            return result;
        }

        /** Finishes the activity, and waits until it, and so its view, is gone. */
        @Override
        public void close() throws InterruptedException {
            ResultReceiver receiver = commands.get();
            if (receiver != null) {
                receiver.send(OtherProcessCameraActivity.COMMAND_FINISH, null);
                assertTrue("the view's activity never finished",
                        gone.await(READY_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            }
        }
    }

    /** The see-through process holding the camera, and what it tells the test. */
    private static final class HolderLink {
        /** Counted down once the other process holds the camera, or could not take it. */
        private final CountDownLatch holding = new CountDownLatch(1);
        /** Counted down once the other process has let the camera go. */
        private final CountDownLatch released = new CountDownLatch(1);
        /** Whether the camera would not open in the other process. */
        private final AtomicBoolean failed = new AtomicBoolean();
        /** When the other process began letting the camera go, or the end of time before then. */
        final AtomicLong releasedAt = new AtomicLong(Long.MAX_VALUE);
        /** What lets the camera go, once the other process holds it. */
        private final AtomicReference<ResultReceiver> letGo = new AtomicReference<>();

        /**
         * Starts {@link SeeThroughCameraHolderActivity} in front of the view, waits for it to hold
         * the camera, and then long enough for the view's process to be ranked below it.
         *
         * @param keepMillis how long it holds the camera if never told to let it go
         */
        @NonNull
        static HolderLink start(long keepMillis) throws InterruptedException {
            HolderLink holder = new HolderLink();
            ResultReceiver receiver = new ResultReceiver(new Handler(Looper.getMainLooper())) {
                @Override
                protected void onReceiveResult(int resultCode, Bundle resultData) {
                    switch (resultCode) {
                        case CameraHolderActivity.RESULT_HOLDING:
                            resultData.setClassLoader(BusyCameraDeviceTest.class.getClassLoader());
                            holder.letGo.set(resultData.getParcelable(
                                    CameraHolderActivity.EXTRA_LET_GO));
                            holder.holding.countDown();
                            break;
                        case CameraHolderActivity.RESULT_RELEASED:
                            holder.releasedAt.set(resultData.getLong(
                                    CameraHolderActivity.EXTRA_LETTING_GO_AT));
                            holder.released.countDown();
                            break;
                        case CameraHolderActivity.RESULT_FAILED:
                        default:
                            holder.failed.set(true);
                            holder.holding.countDown();
                            break;
                    }
                }
            };
            Context context = ApplicationProvider.getApplicationContext();
            context.startActivity(new Intent(context, SeeThroughCameraHolderActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(CameraHolderActivity.EXTRA_MAX_HOLD_MILLIS, keepMillis)
                    .putExtra(CameraHolderActivity.EXTRA_RECEIVER, receiver));
            assertTrue("the other process never took the camera",
                    holder.holding.await(HOLDER_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            Assume.assumeFalse("the camera would not open in the other process",
                    holder.failed.get());
            Thread.sleep(RANKING_MILLIS);
            return holder;
        }

        /** Tells the other process to let the camera go, and waits until it has. */
        void letGo() throws InterruptedException {
            letGo.get().send(0, null);
            assertTrue("the other process never let the camera go",
                    released.await(HOLDER_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
    }
}
