package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Activity;
import android.app.UiAutomation;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.hardware.display.DisplayManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.R;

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
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Turning the device a half turn, from landscape to the other landscape, with the camera open,
 * in a View, in a CameraFragment and in Compose: a turn that changes neither the view's size nor
 * the activity, so the view has to notice it itself. The camera stays open, and the preview turns
 * half way round.
 *
 * <p>The device is turned by the activity's requested orientation, landscape and then the other
 * landscape, which turns the device's own screen as holding it the other way does. The emulator's
 * camera doesn't move as its screen turns, so the frame the camera sends is the same before and
 * after; turned correctly, the preview then shows it half a turn round, and left alone it shows
 * it as it was. Each frame is compared with the one before, as it was and turned half way round.
 * The frames are kept in the test app's external files, in rotation-proof.</p>
 */
@RunWith(Parameterized.class)
public final class RotationDeviceTest {
    private static final String TAG = "RotationDevice";

    /** How long a camera is given to open, and the screen to turn. */
    private static final long OPEN_SECONDS = 30;

    /** How long the preview is given to settle after the turn. */
    private static final long SETTLE_MILLIS = 2_000;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend mBackend;

    public RotationDeviceTest(@NonNull CameraView.Backend backend) {
        mBackend = backend;
    }

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Before
    public void setUp() {
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(mBackend);
    }

    @After
    public void tearDown() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void aViewTurnsItsPreviewWithoutClosingTheCamera() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            holdInLandscape(scenario);
            AtomicInteger closes = new AtomicInteger();
            AtomicReference<CameraView> view = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override public void onCameraOpened() {}

