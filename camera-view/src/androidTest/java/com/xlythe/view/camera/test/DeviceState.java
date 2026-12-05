package com.xlythe.view.camera.test;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import org.junit.Assume;
import org.junit.AssumptionViolatedException;
import org.junit.rules.TestRule;
import org.junit.runners.model.Statement;
import com.xlythe.view.camera.CameraView;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * What the device has to be for a camera test to mean anything.
 *
 * <p>A camera needs a visible window to put its preview in, so the state of the screen decides
 * whether these tests are testing the library or the lock screen. {@link CameraTestActivity}
 * turns the screen on and asks the keyguard to stand aside, which covers everything except a
 * device with a real PIN - and that one is worth saying out loud, because the alternative is six
 * tests timing out thirty seconds at a time and blaming the backend.</p>
 */
public final class DeviceState {
    /** The log tag for what these checks report. */
    private static final String TAG = "DeviceState";
    /** The fake camera HAL in emulator images older than API 29. */
    private static final String CAMERA_HAL_TAG = "EmulatedCamera_FakeCamera3";
    /** Where cameraserver logs what it saw of the HAL. */
    private static final String CAMERA_DEVICE_TAG = "Camera3-Device";
    /**
     * What is logged when that HAL has stopped completing capture requests:
     * <ul>
     *   <li>by the HAL, its readout falling behind;</li>
     *   <li>by the HAL, a picture asked for while the last one's JPEG has not come back from its
     *   compressor in five seconds, which also fails the camera device;</li>
     *   <li>by cameraserver, the HAL not handing back the requests in flight before a new
     *   session, which fails the camera device. The HAL's own line for that stall can come only
     *   after the test has failed. The newer emulated HAL stalls this way too.</li>
     * </ul>
     */
    private static final String[] CAMERA_HAL_STALLS = {
            "waitForReadout: Timed out waiting for in-flight queue to shrink",
            "processCaptureRequest: Timeout waiting for JPEG compression to complete!",
            "waitUntilDrainedLocked: Error waiting for HAL to drain",
    };
    /** The tag this library logs under. */
    private static final String LIBRARY_TAG = "CameraView";
    /** Room in the log for two tests' worth of camera logging, which is what is searched. */
    private static final String LOG_BUFFER_SIZE = "16M";

    /** When the test before the running one started, in epoch milliseconds, or 0 before any. */
    private static long sPreviousTestStartedAt;
    /** Whether the log buffer has been enlarged yet in this process. */
    private static boolean sLogBufferEnlarged;

    private DeviceState() {}

    /**
     * Turns the flash off for a test that does not care about it, from any thread.
     *
     * <p>Separate from the tests so there is one place to look when a run starts flashing.</p>
     */
    static void turnTheFlashOff(@NonNull CameraView camera) {
        onMain(() -> camera.setFlash(CameraView.Flash.OFF));
    }

    /**
     * Runs the work on the main thread and waits for it, at once if this is the main thread.
     * Whatever it throws is thrown here, a checked exception wrapped in a RuntimeException.
     *
     * <p>CameraView is used on the main thread: a setter called from another thread is posted
     * there, and a getter read from one may not have seen it yet. The work must not wait for a
     * camera callback, since those arrive on the main thread it is holding.</p>
     */
    public static void onMain(@NonNull Runnable work) {
        onMain(() -> {
            work.run();
            return null;
        });
    }

