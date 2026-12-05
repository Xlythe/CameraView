package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.UiAutomation;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.R;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * CameraFragment on a device whose app holds the camera permission and not the microphone's
 * (#450): the camera shows, the first hold asks for the microphone, and once it is granted the
 * next hold records.
 *
 * <p>Revoking a permission from a running app ends its process, which here is the test's own, so
 * the test can't take the microphone away itself. It runs on an install made without granting
 * permissions, with only the camera granted before it starts, and skips otherwise. It grants the
 * microphone itself, as the person would in the dialog the hold brings up.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class CameraFragmentPermissionDeviceTest {
    /** The tag this logs under. */
    private static final String TAG = "FragmentPermissions";
    /** How long the camera, the dialog and the video are each given. */
    private static final long TIMEOUT_SECONDS = 20;
    /** How long the recording runs. */
    private static final long RECORD_MILLIS = 2_000;

    @Before
    public void startWithTheCameraAlone() {
        DeviceState.assumeATestableCamera();
        Assume.assumeTrue("runtime permissions start at API 23", Build.VERSION.SDK_INT >= 23);
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeFalse("install the test without granting permissions (no -g), so it starts"
                        + " without the microphone",
                granted(context, Manifest.permission.RECORD_AUDIO));
        if (!granted(context, Manifest.permission.CAMERA)) {
            automation().grantRuntimePermission(context.getPackageName(),
                    Manifest.permission.CAMERA);
        }
        assertTrue(granted(context, Manifest.permission.CAMERA));
    }

    @Test
    public void theCameraShowsWithoutTheMicrophoneWhichTheFirstHoldAsksFor() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        try (ActivityScenario<FragmentTestActivity> scenario =
                     ActivityScenario.launch(FragmentTestActivity.class)) {
            AtomicReference<TestCameraFragment> fragment = new AtomicReference<>();
            scenario.onActivity(activity -> fragment.set(activity.getFragment()));
            assertTrue("the camera opens with the camera permission alone",
                    fragment.get().opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            scenario.onActivity(activity -> {
                View root = fragment.get().requireView();
                assertEquals(View.VISIBLE, root.findViewById(R.id.layout_camera).getVisibility());
                assertEquals(View.GONE,
                        root.findViewById(R.id.layout_permissions).getVisibility());
            });

            // The first hold asks for the microphone, which brings up the system's dialog.
            hold(scenario, fragment.get(), 0);
            String dialog = awaitTopActivity("permission", TIMEOUT_SECONDS);
            Log.i(TAG, "the first hold brought up " + dialog);
            assertTrue("the first hold asks for the microphone: " + dialog,
                    dialog.contains("permission"));
            assertEquals("and records nothing", 0, fragment.get().recordStarts.get());

            // The person allows it.
            automation().grantRuntimePermission(context.getPackageName(),
                    Manifest.permission.RECORD_AUDIO);
            SystemClock.sleep(1_000);
            if (resumedActivity().toLowerCase(Locale.US).contains("permission")) {
                // Granted outside it, the dialog is still up, and goes back to the app.
                shell("input keyevent KEYCODE_BACK");
            }
            long deadline = SystemClock.uptimeMillis()
                    + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
            while (fragment.get().permissionResults.get() == 0
                    && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(100);
            }
            assertEquals("the answer comes back to the fragment", 1,
                    fragment.get().permissionResults.get());
            assertEquals(Arrays.asList(Manifest.permission.RECORD_AUDIO),
                    Arrays.asList(fragment.get().lastResultPermissions.get()));
            AtomicBoolean cameraShown = new AtomicBoolean();
            scenario.onActivity(activity -> cameraShown.set(fragment.get().requireView()
                    .findViewById(R.id.layout_camera).getVisibility() == View.VISIBLE));
            assertTrue("the camera stays", cameraShown.get());
            awaitCameraOpen(scenario, fragment.get());

            // The next hold records, with sound.
            hold(scenario, fragment.get(), RECORD_MILLIS);
            assertEquals("the next hold records", 1, fragment.get().recordStarts.get());
            assertTrue("the video is filed", fragment.get().videoSaved.await(TIMEOUT_SECONDS,
                    TimeUnit.SECONDS));
            Uri video = fragment.get().savedVideo.get();
            assertNotNull(video);
            Log.i(TAG, "the second hold recorded " + video);
            assertEquals(0, fragment.get().failures.get());
            assertTrue("the video was ours to delete",
                    context.getContentResolver().delete(video, null, null) > 0);
        }
    }

    /** Holds the capture button past a long press, then for {@code millis} more, and lets go. */
    private static void hold(@NonNull ActivityScenario<FragmentTestActivity> scenario,
            @NonNull TestCameraFragment fragment, long millis) {
        long down = SystemClock.uptimeMillis();
        scenario.onActivity(activity -> touch(fragment, MotionEvent.ACTION_DOWN, down, down));
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 300 + millis);
        scenario.onActivity(activity -> touch(fragment, MotionEvent.ACTION_UP, down,
                SystemClock.uptimeMillis()));
    }

    private static void touch(@NonNull TestCameraFragment fragment, int action, long down,
            long now) {
        View capture = fragment.requireView().findViewById(R.id.capture);
        MotionEvent event = MotionEvent.obtain(down, now, action, capture.getWidth() / 2f,
                capture.getHeight() / 2f, 0);
        capture.dispatchTouchEvent(event);
        event.recycle();
    }

    /** Waits for the camera to be open again, once the dialog has gone. */
    private static void awaitCameraOpen(@NonNull ActivityScenario<FragmentTestActivity> scenario,
            @NonNull TestCameraFragment fragment) {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        AtomicBoolean open = new AtomicBoolean();
        while (SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity(activity -> open.set(fragment.requireView()
                    .<CameraView>findViewById(R.id.camera).isOpen()));
            if (open.get()) {
                return;
            }
            SystemClock.sleep(100);
        }
        throw new AssertionError("the camera did not open again");
    }

    /** Waits for the resumed activity's name to contain this, and says what it is. */
    @NonNull
    private static String awaitTopActivity(@NonNull String part, long seconds)
            throws IOException {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(seconds);
        String top = "";
        while (SystemClock.uptimeMillis() < deadline) {
            top = resumedActivity();
            if (top.toLowerCase(Locale.US).contains(part)) {
                return top;
            }
            SystemClock.sleep(200);
        }
        return top;
    }

    /** The activity the system has resumed, as the activity manager names it. */
    @NonNull
    private static String resumedActivity() throws IOException {
        for (String line : shell("dumpsys activity activities").split("\n")) {
            if (line.contains("ResumedActivity")) {
                return line.trim();
            }
        }
        return "";
    }

    private static boolean granted(@NonNull Context context, @NonNull String permission) {
        return ContextCompat.checkSelfPermission(context, permission)
                == PackageManager.PERMISSION_GRANTED;
    }

    @NonNull
    private static UiAutomation automation() {
        return InstrumentationRegistry.getInstrumentation().getUiAutomation();
    }

    @NonNull
    private static String shell(@NonNull String command) throws IOException {
        ParcelFileDescriptor output = automation().executeShellCommand(command);
        StringBuilder text = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(output.getFileDescriptor())))) {
            String line;
            while ((line = reader.readLine()) != null) {
                text.append(line).append('\n');
            }
        }
        output.close();
        return text.toString();
    }
}