                            @Override public void onCameraClosed() {
                                closes.incrementAndGet();
                            }
                        });
                camera.open();
                view.set(camera);
            });
            assertTurnsHalfway(scenario, view.get(), closes, "view");
        }
    }

    @Test
    public void aFragmentTurnsItsPreviewWithoutClosingTheCamera() throws Exception {
        try (ActivityScenario<FragmentTestActivity> scenario =
                     ActivityScenario.launch(FragmentTestActivity.class)) {
            // From portrait this makes the activity, and so the fragment, again.
            holdInLandscape(scenario);
            AtomicReference<TestCameraFragment> fragment = new AtomicReference<>();
            scenario.onActivity(activity -> fragment.set(activity.getFragment()));
            CameraView camera = DeviceState.onMain(
                    () -> fragment.get().requireView().findViewById(R.id.camera));
            assertTurnsHalfway(scenario, camera, fragment.get().closes, "fragment");
        }
    }

    @Test
    public void composeTurnsItsPreviewWithoutClosingTheCamera() throws Exception {
        try (ActivityScenario<ComposeCameraTestActivity> scenario =
                     ActivityScenario.launch(ComposeCameraTestActivity.class)) {
            holdInLandscape(scenario);
            AtomicReference<CameraView> view = new AtomicReference<>();
            long deadline = SystemClock.elapsedRealtime() + OPEN_SECONDS * 1000;
            while (view.get() == null && SystemClock.elapsedRealtime() < deadline) {
                scenario.onActivity(activity -> view.set(
                        findCameraView(activity.getWindow().getDecorView())));
                SystemClock.sleep(100);
            }
            assertNotNull("the composition shows a CameraView", view.get());
            // Compose keeps the view's listener for itself, so a close is caught by watching.
            AtomicInteger closes = new AtomicInteger();
            AtomicBoolean watching = new AtomicBoolean(true);
            Thread watcher = new Thread(() -> {
                boolean wasOpen = false;
                while (watching.get()) {
                    boolean open = DeviceState.onMain(view.get()::isOpen);
                    if (wasOpen && !open) {
                        closes.incrementAndGet();
                    }
                    wasOpen = open;
                    SystemClock.sleep(10);
                }
            });
            watcher.start();
            try {
                assertTurnsHalfway(scenario, view.get(), closes, "compose");
            } finally {
                watching.set(false);
                watcher.join();
            }
        }
    }

    /**
     * Waits for the camera to show frames at a quarter turn, turns the device to the other
     * landscape, and checks the camera stayed open and the preview turned half way round.
     */
    private <A extends Activity> void assertTurnsHalfway(@NonNull ActivityScenario<A> scenario,
            @NonNull CameraView camera, @NonNull AtomicInteger closes, @NonNull String kind)
            throws Exception {
        awaitOpen(camera);
        SystemClock.sleep(SETTLE_MILLIS);
        AtomicReference<A> before = new AtomicReference<>();
        scenario.onActivity(before::set);
        Bitmap first = awaitFrame(camera);
        int closesBefore = closes.get();

        int held = deviceRotation();
        scenario.onActivity(activity -> activity.setRequestedOrientation(
                ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE));
        awaitDeviceRotation((held + 180) % 360);
        SystemClock.sleep(SETTLE_MILLIS);

        AtomicReference<A> after = new AtomicReference<>();
        scenario.onActivity(after::set);
        assertSame("a half turn keeps the activity", before.get(), after.get());
        Bitmap second = awaitFrame(camera);
        double asItWas = difference(first, second);
        double turned = difference(rotateHalfway(first), second);
        String label = String.format(Locale.US, "%s-%s", kind, mBackend);
        save(label + "-before.png", first);
        save(label + "-after.png", second);
        Log.i(TAG, String.format(Locale.US, "%s: closes %d, difference as it was %.1f, turned"
                + " %.1f", label, closes.get() - closesBefore, asItWas, turned));
        assertEquals("the camera stayed open", closesBefore, closes.get());
        assertTrue(camera.isOpen());
        assertTrue(String.format(Locale.US, "the preview turned half way round (as it was %.1f,"
                + " turned %.1f)", asItWas, turned), turned * 2 < asItWas);
    }

    /**
     * Turns the device to landscape before the camera opens. From portrait that makes the
     * activity again, which the scenario follows.
     */
    private static <A extends Activity> void holdInLandscape(
            @NonNull ActivityScenario<A> scenario) {
        scenario.onActivity(activity -> activity.setRequestedOrientation(
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE));
        long deadline = SystemClock.elapsedRealtime() + OPEN_SECONDS * 1000;
        while (deviceRotation() % 180 == 0 && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(100);
        }
        assertTrue("the device turned to landscape", deviceRotation() % 180 != 0);
        SystemClock.sleep(SETTLE_MILLIS);
    }

    /** The device screen's rotation, in degrees. */
    private static int deviceRotation() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY)
                .getRotation() * 90;
    }

    private static void awaitOpen(@NonNull CameraView camera) {
        long deadline = SystemClock.elapsedRealtime() + OPEN_SECONDS * 1000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (DeviceState.onMain(camera::isOpen)) {
                return;
            }
            SystemClock.sleep(100);
        }
        throw new AssertionError("the camera never opened");
    }

    /** Waits for the device's own screen to reach a rotation. */
    private static void awaitDeviceRotation(int degrees) {
        Display display = InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        long deadline = SystemClock.elapsedRealtime() + OPEN_SECONDS * 1000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (display.getRotation() * 90 == degrees) {
                return;
            }
            SystemClock.sleep(100);
        }
        throw new AssertionError("the device never turned to " + degrees);
    }

    /**
     * What the preview shows on screen, from a screenshot cut to the view, once it shows more
     * than a blank: what the user sees, however the backend turned it.
     */
    @NonNull
    private static Bitmap awaitFrame(@NonNull CameraView camera) {
        long deadline = SystemClock.elapsedRealtime() + OPEN_SECONDS * 1000;
        while (SystemClock.elapsedRealtime() < deadline) {
            int[] where = DeviceState.onMain(() -> {
                int[] location = new int[2];
                camera.getLocationOnScreen(location);
                return new int[] {location[0], location[1], camera.getWidth(), camera.getHeight()};
            });
            Bitmap screen = uiAutomation().takeScreenshot();
            if (screen != null && where[2] > 0 && where[3] > 0
                    && where[0] + where[2] <= screen.getWidth()
                    && where[1] + where[3] <= screen.getHeight()) {
                Bitmap frame = Bitmap.createBitmap(screen, where[0], where[1], where[2], where[3]);
                if (varies(frame)) {
                    return frame;
                }
            }
            SystemClock.sleep(250);
        }
        throw new AssertionError("the preview showed nothing");
    }

    /** Mean absolute difference per channel, over a coarse grid, of two frames of one size. */
    private static double difference(@NonNull Bitmap a, @NonNull Bitmap b) {
        double sum = 0;
        int count = 0;
        int width = Math.min(a.getWidth(), b.getWidth());
        int height = Math.min(a.getHeight(), b.getHeight());
        for (int y = height / 8; y < height * 7 / 8; y += Math.max(1, height / 48)) {
            for (int x = width / 8; x < width * 7 / 8; x += Math.max(1, width / 48)) {
                int p = a.getPixel(x, y);
                int q = b.getPixel(x, y);
                sum += Math.abs(((p >> 16) & 0xff) - ((q >> 16) & 0xff))
                        + Math.abs(((p >> 8) & 0xff) - ((q >> 8) & 0xff))
                        + Math.abs((p & 0xff) - (q & 0xff));
                count += 3;
            }
        }
        return sum / count;
    }

    @NonNull
    private static Bitmap rotateHalfway(@NonNull Bitmap bitmap) {
        Matrix matrix = new Matrix();
        matrix.setRotate(180, bitmap.getWidth() / 2f, bitmap.getHeight() / 2f);
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix,
                false);
    }

    private static boolean varies(@NonNull Bitmap bitmap) {
        int first = bitmap.getPixel(bitmap.getWidth() / 2, bitmap.getHeight() / 2);
        for (int y = 0; y < bitmap.getHeight(); y += Math.max(1, bitmap.getHeight() / 16)) {
            for (int x = 0; x < bitmap.getWidth(); x += Math.max(1, bitmap.getWidth() / 16)) {
                if (bitmap.getPixel(x, y) != first) {
                    return true;
                }
            }
        }
        return false;
    }

    @Nullable
    private static CameraView findCameraView(@NonNull View view) {
        if (view instanceof CameraView) {
            return (CameraView) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                CameraView found = findCameraView(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static void save(@NonNull String name, @NonNull Bitmap bitmap) {
        File directory = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getExternalFilesDir(null), "rotation-proof");
        directory.mkdirs();
        try (FileOutputStream out = new FileOutputStream(new File(directory, name))) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (IOException e) {
            Log.w(TAG, "Could not keep " + name, e);
        }
    }

    @NonNull
    private static UiAutomation uiAutomation() {
        return InstrumentationRegistry.getInstrumentation().getUiAutomation();
    }
}