    /** {@link #onMain(Runnable)} for work with a result, which is returned. */
    public static <T> T onMain(@NonNull Callable<T> work) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return call(work);
        }
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            try {
                result.set(call(work));
            } catch (Throwable thrown) {
                failure.set(thrown);
            }
        });
        // Only these two are left once call() has wrapped the checked ones.
        if (failure.get() instanceof RuntimeException) {
            throw (RuntimeException) failure.get();
        }
        if (failure.get() instanceof Error) {
            throw (Error) failure.get();
        }
        return result.get();
    }

    /** Calls the work, wrapping a checked exception in a RuntimeException. */
    private static <T> T call(@NonNull Callable<T> work) {
        try {
            return work.call();
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Exception failure) {
            throw new RuntimeException(failure);
        }
    }

    /**
     * Skips a test whose whole point is to light the lamp, when someone has asked for a dark run.
     *
     * <p>Pass {@code -Pandroid.testInstrumentationRunnerArguments.lamp=off} and nothing in the
     * suite lights up. The default is to run it, because a torch that never turns on is a torch
     * nobody is testing - but a person sitting next to the phone gets to say otherwise.</p>
     */
    static void assumeTheLampMayBeLit() {
        String lamp = InstrumentationRegistry.getArguments().getString("lamp");
        Assume.assumeFalse("a dark run was asked for with -Plamp=off", "off".equals(lamp));
    }

    /** Skips unless there is a camera to test and a screen to show it on. */
    static void assumeATestableCamera() {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue("no camera on this device",
                context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY));

        KeyguardManager keyguard = ContextCompat.getSystemService(context, KeyguardManager.class);
        Assume.assumeFalse("this device is locked with a PIN, pattern or password, so no window"
                        + " can become visible and no camera can open - unlock it and run again",
                keyguard != null && isSecure(keyguard) && keyguard.isKeyguardLocked());
    }

    /** Whether a PIN, pattern or password locks the device; before API 23, a locked SIM too. */
    private static boolean isSecure(@NonNull KeyguardManager keyguard) {
        return Build.VERSION.SDK_INT >= 23
                ? keyguard.isDeviceSecure() : keyguard.isKeyguardSecure();
    }

    /**
     * Whether this is an emulator rather than a phone.
     *
     * <p>Only worth asking where an emulator is known to behave differently from every device,
     * and the difference is the emulator's rather than the library's.</p>
     */
    public static boolean isEmulator() {
        return Build.FINGERPRINT.startsWith("generic")
                || Build.FINGERPRINT.startsWith("unknown")
                || Build.FINGERPRINT.contains("emulator")
                || Build.HARDWARE.equals("goldfish")
                || Build.HARDWARE.equals("ranchu")
                || Build.PRODUCT.contains("sdk");
    }

    /**
     * Whether the camera can fill YUV_420_888 buffers without taking the device down.
     *
     * <p>Not on an emulator older than API 29: its graphics allocator logs that it is taking an
     * experimental path for the format, and the emulator process exits or hangs, so every test
     * after it is lost to "device offline". The library asks for those buffers to analyze frames
     * and scan barcodes, and the old camera API asks for them itself to record or stream. An app
     * cannot crash the emulator, and the same tests pass on the API 37 emulator, so there is
     * nothing here for the library to fix.</p>
     */
    public static boolean canFillYuvBuffers() {
        return !(isEmulator() && Build.VERSION.SDK_INT < 29);
    }

    /** Skips a test that needs {@link #canFillYuvBuffers}. */
    public static void assumeYuvBuffersWork() {
        Assume.assumeTrue("this emulator dies filling YUV_420_888 buffers", canFillYuvBuffers());
    }

    /**
     * Whether a backend can record or stream here.
     *
     * <p>The old camera API records and streams from YUV_420_888 buffers it has the camera fill,
     * so on an emulator that cannot fill them a recording takes the emulator down: the graphics
     * allocator logs its experimental path and adb loses the device, along with every test still
     * to run. The other two backends hand the camera an encoder's surface and record here.</p>
     */
    public static boolean canRecord(@NonNull CameraView.Backend backend) {
        return backend != CameraView.Backend.LEGACY || canFillYuvBuffers();
    }

    /** Skips a test that records or streams, when {@link #canRecord} says the backend cannot. */
    public static void assumeTheBackendCanRecord(@NonNull CameraView.Backend backend) {
        Assume.assumeTrue("this emulator dies when the old camera API fills YUV_420_888 buffers"
                + " to record or stream", canRecord(backend));
    }

    /**
     * Skips a test that failed because the emulator's camera HAL stalled.
     *
     * <p>The fake camera HAL in emulator images older than API 29 stops completing capture requests
     * at random on a slow host: it or cameraserver logs one of {@link #CAMERA_HAL_STALLS}, the
     * camera device fails, and cameraserver then takes seconds to close it. Whichever test had the
     * camera fails, and so can the next one, whose open collides with that close. A failing test is
     * skipped only when that stall was logged while it or the test before it ran; every other
     * failure still fails, and on a phone the rule does nothing.</p>
     *
     * <p>The emulated HAL in newer images does the same when a frame reader falls behind for half
     * a second: it gives up on finding a buffer for a request ("waiting for refill timeout"),
     * never completes that request, even through a flush, and cameraserver fails the device
     * waiting for it to drain, with the same line.</p>
     */
    @NonNull
    public static TestRule skipWhenTheEmulatorCameraHalStalls() {
        return (base, description) -> new Statement() {
            @Override
            public void evaluate() throws Throwable {
                long startedAt = System.currentTimeMillis();
                long since = sPreviousTestStartedAt == 0 ? startedAt : sPreviousTestStartedAt;
                sPreviousTestStartedAt = startedAt;
                if (!hasTheStallingCameraHal()) {
                    base.evaluate();
                    return;
                }
                enlargeTheLogBuffer();
                try {
                    base.evaluate();
                } catch (AssumptionViolatedException skipped) {
                    throw skipped;
                } catch (Throwable failure) {
                    String stall = theCameraHalStallSince(since);
                    if (stall != null) {
                        throw new AssumptionViolatedException("this emulator's camera HAL stopped"
                                + " completing capture requests: " + stall, failure);
                    }
                    throw failure;
                }
            }
        };
    }

    /** Whether this is an emulator, whose camera HAL stalls. */
    private static boolean hasTheStallingCameraHal() {
        return isEmulator();
    }

    private static void enlargeTheLogBuffer() throws IOException {
        if (!sLogBufferEnlarged) {
            shell("logcat -G " + LOG_BUFFER_SIZE);
            sLogBufferEnlarged = true;
        }
    }

    /** What was logged of a camera HAL stall at or after the given epoch time, or null. */
    @Nullable
    private static String theCameraHalStallSince(long sinceMillis) throws IOException {
        // Epoch stamps arrived with Android 7.0. Before it, logcat turns that format down and
        // prints nothing, so the time format is read instead.
        boolean epoch = Build.VERSION.SDK_INT >= 24;
        String format = epoch ? "epoch" : "time";
        for (String line : shell("logcat -d -v " + format + " -s " + CAMERA_HAL_TAG + ":E "
                + CAMERA_DEVICE_TAG + ":E").split("\n")) {
            String stall = stallIn(line);
            if (stall == null) {
                continue;
            }
            Long loggedAt = epoch ? epochMillisOf(line) : timeMillisOf(line);
            if (loggedAt != null && loggedAt >= sinceMillis) {
                return stall;
            }
        }
        return null;
    }

    /**
     * When the library last logged a line containing the text, at or after the given epoch
     * time, in epoch milliseconds, or 0 if it has not.
     */
    static long lastLibraryLogSince(@NonNull String text, long sinceMillis) throws IOException {
        enlargeTheLogBuffer();
        boolean epoch = Build.VERSION.SDK_INT >= 24;
        String format = epoch ? "epoch" : "time";
        long last = 0;
        for (String line : shell("logcat -d -v " + format + " -s " + LIBRARY_TAG + ":D")
                .split("\n")) {
            if (!line.contains(text)) {
                continue;
            }
            Long loggedAt = epoch ? epochMillisOf(line) : timeMillisOf(line);
            if (loggedAt != null && loggedAt >= sinceMillis) {
                last = Math.max(last, loggedAt);
            }
        }
        return last;
    }

    /** When an epoch-format line was logged, or null for a line logcat wrapped. */
    @Nullable
    private static Long epochMillisOf(@NonNull String line) {
        try {
            // It starts with the seconds since 1970, to the millisecond.
            double seconds = Double.parseDouble(line.trim().split("\\s+", 2)[0]);
            return (long) (seconds * 1000);
        } catch (NumberFormatException notAStamp) {
            return null;
        }
    }

    /**
     * When a time-format line was logged, or null for a line logcat wrapped. It starts with the
     * month, day and local time to the millisecond, but no year: this year, unless that puts it
     * in the future, as it would a line from late December read in January.
     */
    @Nullable
    private static Long timeMillisOf(@NonNull String line) {
        String[] parts = line.trim().split("\\s+", 3);
        if (parts.length < 2) {
            return null;
        }
        Calendar now = Calendar.getInstance();
        SimpleDateFormat stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
        try {
            Date logged = stamp.parse(now.get(Calendar.YEAR) + "-" + parts[0] + " " + parts[1]);
            if (logged == null) {
                return null;
            }
            Calendar at = Calendar.getInstance();
            at.setTime(logged);
            if (at.after(now)) {
                at.add(Calendar.YEAR, -1);
            }
            return at.getTimeInMillis();
        } catch (ParseException notAStamp) {
            return null;
        }
    }

    /** Which of {@link #CAMERA_HAL_STALLS} a log line reports, or null. */
    @Nullable
    private static String stallIn(@NonNull String line) {
        for (String stall : CAMERA_HAL_STALLS) {
            if (line.contains(stall)) {
                return stall;
            }
        }
        return null;
    }

    /** How long a test waits for its window to take input before it gives up. */
    private static final long INPUT_FOCUS_TIMEOUT_MILLIS = 60_000;

    /** How often the screen is cleared and looked at again while waiting for focus. */
    private static final long INPUT_FOCUS_POLL_MILLIS = 2_000;

    /**
     * Waits until the activity's window has input focus, clearing what stands in front of it:
     * the keyguard, and system dialogs such as an ANR prompt from a freshly booted emulator.
     *
     * <p>A touch injected while another window is on top goes to that window, or is refused as
     * aimed at a window the test does not own. Either way the test fails for a reason that is
     * not its own.</p>
     */
    public static void awaitInputFocus(@NonNull ActivityScenario<? extends Activity> scenario)
            throws IOException {
        long deadline = SystemClock.uptimeMillis() + INPUT_FOCUS_TIMEOUT_MILLIS;
        while (true) {
            AtomicBoolean focused = new AtomicBoolean();
            scenario.onActivity(activity -> focused.set(activity.hasWindowFocus()));
            if (focused.get()) {
                return;
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                throw new AssertionError("the test's window never took input focus; in front of"
                        + " it: " + focusedWindow());
            }
            Log.w(TAG, "Waiting for input focus, held by " + focusedWindow());
            shell("input keyevent KEYCODE_WAKEUP");
            shell("wm dismiss-keyguard");
            shell("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS");
            SystemClock.sleep(INPUT_FOCUS_POLL_MILLIS);
        }
    }

    /** The window that has input focus, as the window manager reports it. */
    @NonNull
    private static String focusedWindow() throws IOException {
        for (String line : shell("dumpsys window").split("\n")) {
            if (line.contains("mCurrentFocus")) {
                return line.trim();
            }
        }
        return "unknown";
    }

    /** Runs a command as the shell user, which may read and size the log, and returns its output. */
    @NonNull
    private static String shell(@NonNull String command) throws IOException {
        ParcelFileDescriptor output = InstrumentationRegistry.getInstrumentation()
                .getUiAutomation().executeShellCommand(command);
        StringBuilder text = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new ParcelFileDescriptor.AutoCloseInputStream(output), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                text.append(line).append('\n');
            }
        }
        return text.toString();
    }

    /** What to tell someone whose camera never opened, which is usually about the screen. */
    static String whyTheCameraMightNotOpen() {
        Context context = ApplicationProvider.getApplicationContext();
        PowerManager power = ContextCompat.getSystemService(context, PowerManager.class);
        KeyguardManager keyguard = ContextCompat.getSystemService(context, KeyguardManager.class);
        return "(screen interactive: " + (power != null && power.isInteractive())
                + ", keyguard locked: " + (keyguard != null && keyguard.isKeyguardLocked()) + ")";
    }
}
