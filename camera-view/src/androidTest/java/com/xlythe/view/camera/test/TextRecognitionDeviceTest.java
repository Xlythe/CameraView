package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.TextRecognizer;
import com.xlythe.view.camera.text.TextSelectionView;

import org.junit.After;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.rules.Timeout;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ML Kit's Latin model, bundled into this test, reading text for real: from a picture with known
 * words printed on it, and live from the camera on each backend.
 *
 * <p>What the camera sees on an emulator is a virtual room, so one live test asks only that
 * recognition runs and reports, on the main thread, on every backend. The placement tests need
 * printed text in front of the camera (an emulator's virtual scene can show a poster) and skip
 * without it.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class TextRecognitionDeviceTest {
    /** The tag this logs under. */
    private static final String TAG = "TextRecognitionTest";
    /** How long ML Kit is given to read a picture, its first run included. */
    private static final long RECOGNITION_SECONDS = 30;
    /** How long live recognition is given to read the text in view. */
    private static final long LIVE_SECONDS = 45;
    /** How many words a live report has to read before its places are checked. */
    private static final int MIN_WORDS = 3;
    /** The longest any test here takes, three backends' worth of live reading included. */
    private static final long TEST_MINUTES = 5;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
    );

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /**
     * Fails a test that runs past {@link #TEST_MINUTES}, with where it was stuck, rather than
     * holding up every test after it: ActivityScenario waits for the main thread to go idle with
     * no limit of its own.
     */
    @Rule
    public final Timeout timeout = Timeout.builder()
            .withTimeout(TEST_MINUTES, TimeUnit.MINUTES)
            .withLookingForStuckThread(true)
            .build();

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** Printed words come back as words, left to right, where they were printed. */
    @Test
    public void printedWordsAreReadWhereTheyAre() throws Exception {
        assertTrue(TextRecognizer.isAvailable(TextRecognizer.SCRIPT_LATIN));
        Paint paint = textPaint();
        Bitmap page = printed("HELLO WORLD", paint);

        RecognizedText text = recognize(page);

        assertEquals("HELLO WORLD", text.getText().trim().toUpperCase(Locale.US));
        List<RecognizedText.Word> words = text.getBlocks().get(0).getLines().get(0).getWords();
        assertEquals(2, words.size());
        RectF hello = words.get(0).getBoundingBox();
        RectF world = words.get(1).getBoundingBox();
        assertTrue("left to right: " + hello + " then " + world, hello.right <= world.left + 4);
        float printedWidth = paint.measureText("HELLO WORLD");
        assertTrue("where it was printed: " + hello, hello.left >= 40 - 16
                && world.right <= 40 + printedWidth + 16);
        assertTrue(words.get(0).getConfidence() > 0);
    }

    /** The selection view over what was read copies it, as the user would. */
    @Test
    public void theSelectionViewCopiesWhatWasRead() throws Exception {
        RecognizedText text = recognize(printed("COPY THIS LINE", textPaint()));
        AtomicReference<String> copied = new AtomicReference<>();

        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                TextSelectionView view = new TextSelectionView(activity);
                activity.addContentView(view, new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                view.setText(text);
                view.selectAll();
                view.copySelection();
                ClipboardManager clipboard = (ClipboardManager)
                        activity.getSystemService(Context.CLIPBOARD_SERVICE);
                copied.set(clipboard.getPrimaryClip().getItemAt(0).getText().toString());
            });
        }

        assertEquals("COPY THIS LINE", copied.get().trim().toUpperCase(Locale.US));
    }

    /** Live recognition runs and reports on every backend, on the main thread. */
    @Test
    public void everyBackendReportsWhatItReads() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue(context.getPackageManager().hasSystemFeature(
                PackageManager.FEATURE_CAMERA_ANY));
        // Every backend reads YUV_420_888 frames to recognise text, which an emulator older than
        // API 29 dies filling: the process exits on "Unknown format: 0x18".
        DeviceState.assumeYuvBuffersWork();
        for (CameraView.Backend backend : Arrays.asList(CameraView.Backend.CAMERA2,
                CameraView.Backend.CAMERA_X, CameraView.Backend.LEGACY)) {
            CameraView.setDefaultBackend(backend);
            assertTrue("the " + backend + " backend should report text", reportsText());
        }
    }

    /**
     * On each backend, each word read live sits on that word as the screen shows it: a
     * screenshot of the preview, read as a still picture, has the same word on the same line,
     * under it, and the words' ends agree, so none starts a letter late.
     *
     * <p>Needs printed text in front of the camera, on an emulator a virtual scene poster, and
     * skips without it.</p>
     */
    @Test
    public void liveWordsSitOnTheWordsShown() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue(context.getPackageManager().hasSystemFeature(
                PackageManager.FEATURE_CAMERA_ANY));
        DeviceState.assumeYuvBuffersWork();
        boolean first = true;
        List<String> failures = new ArrayList<>();
        for (CameraView.Backend backend : Arrays.asList(CameraView.Backend.CAMERA2,
                CameraView.Backend.CAMERA_X, CameraView.Backend.LEGACY)) {
            CameraView.setDefaultBackend(backend);
            Placement placement = placeLiveWords(CameraView.LensFacing.BACK);
            if (first) {
                Assume.assumeTrue("nothing to read: put printed text in front of the camera",
                        placement != null);
                first = false;
            }
            Log.i(TAG, backend + ": " + placement);
            if (placement == null) {
                failures.add(backend + " read nothing");
            } else if (placement.matched < MIN_WORDS || !placement.misplaced.isEmpty()
                    || !edgesAgree(placement)) {
                failures.add(backend + ": " + placement);
            }
        }
        assertTrue(failures.toString(), failures.isEmpty());
    }

    /**
     * The front lens's words sit on the mirrored preview too. Skips where the front lens sees no
     * text.
     */
    @Test
    public void liveWordsSitOnTheMirroredPreview() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue(context.getPackageManager().hasSystemFeature(
                PackageManager.FEATURE_CAMERA_FRONT));
        DeviceState.assumeYuvBuffersWork();
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA2);
        Placement placement = placeLiveWords(CameraView.LensFacing.FRONT);
        Assume.assumeTrue("the front lens sees no text", placement != null);
        Log.i(TAG, "front: " + placement);
        assertTrue(placement.toString(), placement.matched >= MIN_WORDS
                && placement.misplaced.isEmpty() && edgesAgree(placement));
    }

    /** A screen reader finds each block where it is drawn, reads its text, and can copy it. */
    @Test
    public void aScreenReaderFindsEachBlockAndCopiesIt() throws Exception {
        RecognizedText text = recognize(printed("READ ME ALOUD", textPaint()));
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            AtomicReference<TextSelectionView> view = new AtomicReference<>();
            scenario.onActivity(activity -> {
                TextSelectionView selection = new TextSelectionView(activity);
                activity.setContentView(selection, new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                selection.setText(text);
                view.set(selection);
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            AccessibilityNodeInfo node = awaitNode(automation, "READ ME ALOUD", false);
            assertNotNull("the block should be a node", node);

            int[] origin = new int[2];
            scenario.onActivity(activity -> view.get().getLocationOnScreen(origin));
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            RectF block = text.getBlocks().get(0).getBoundingBox();
            assertEquals(origin[0] + block.left, bounds.left, 2);
            assertEquals(origin[1] + block.top, bounds.top, 2);
            assertEquals(origin[0] + block.right, bounds.right, 2);
            assertEquals(origin[1] + block.bottom, bounds.bottom, 2);

            assertTrue("the node should copy", node.performAction(AccessibilityNodeInfo.ACTION_COPY));
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            assertEquals("READ ME ALOUD", clipboardText(scenario));
        }
    }

    /**
     * A long press on a word selects it and floats the platform's toolbar over it, and its Copy
     * puts the word on the clipboard.
     */
    @Test
    public void aLongPressFloatsTheToolbarWhoseCopyCopies() throws Exception {
        Assume.assumeTrue("the floating toolbar is API 23's", Build.VERSION.SDK_INT >= 23);
        // Moved down the screen: the view starts under the system bars and the action bar,
        // which would take a press on a word printed at its top.
        Matrix down = new Matrix();
        down.setTranslate(0, 900);
        // Words ML Kit's Latin model reads apart on API 28 and 37 alike: on API 28 it reads
        // "PRESS HERE", printed the same way, as the one word PRESSHERE.
        RecognizedText text = recognize(printed("HELLO WORLD", textPaint())).transform(down);
        RecognizedText.Word world = word(text, "WORLD");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            AtomicReference<TextSelectionView> view = new AtomicReference<>();
            scenario.onActivity(activity -> {
                TextSelectionView selection = new TextSelectionView(activity);
                activity.setContentView(selection, new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                selection.setText(text);
                view.set(selection);
            });
            // A touch sent before the window takes input goes nowhere.
            DeviceState.awaitInputFocus(scenario);
            int[] origin = new int[2];
            scenario.onActivity(activity -> view.get().getLocationOnScreen(origin));
            RectF box = world.getBoundingBox();
            longPress(origin[0] + box.centerX(), origin[1] + box.centerY());

            // The toolbar floats in a window of its own, which the automation reads only when
            // asked to.
            UiAutomation automation =
                    InstrumentationRegistry.getInstrumentation().getUiAutomation();
            AccessibilityServiceInfo info = automation.getServiceInfo();
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            automation.setServiceInfo(info);
            AccessibilityNodeInfo copy = awaitNode(automation,
                    InstrumentationRegistry.getInstrumentation().getTargetContext()
                            .getString(android.R.string.copy), true);
            AtomicReference<String> selected = new AtomicReference<>();
            scenario.onActivity(activity -> selected.set(view.get().getSelectedText()));
            assertNotNull("the toolbar should offer Copy; pressed " + box + " from "
                    + Arrays.toString(origin) + ", selected \"" + selected.get() + "\"", copy);
            assertEquals("WORLD", selected.get().trim().toUpperCase(Locale.US));
            Rect toolbar = new Rect();
            copy.getBoundsInScreen(toolbar);
            assertTrue("the toolbar should float near the word: " + toolbar,
                    Math.abs(toolbar.centerY() - (origin[1] + box.centerY())) < 600);

            // Tapped as a finger would. The toolbar's window may be the system's, which only the
            // automation can send touches to, and the copy reaches the app after the tap.
            tap(automation, toolbar.centerX(), toolbar.centerY());
            long deadline = SystemClock.uptimeMillis() + 5000;
            String copied = clipboardText(scenario);
            while (!"WORLD".equalsIgnoreCase(copied.trim())
                    && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(100);
                copied = clipboardText(scenario);
            }
            assertEquals("WORLD", copied.trim().toUpperCase(Locale.US));
        }
    }

    /** Opens the camera, recognises until a report arrives, and closes it again. */
    private static boolean reportsText() throws Exception {
        CountDownLatch opened = new CountDownLatch(1);
        CountDownLatch reported = new CountDownLatch(1);
        AtomicBoolean onMain = new AtomicBoolean();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override
                            public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override
                            public void onCameraClosed() {}
                        });
                camera.open();
            });
            assertTrue("the camera should open", opened.await(15, TimeUnit.SECONDS));
            AtomicBoolean started = new AtomicBoolean();
            scenario.onActivity(activity -> started.set(activity.getCameraView()
                    .enterTextRecognizer(text -> {
                        onMain.set(android.os.Looper.myLooper()
                                == android.os.Looper.getMainLooper());
                        reported.countDown();
                    }, TextRecognizer.SCRIPT_LATIN)));
            assertTrue("recognition should start", started.get());
            boolean heard = reported.await(RECOGNITION_SECONDS, TimeUnit.SECONDS);
            scenario.onActivity(activity -> {
                activity.getCameraView().exitTextRecognizer();
                activity.getCameraView().close();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            return heard && onMain.get();
        }
    }

    /** Where the words read live sit against the same words read from the preview as shown. */
    private static final class Placement {
        /** How many words the live report read. */
        int live;
        /** How many of those were read from the preview too. */
        int matched;
        /** Those whose places disagree, each with both places. */
        final List<String> misplaced = new ArrayList<>();
        /** How far, on average, each matched word's left edge is from the preview's, in pixels. */
        float left;
        /** How far, on average, each matched word's right edge is from the preview's. */
        float right;
        /** How far, on average, each matched word's middle is below the preview's. */
        float down;
        /** How high, on average, each matched word is on the screen. */
        float height;
        /** Each matched word, with how far its left and right edges are from the screen's. */
        final StringBuilder edges = new StringBuilder();
        /** What was read live, and from the screen. */
        String read = "";

        @Override
        public String toString() {
            return matched + " of " + live + " live words read from the preview too, edges off by "
                    + Math.round(left) + " and " + Math.round(right) + " across, "
                    + Math.round(down) + " down, words " + Math.round(height) + " high ("
                    + edges + "); misplaced: " + misplaced + "; " + read;
        }
    }

    /**
     * Opens the camera on a lens, recognises until a report reads a few words, then reads the
     * frame the view shows as a still and compares the two. Null when nothing was read.
     */
    @Nullable
    private static Placement placeLiveWords(@NonNull CameraView.LensFacing lens) throws Exception {
        CountDownLatch opened = new CountDownLatch(1);
        CountDownLatch read = new CountDownLatch(1);
        AtomicReference<RecognizedText> live = new AtomicReference<>();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setLensFacing(lens);
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override
                            public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override
                            public void onCameraClosed() {}
                        });
                camera.open();
            });
            assertTrue("the camera should open", opened.await(15, TimeUnit.SECONDS));
            AtomicBoolean started = new AtomicBoolean();
            scenario.onActivity(activity -> started.set(activity.getCameraView()
                    .enterTextRecognizer(text -> {
                        if (live.get() == null && words(text, true).size() >= MIN_WORDS) {
                            live.set(text);
                            read.countDown();
                        }
                    }, TextRecognizer.SCRIPT_LATIN)));
            assertTrue("recognition should start", started.get());
            boolean heard = read.await(LIVE_SECONDS, TimeUnit.SECONDS);
            // What the screen shows, while the camera still shows it: the words have to sit on
            // that, whatever the preview's own buffers hold.
            Bitmap screen = heard ? InstrumentationRegistry.getInstrumentation()
                    .getUiAutomation().takeScreenshot() : null;
            Rect bounds = new Rect();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.exitTextRecognizer();
                int[] at = new int[2];
                camera.getLocationOnScreen(at);
                bounds.set(at[0], at[1], at[0] + camera.getWidth(), at[1] + camera.getHeight());
                camera.close();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            if (!heard) {
                return null;
            }
            int left = bounds.left;
            int top = bounds.top;
            bounds.intersect(0, 0, screen.getWidth(), screen.getHeight());
            Matrix mirror = new Matrix();
            if (lens == CameraView.LensFacing.FRONT) {
                // The preview is mirrored, and mirrored words can't be read; read them turned
                // back, and mirror where they are.
                mirror.setScale(-1, 1, bounds.width() / 2f, 0);
            }
            Bitmap picture = Bitmap.createBitmap(screen, bounds.left, bounds.top, bounds.width(),
                    bounds.height(), mirror, false);
            Matrix toView = new Matrix(mirror);
            toView.postTranslate(bounds.left - left, bounds.top - top);
            return compare(live.get(), recognize(picture).transform(toView));
        }
    }

    /** Pairs each live word with the nearest still word of the same text, and checks its place. */
    @NonNull
    private static Placement compare(@NonNull RecognizedText live, @NonNull RecognizedText still) {
        Placement placement = new Placement();
        placement.read = "read live \"" + live.getText().replace('\n', '|') + "\", on screen \""
                + still.getText().replace('\n', '|') + "\"";
        List<RecognizedText.Word> stillWords = words(still, false);
        for (RecognizedText.Word word : words(live, true)) {
            placement.live++;
            RecognizedText.Word twin = null;
            for (RecognizedText.Word candidate : stillWords) {
                if (candidate.getText().equalsIgnoreCase(word.getText()) && (twin == null
                        || distance(candidate, word) < distance(twin, word))) {
                    twin = candidate;
                }
            }
            if (twin == null) {
                continue;
            }
            placement.matched++;
            RectF was = twin.getBoundingBox();
            RectF now = word.getBoundingBox();
            placement.left += (now.left - was.left - placement.left) / placement.matched;
            placement.right += (now.right - was.right - placement.right) / placement.matched;
            placement.down += (now.centerY() - was.centerY() - placement.down) / placement.matched;
            placement.height += (height(twin) - placement.height) / placement.matched;
            placement.edges.append(placement.edges.length() == 0 ? "" : ", ")
                    .append(word.getText()).append(' ').append(Math.round(now.left - was.left))
                    .append('/').append(Math.round(now.right - was.right));
            // On its line, and over its word: ML Kit puts a word's ends a little differently in
            // a camera frame than in a sharper screenshot, so across each word only has to
            // overlap, and their ends have to agree on average.
            float height = height(twin);
            float ratio = height(word) / height;
            float overlap = Math.min(now.right, was.right) - Math.max(now.left, was.left);
            float narrower = Math.min(now.width(), was.width());
            if (Math.abs(now.centerY() - was.centerY()) > height / 2 || overlap < narrower / 2
                    || ratio < 0.67f || ratio > 1.5f) {
                placement.misplaced.add(word.getText() + " live " + word.getBoundingBox()
                        + " shown " + twin.getBoundingBox());
            }
        }
        return placement;
    }

    /**
     * Whether the live words' ends sit on the screen's, on average: within a quarter of a word's
     * height at each end. A recogniser that starts each word a letter late is out by half its
     * height or more.
     */
    private static boolean edgesAgree(@NonNull Placement placement) {
        float tolerance = placement.height / 4f;
        return Math.abs(placement.left) <= tolerance && Math.abs(placement.right) <= tolerance;
    }

    /**
     * The word read as this one, in whichever block and line the model put it, failing with
     * everything it read where it read no such word, as when it runs two words together.
     */
    @NonNull
    private static RecognizedText.Word word(@NonNull RecognizedText text,
            @NonNull String wanted) {
        for (RecognizedText.Word word : words(text, false)) {
            if (wanted.equalsIgnoreCase(word.getText().trim())) {
                return word;
            }
        }
        throw new AssertionError("ML Kit should read \"" + wanted + "\" as a word of its own: "
                + describe(text));
    }

    /** Each block, line and word that was read, for a failure to say what the model saw. */
    @NonNull
    private static String describe(@NonNull RecognizedText text) {
        StringBuilder read = new StringBuilder();
        for (RecognizedText.Block block : text.getBlocks()) {
            read.append(block).append(':');
            for (RecognizedText.Line line : block.getLines()) {
                read.append(' ').append(line).append(line.getWords());
            }
            read.append("; ");
        }
        return read.toString();
    }

    /** Every word, or only those of three letters or more, which both reads agree on. */
    @NonNull
    private static List<RecognizedText.Word> words(@NonNull RecognizedText text,
            boolean wordLike) {
        List<RecognizedText.Word> words = new ArrayList<>();
        for (RecognizedText.Block block : text.getBlocks()) {
            for (RecognizedText.Line line : block.getLines()) {
                for (RecognizedText.Word word : line.getWords()) {
                    if (!wordLike || word.getText().matches("\\p{L}{3,}")) {
                        words.add(word);
                    }
                }
            }
        }
        return words;
    }

    /** How far apart two words' middles are. */
    private static float distance(@NonNull RecognizedText.Word a, @NonNull RecognizedText.Word b) {
        RectF one = a.getBoundingBox();
        RectF two = b.getBoundingBox();
        return (float) Math.hypot(one.centerX() - two.centerX(), one.centerY() - two.centerY());
    }

    /** A word's height along its own slant: from its top-left corner to its bottom-left. */
    private static float height(@NonNull RecognizedText.Word word) {
        float[] corners = word.getCornerPoints();
        return (float) Math.hypot(corners[6] - corners[0], corners[7] - corners[1]);
    }

    /** Waits for a node showing text, in the active window or in any. */
    @Nullable
    private static AccessibilityNodeInfo awaitNode(@NonNull UiAutomation automation,
            @NonNull String text, boolean anyWindow) {
        long deadline = SystemClock.uptimeMillis() + 5000;
        while (SystemClock.uptimeMillis() < deadline) {
            List<AccessibilityNodeInfo> roots = new ArrayList<>();
            if (anyWindow) {
                for (AccessibilityWindowInfo window : automation.getWindows()) {
                    roots.add(window.getRoot());
                }
            } else {
                roots.add(automation.getRootInActiveWindow());
            }
            for (AccessibilityNodeInfo root : roots) {
                AccessibilityNodeInfo found = find(root, text);
                if (found != null) {
                    return found;
                }
            }
            SystemClock.sleep(200);
        }
        return null;
    }

    /** The node under root whose text or description is text, ignoring case. */
    @Nullable
    private static AccessibilityNodeInfo find(@Nullable AccessibilityNodeInfo root,
            @NonNull String text) {
        if (root == null) {
            return null;
        }
        CharSequence shown = root.getText() != null ? root.getText()
                : root.getContentDescription();
        if (shown != null && shown.toString().trim().equalsIgnoreCase(text)) {
            return root;
        }
        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo found = find(root.getChild(i), text);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** Taps a point on the screen, in whichever window is there. */
    private static void tap(@NonNull UiAutomation automation, float x, float y) {
        long down = SystemClock.uptimeMillis();
        for (int action : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x,
                    y, 0);
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            automation.injectInputEvent(event, true);
            event.recycle();
        }
    }

    /** Presses a point on the screen for twice the long-press timeout. */
    private static void longPress(float x, float y) {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        long down = SystemClock.uptimeMillis();
        instrumentation.sendPointerSync(
                MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0));
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout() * 2L);
        instrumentation.sendPointerSync(MotionEvent.obtain(down, SystemClock.uptimeMillis(),
                MotionEvent.ACTION_UP, x, y, 0));
    }

    /** What the clipboard holds, read by the activity in front. */
    @NonNull
    private static String clipboardText(
            @NonNull ActivityScenario<CameraTestActivity> scenario) {
        AtomicReference<String> text = new AtomicReference<>("");
        scenario.onActivity(activity -> {
            ClipboardManager clipboard = (ClipboardManager)
                    activity.getSystemService(Context.CLIPBOARD_SERVICE);
            ClipData clip = clipboard.getPrimaryClip();
            if (clip != null && clip.getItemCount() > 0 && clip.getItemAt(0).getText() != null) {
                text.set(clip.getItemAt(0).getText().toString());
            }
        });
        return text.get();
    }

    @NonNull
    private static RecognizedText recognize(@NonNull Bitmap picture) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<RecognizedText> result = new AtomicReference<>();
        TextRecognizer.recognize(picture, TextRecognizer.SCRIPT_LATIN,
                new TextRecognizer.Callback() {
                    @Override
                    public void onTextRecognized(@NonNull RecognizedText text) {
                        result.set(text);
                        done.countDown();
                    }

                    @Override
                    public void onFailure() {
                        done.countDown();
                    }
                });
        assertTrue("ML Kit should answer", done.await(RECOGNITION_SECONDS, TimeUnit.SECONDS));
        assertNotNull("ML Kit should read the picture", result.get());
        return result.get();
    }

    @NonNull
    private static Paint textPaint() {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.BLACK);
        paint.setTextSize(96);
        paint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        return paint;
    }

    /** Black words on white, printed 40 pixels in and down to a baseline at 160. */
    @NonNull
    private static Bitmap printed(@NonNull String words, @NonNull Paint paint) {
        Bitmap page = Bitmap.createBitmap(1200, 240, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(page);
        canvas.drawColor(Color.WHITE);
        canvas.drawText(words, 40, 160, paint);
        return page;
    }
}
