package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.ICameraModule;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The old camera API on a real camera hands its preview frames over in a few buffers that go back
 * to it in turn, rather than in a new array for every frame, and logs what reading them costs.
 *
 * <p>The log line per lens, under {@code LegacyCallbackBuffers}, is the evidence for the cost: the
 * process's CPU time per second with the preview alone, with a reader of every frame that lets go
 * at once, and with frame analysis, and the rate each saw frames at.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class LegacyCallbackBuffersDeviceTest {
    /** The tag the costs are logged under. */
    private static final String TAG = "LegacyCallbackBuffers";
    /** How long the camera is given to open. */
    private static final long TIMEOUT_SECONDS = 30;
    /** Long enough for exposure, and with it the frame rate, to settle. */
    private static final long SETTLE_MILLIS = 2_000;
    /** How long each cost is measured over. */
    private static final long WINDOW_MILLIS = 5_000;
    /**
     * The most distinct buffers a reader that lets go at once may see: the three the camera starts
     * with, and a few more for frames the main thread was slow to hand on. A new array for every
     * frame is hundreds.
     */
    private static final int MAX_BUFFERS = 8;

    @Rule
    public final GrantPermissionRule permissions =
            GrantPermissionRule.grant(Manifest.permission.CAMERA);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void chooseTheOldApi() {
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void theBackCameraHandsItsBuffersBack() throws Exception {
        measure(false);
    }

    @Test
    public void theFrontCameraHandsItsBuffersBack() throws Exception {
        measure(true);
    }

    private void measure(boolean front) throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            if (front) {
                Assume.assumeTrue("this device has only one camera",
                        onMain(camera::hasFrontFacingCamera));
                onMain(camera::toggleCamera);
                awaitLens(camera, true);
            }
            DeviceState.turnTheFlashOff(camera);
            ICameraModule module = module(camera);
            SystemClock.sleep(SETTLE_MILLIS);
            long idleCpu = cpuMillisPerSecond();

            DistinctArrays buffers = new DistinctArrays();
            AtomicInteger frames = new AtomicInteger();
            AtomicReference<String> size = new AtomicReference<>("none");
            onMain(() -> listen(module, (nv21, width, height, rotation, frontFacing, release) -> {
                buffers.add(nv21);
                frames.incrementAndGet();
                size.set(width + "x" + height);
                release.run();
            }));
            SystemClock.sleep(1_000);
            int framesBefore = frames.get();
            long callbackCpu = cpuMillisPerSecond();
            int framesCounted = frames.get() - framesBefore;
            onMain(() -> listen(module, null));

            AtomicInteger analyzed = new AtomicInteger();
            boolean analyzing = onMain(() -> camera.startFrameAnalysis(
                    frame -> analyzed.incrementAndGet(),
                    new FrameStream.Params().setMaxSize(new Size(640, 480))));
            SystemClock.sleep(1_000);
            int analyzedBefore = analyzed.get();
            long analysisCpu = cpuMillisPerSecond();
            int analyzedCounted = analyzed.get() - analyzedBefore;
            onMain(camera::stopFrameAnalysis);

            Log.i(TAG, String.format(Locale.US, "%s %s: idle %d ms/s; callback %d ms/s at %.1f"
                            + " fps, %d buffers over %d frames; analysis%s %d ms/s at %.1f fps",
                    front ? "front" : "back", size.get(), idleCpu, callbackCpu,
                    framesCounted * 1000f / WINDOW_MILLIS, buffers.count(), frames.get(),
                    analyzing ? "" : " (unsupported)", analysisCpu,
                    analyzedCounted * 1000f / WINDOW_MILLIS));
            assertTrue("no preview frames", frames.get() > 0);
            assertTrue("a buffer of its own for each frame: " + buffers.count() + " over "
                    + frames.get() + " frames", buffers.count() <= MAX_BUFFERS);
        }
    }

    /**
     * Counts the distinct arrays it is shown without keeping any of them alive. A reader that kept
     * every frame's array would hold a frame's worth of heap per frame, and starve the camera's own
     * allocations of the memory a reader that lets go leaves them.
     */
    private static final class DistinctArrays {
        /** The arrays seen so far that are still alive, held weakly. */
        private final List<WeakReference<byte[]>> mSeen = new ArrayList<>();
        /** How many distinct arrays it has been shown. */
        private int mCount;

        /** Counts {@code array} if it is one it has not been shown before. */
        synchronized void add(byte[] array) {
            for (Iterator<WeakReference<byte[]>> it = mSeen.iterator(); it.hasNext(); ) {
                byte[] seen = it.next().get();
                if (seen == array) {
                    return;
                }
                if (seen == null) {
                    // A collected array cannot come back, so it never needs comparing again.
                    it.remove();
                }
            }
            mSeen.add(new WeakReference<>(array));
            mCount++;
        }

        /** How many distinct arrays it has been shown. */
        synchronized int count() {
            return mCount;
        }
    }

    /** Opens the activity's camera and waits until it can be used. */
    private static CameraView open(ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
            camera.setOnCameraStateChangedListener(new CameraView.OnCameraStateChangedListener() {
                @Override
                public void onCameraOpened() {
                    opened.countDown();
                }

                @Override
                public void onCameraClosed() {}
            });
            if (camera.isOpen()) {
                opened.countDown();
            } else {
                camera.open();
            }
        });
        assertTrue("the old API did not open " + DeviceState.whyTheCameraMightNotOpen(),
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertNotNull(held.get());
        return held.get();
    }

    /** Waits for the camera to be open on the lens facing this way. */
    private static void awaitLens(CameraView camera, boolean front) {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (!onMain(() -> camera.isUsingFrontFacingCamera() == front && camera.isOpen())
                && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50);
        }
        assertTrue("the lens never switched",
                onMain(() -> camera.isUsingFrontFacingCamera() == front));
    }

    /** The view's backend, which the frame listener is set on directly. */
    private static ICameraModule module(CameraView camera) throws ReflectiveOperationException {
        Field field = CameraView.class.getDeclaredField("mCameraModule");
        field.setAccessible(true);
        return (ICameraModule) field.get(camera);
    }

    /** Sets the backend's frame listener, which only the library's own readers use. */
    private static void listen(ICameraModule module, ICameraModule.PreviewFrameListener listener) {
        try {
            Method method = ICameraModule.class.getDeclaredMethod(
                    "setPreviewFrameListener", ICameraModule.PreviewFrameListener.class);
            method.setAccessible(true);
            assertTrue("the old API takes a frame listener",
                    (Boolean) method.invoke(module, listener));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** The process's CPU time over the window, per second. */
    private static long cpuMillisPerSecond() {
        long before = Process.getElapsedCpuTime();
        SystemClock.sleep(WINDOW_MILLIS);
        return (Process.getElapsedCpuTime() - before) * 1000 / WINDOW_MILLIS;
    }
}
