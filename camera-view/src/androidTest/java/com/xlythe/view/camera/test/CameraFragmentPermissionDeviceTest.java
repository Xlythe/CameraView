package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.accessibilityservice.AccessibilityServiceInfo;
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
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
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
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * CameraFragment's permissions on a device (#450), answered in the system's own dialogs: the
 * prompt asks for the camera and the microphone together, the camera shows with the camera
 * alone, a hold without the microphone asks for it again, and once Android stops asking a hold
 * takes a picture.
 *
 * <p>Revoking a permission from a running app ends its process, which here is the test's own, so
 * no test can take a permission back. Each one starts from an install that holds neither the
 * camera nor the microphone and has never been asked for them, and skips otherwise: run each on
 * its own, after {@code pm revoke} and {@code pm clear-permission-flags ... user-set user-fixed}
 * for both.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class CameraFragmentPermissionDeviceTest {
    /** The tag this logs under. */
    private static final String TAG = "FragmentPermissions";
    /** How long the camera, a dialog and a capture are each given. */
    private static final long TIMEOUT_SECONDS = 20;
    /** How long a recording runs. */
    private static final long RECORD_MILLIS = 2_000;
    /** How long a hold is watched for a dialog that shouldn't come. */
    private static final long NO_DIALOG_MILLIS = 3_000;
    /** The permission dialog's button that allows while the app is in use. */
    private static final String ALLOW = "permission_allow_foreground_only_button";
    /**
     * The permission dialog's buttons that turn the permission down: the first time, and once it
     * has been turned down before.
     */
    private static final String[] DENY =
            {"permission_deny_button", "permission_deny_and_dont_ask_again_button"};

    @Before
    public void startWithNothingGranted() {
        DeviceState.assumeATestableCamera();
        Assume.assumeTrue("the dialogs start at API 23", Build.VERSION.SDK_INT >= 23);
        Assume.assumeTrue("the dialogs are told apart by their English words",
                Locale.getDefault().getLanguage().equals("en"));
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeFalse("install the test without granting permissions (no -g), and revoke"
                        + " them between tests",
                granted(context, Manifest.permission.CAMERA)
                        || granted(context, Manifest.permission.RECORD_AUDIO));
        // The dialog's buttons are found by id, which accessibility reports only when asked.
        UiAutomation automation = automation();
        AccessibilityServiceInfo info = automation.getServiceInfo();
        info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
        automation.setServiceInfo(info);
    }

    /** The microphone turned down at the prompt is asked for on the first hold, then records. */
    @Test
    public void aMicrophoneTurnedDownAtThePromptIsAskedForOnTheFirstHold() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        try (ActivityScenario<FragmentTestActivity> scenario =
                     ActivityScenario.launch(FragmentTestActivity.class)) {
            TestCameraFragment fragment = fragmentOf(scenario);
            answerThePrompt(scenario, fragment, true, false);
            assertTrue(granted(context, Manifest.permission.CAMERA));
            assertFalse(granted(context, Manifest.permission.RECORD_AUDIO));
            assertCameraShown(scenario, fragment);

            // The first hold asks for the microphone again, in the system's dialog.
            hold(scenario, fragment, 0);
            answerTheMicrophone(true);
            awaitResults(fragment, 2);
            assertEquals(Arrays.asList(Manifest.permission.RECORD_AUDIO),
                    Arrays.asList(fragment.lastResultPermissions.get()));
            assertTrue(granted(context, Manifest.permission.RECORD_AUDIO));
            assertEquals("the hold that asked records nothing", 0, fragment.recordStarts.get());
            assertEquals("and takes nothing", 0, fragment.pictures.get());
            assertCameraShown(scenario, fragment);

            // The next hold records.
            recordAndDelete(scenario, fragment);
            assertEquals("nothing more is asked", 2, fragment.permissionResults.get());
        }
    }

    /** Allowing both at the prompt means the first hold records and nothing is asked again. */
    @Test
    public void allowingBothAtThePromptNeverAsksAgain() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        try (ActivityScenario<FragmentTestActivity> scenario =
                     ActivityScenario.launch(FragmentTestActivity.class)) {
            TestCameraFragment fragment = fragmentOf(scenario);
            answerThePrompt(scenario, fragment, true, true);
            assertTrue(granted(context, Manifest.permission.CAMERA));
            assertTrue(granted(context, Manifest.permission.RECORD_AUDIO));
            assertCameraShown(scenario, fragment);

            recordAndDelete(scenario, fragment);
            assertEquals("nothing is asked after the prompt", 1,
                    fragment.permissionResults.get());
        }
    }

    /**
     * Turned down at the prompt and again on a hold, the microphone is no longer asked for by
     * Android, and the hold after takes a picture, as a shutter key's hold does without it.
     */
    @Test
    public void onceAndroidStopsAskingAHoldTakesAPicture() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        try (ActivityScenario<FragmentTestActivity> scenario =
                     ActivityScenario.launch(FragmentTestActivity.class)) {
            TestCameraFragment fragment = fragmentOf(scenario);
            answerThePrompt(scenario, fragment, true, false);
            assertCameraShown(scenario, fragment);

            // The second refusal, in the dialog the first hold brings up, takes nothing.
            hold(scenario, fragment, 0);
            answerTheMicrophone(false);
            awaitResults(fragment, 2);
            assertFalse(granted(context, Manifest.permission.RECORD_AUDIO));
            awaitCameraOpen(scenario, fragment);
            SystemClock.sleep(1_000);
            assertEquals("the person answered a question, so nothing is taken", 0,
                    fragment.pictures.get());

            // Android answers the next hold's request itself, and the hold takes a picture.
            hold(scenario, fragment, 0);
            assertFalse("Android shows no dialog after the second refusal",
                    sawADialog(NO_DIALOG_MILLIS));
            awaitResults(fragment, 3);
            assertTrue("the hold's picture is filed",
                    fragment.imageSaved.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            assertEquals(1, fragment.pictures.get());
            assertEquals(0, fragment.recordStarts.get());
            assertEquals(0, fragment.failures.get());
            Uri image = fragment.savedImage.get();
            assertNotNull(image);
            Log.i(TAG, "the hold took " + image);
            assertTrue("the picture was ours to delete",
                    context.getContentResolver().delete(image, null, null) > 0);
        }
    }

    @NonNull
    private static TestCameraFragment fragmentOf(
            @NonNull ActivityScenario<FragmentTestActivity> scenario) {
        AtomicReference<TestCameraFragment> fragment = new AtomicReference<>();
        scenario.onActivity(activity -> fragment.set(activity.getFragment()));
        return fragment.get();
    }

    /**
     * Taps the prompt and answers each dialog it brings up by what it asks for: the camera, the
     * microphone, and anything else, which is turned down.
     */
    private static void answerThePrompt(@NonNull ActivityScenario<FragmentTestActivity> scenario,
            @NonNull TestCameraFragment fragment, boolean allowCamera, boolean allowMicrophone) {
        AtomicBoolean promptShown = new AtomicBoolean();
        scenario.onActivity(activity -> {
            View root = fragment.requireView();
            promptShown.set(root.findViewById(R.id.layout_permissions).getVisibility()
                    == View.VISIBLE);
            root.findViewById(R.id.request_permissions).performClick();
        });
        assertTrue("without the camera the prompt shows", promptShown.get());
        boolean askedForTheMicrophone = false;
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (fragment.permissionResults.get() == 0 && SystemClock.uptimeMillis() < deadline) {
            String message = dialogMessage();
            if (message == null) {
                SystemClock.sleep(100);
                continue;
            }
            String words = message.toLowerCase(Locale.US);
            boolean microphone = words.contains("audio");
            askedForTheMicrophone |= microphone;
            tap(words.contains("pictures") ? allowCamera : microphone && allowMicrophone,
                    message);
        }
        awaitResults(fragment, 1);
        Log.i(TAG, "the prompt asked for "
                + Arrays.toString(fragment.lastResultPermissions.get()));
        assertTrue("the prompt asks for the microphone with the camera", askedForTheMicrophone);
        assertTrue(Arrays.asList(fragment.lastResultPermissions.get())
                .contains(Manifest.permission.RECORD_AUDIO));
    }

    /** Waits for the system's dialog to ask for the microphone, and answers it. */
    private static void answerTheMicrophone(boolean allow) {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        String message = dialogMessage();
        while (message == null && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(100);
            message = dialogMessage();
        }
        assertNotNull("the system's dialog asks", message);
        assertTrue("for the microphone: " + message,
                message.toLowerCase(Locale.US).contains("audio"));
        tap(allow, message);
    }

    /** Allows or turns down what the dialog showing this message asks, and waits for it to go. */
    private static void tap(boolean allow, @NonNull String message) {
        // The message can change a moment before the buttons under it are laid out.
        long shown = SystemClock.uptimeMillis() + NO_DIALOG_MILLIS;
        AccessibilityNodeInfo button = allow ? find(ALLOW) : find(DENY);
        while (button == null && SystemClock.uptimeMillis() < shown) {
            SystemClock.sleep(100);
            button = allow ? find(ALLOW) : find(DENY);
        }
        assertNotNull((allow ? "allow" : "deny") + " on \"" + message + "\"", button);
        Log.i(TAG, (allow ? "allowing" : "turning down") + " \"" + message + "\"");
        assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK));
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (SystemClock.uptimeMillis() < deadline) {
            if (!message.equals(dialogMessage())) {
                return;
            }
            SystemClock.sleep(100);
        }
        throw new AssertionError("the dialog stayed on \"" + message + "\"");
    }

    /** The permission dialog's message, or null while no dialog shows. */
    @Nullable
    private static String dialogMessage() {
        AccessibilityNodeInfo message = find("permission_message");
        return message == null || message.getText() == null ? null
                : message.getText().toString();
    }

    /** Whether the permission dialog shows within this long. */
    private static boolean sawADialog(long millis) {
        long deadline = SystemClock.uptimeMillis() + millis;
        while (SystemClock.uptimeMillis() < deadline) {
            if (dialogMessage() != null) {
                return true;
            }
            SystemClock.sleep(100);
        }
        return false;
    }

    /**
     * The node in the active window with one of these ids, whatever package the dialog is built
     * as.
     */
    @Nullable
    private static AccessibilityNodeInfo find(@NonNull String... ids) {
        AccessibilityNodeInfo root = automation().getRootInActiveWindow();
        if (root == null) {
            return null;
        }
        Deque<AccessibilityNodeInfo> nodes = new ArrayDeque<>();
        nodes.add(root);
        while (!nodes.isEmpty()) {
            AccessibilityNodeInfo node = nodes.poll();
            String name = node.getViewIdResourceName();
            if (name != null && node.isVisibleToUser()) {
                for (String id : ids) {
                    if (name.endsWith(":id/" + id)) {
                        return node;
                    }
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) {
                    nodes.add(child);
                }
            }
        }
        return null;
    }

    /** Waits for this many permission results to have reached the fragment. */
    private static void awaitResults(@NonNull TestCameraFragment fragment, int count) {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (fragment.permissionResults.get() < count
                && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(100);
        }
        assertEquals("the answer comes back to the fragment", count,
                fragment.permissionResults.get());
    }

    /** Checks the camera shows in place of the prompt, and waits for it to open. */
    private static void assertCameraShown(
            @NonNull ActivityScenario<FragmentTestActivity> scenario,
            @NonNull TestCameraFragment fragment) {
        AtomicBoolean shown = new AtomicBoolean();
        scenario.onActivity(activity -> {
            View root = fragment.requireView();
            shown.set(root.findViewById(R.id.layout_camera).getVisibility() == View.VISIBLE
                    && root.findViewById(R.id.layout_permissions).getVisibility() == View.GONE);
        });
        assertTrue("the camera shows", shown.get());
        awaitCameraOpen(scenario, fragment);
    }

    /** Holds the capture button to record, checks the video is filed, and deletes it. */
    private static void recordAndDelete(@NonNull ActivityScenario<FragmentTestActivity> scenario,
            @NonNull TestCameraFragment fragment) throws IOException, InterruptedException {
        int starts = fragment.recordStarts.get();
        hold(scenario, fragment, RECORD_MILLIS);
        assertEquals("the hold records", starts + 1, fragment.recordStarts.get());
        assertTrue("the video is filed",
                fragment.videoSaved.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertFalse("no dialog came up",
                resumedActivity().toLowerCase(Locale.US).contains("permission"));
        Uri video = fragment.savedVideo.get();
        assertNotNull(video);
        Log.i(TAG, "the hold recorded " + video);
        assertEquals(0, fragment.failures.get());
        assertEquals(0, fragment.pictures.get());
        assertTrue("the video was ours to delete",
                ApplicationProvider.getApplicationContext().getContentResolver()
                        .delete(video, null, null) > 0);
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

    /** Waits for the camera to be open, once any dialog has gone. */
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
        throw new AssertionError("the camera did not open");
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
