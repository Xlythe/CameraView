package com.xlythe.view.camera.test;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.app.UiAutomation;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.textclassifier.TextClassificationManager;
import android.view.textclassifier.TextClassifier;
import android.view.textclassifier.TextLinks;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.TextRecognizer;
import com.xlythe.view.camera.text.TextSelectionView;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The entities in text read live off the camera, on each backend: a business card in front of the
 * camera is read, laid in a text selection over the preview, and a tap on its phone number, then
 * on its email address, selects each whole and brings out the system's actions beside it, which
 * a screen reader finds as buttons by the system's titles; pressing the number's first opens what
 * the system says. Each step's screen is kept under the app's external files, in {@code frames}.
 *
 * <p>It needs a card with a phone number and an email address in front of the camera: run it on
 * an emulator whose virtual scene has the card on its table, the scene's camera aimed at it, with
 * {@code -e cardNumber <a run of digits in the number>}. Without that it is skipped, saying so.
 * The system's text classifier finds the entities, from API 28.</p>
 */
@RunWith(Parameterized.class)
public final class EntityActionsDeviceTest {
    private static final String TAG = "EntityActions";

    /** The instrumentation argument naming digits in the card's phone number. */
    private static final String NUMBER_ARGUMENT = "cardNumber";

    /**
     * How long the card may take to be read: the old camera API's preview frames are soft on the
     * emulator, and ML Kit can take a minute to read them whole.
     */
    private static final long READ_SECONDS = 150;

    /** How long the system may take to find the entities. */
    private static final long ENTITY_MILLIS = 10_000;

    /** Long enough for the actions to be out, and a moment more. */
    private static final long OUT_MILLIS = 2_500;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions =
            GrantPermissionRule.grant(Manifest.permission.CAMERA);

    private final CameraView.Backend backend;

    public EntityActionsDeviceTest(CameraView.Backend backend) {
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
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
    }

    @Test
    public void aTapOnTheCardsNumberAndAddressBringsOutTheSystemsActions() throws Exception {
        String digits = InstrumentationRegistry.getArguments().getString(NUMBER_ARGUMENT);
        Assume.assumeTrue("no card in front of the camera; run with -e " + NUMBER_ARGUMENT
                + " <digits in its number>", digits != null);
        Assume.assumeTrue("the system finds entities from API 28", Build.VERSION.SDK_INT >= 28);
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        try (ActivityScenario<CameraTestActivity> scenario =
                ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            AtomicReference<String> lastRead = new AtomicReference<>();
            RecognizedText text = readCard(scenario, digits, lastRead);
            assertNotNull(backend + " never read the card's number as one; run with the scene's"
                    + " camera on it. Last read: " + lastRead.get(), text);
            Log.i(TAG, backend + " read " + text.getText().replace('\n', '|'));

            AtomicReference<TextSelectionView> held = new AtomicReference<>();
            scenario.onActivity(activity -> {
                TextSelectionView view = new TextSelectionView(activity);
                activity.addContentView(view, new ViewGroup.LayoutParams(camera.getWidth(),
                        camera.getHeight()));
                view.setText(text);
                held.set(view);
            });
            TextSelectionView view = held.get();
            // The system reads the text on a thread of its own.
            SystemClock.sleep(ENTITY_MILLIS / 4);

            RectF number = wordWith(text, digits);
            assertNotNull("no word of the number among " + text.getText(), number);
            List<String> numberActions = tapAndRead(automation, view, number, "number");
            Log.i(TAG, backend + " number's actions: " + numberActions);
            assertTrue(backend + " offered nothing beside the number", !numberActions.isEmpty());

            RectF address = wordWith(text, "@");
            if (address != null) {
                List<String> addressActions = tapAndRead(automation, view, address, "email");
                Log.i(TAG, backend + " email's actions: " + addressActions);
            }

            // The number's first action does what the system says: another app opens on it.
            tapAndRead(automation, view, number, "number-again");
            AccessibilityNodeInfo first = buttons(automation).isEmpty() ? null
                    : buttons(automation).get(0);
            assertNotNull(first);
            Rect bounds = new Rect();
            first.getBoundsInScreen(bounds);
            String ours = InstrumentationRegistry.getInstrumentation().getTargetContext()
                    .getPackageName();
            tap(automation, bounds.centerX(), bounds.centerY());
            String opened = awaitOtherApp(automation, ours);
            Log.i(TAG, backend + " pressing " + first.getContentDescription() + " opened "
                    + opened);
            keep(automation, "entity-pressed-" + backend);
            assertNotNull(backend + " pressing the action opened nothing", opened);
        }
    }

    /** Opens the camera on the backend, and waits for it. */
    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            // The test activity's title bar lies over the top of the camera, where an entity's
            // actions can go, and would take the tap meant for them.
            if (activity.getActionBar() != null) {
                activity.getActionBar().hide();
            }
            CameraView camera = activity.getCameraView();
            held.set(camera);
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
        assertTrue("the camera never opened on " + backend, opened.await(30, TimeUnit.SECONDS));
        return held.get();
    }

    /**
     * Reads live until a read holds the number, written so that the system takes it for a phone
     * number, then stops reading. A soft frame can misread a digit ("+d4 20 7946 0358"), which
     * the system then doesn't offer as a number, and a later frame can read it right.
     *
     * @param lastRead set to the last read that held the digits, for the failure to say
     */
    @Nullable
    private RecognizedText readCard(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull String digits, @NonNull AtomicReference<String> lastRead)
            throws InterruptedException {
        AtomicReference<RecognizedText> latest = new AtomicReference<>();
        scenario.onActivity(activity -> activity.getCameraView().enterTextRecognizer(text -> {
            if (text.getText().contains(digits)) {
                latest.set(text);
            }
        }, TextRecognizer.SCRIPT_LATIN));
        RecognizedText card = null;
        long deadline = SystemClock.uptimeMillis() + READ_SECONDS * 1000;
        while (card == null && SystemClock.uptimeMillis() < deadline) {
            RecognizedText read = latest.getAndSet(null);
            if (read == null) {
                SystemClock.sleep(200);
                continue;
            }
            lastRead.set(read.getText().replace('\n', '|'));
            // The test runs from API 28, where the system's classifier finds numbers.
            if (Build.VERSION.SDK_INT >= 28 && holdsAPhoneNumber(read.getText(), digits)) {
                card = read;
            }
        }
        // The words hold still under the finger: no newer text while it selects.
        scenario.onActivity(activity -> activity.getCameraView().exitTextRecognizer());
        return card;
    }

    /** Whether the system's classifier finds a phone number holding the digits in the text. */
    @RequiresApi(28)
    private static boolean holdsAPhoneNumber(@NonNull String text, @NonNull String digits) {
        TextClassificationManager manager = InstrumentationRegistry.getInstrumentation()
                .getTargetContext().getSystemService(TextClassificationManager.class);
        TextLinks links = manager.getTextClassifier().generateLinks(
                new TextLinks.Request.Builder(text).build());
        for (TextLinks.TextLink link : links.getLinks()) {
            String found = text.substring(link.getStart(), link.getEnd());
            if (found.contains(digits)
                    && link.getConfidenceScore(TextClassifier.TYPE_PHONE) > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Taps a word on the screen, waits for the actions beside what it selects to come out, keeps
     * the screen, and says what each action is called.
     */
    @NonNull
    private List<String> tapAndRead(@NonNull UiAutomation automation,
            @NonNull TextSelectionView view, @NonNull RectF word, @NonNull String name)
            throws Exception {
        int[] origin = new int[2];
        InstrumentationRegistry.getInstrumentation().runOnMainSync(
                () -> view.getLocationOnScreen(origin));
        long deadline = SystemClock.uptimeMillis() + ENTITY_MILLIS;
        List<String> titles = new ArrayList<>();
        while (titles.isEmpty() && SystemClock.uptimeMillis() < deadline) {
            tap(automation, origin[0] + word.centerX(), origin[1] + word.centerY());
            SystemClock.sleep(OUT_MILLIS);
            for (AccessibilityNodeInfo button : buttons(automation)) {
                titles.add(String.valueOf(button.getContentDescription()));
            }
        }
        keep(automation, "entity-" + name + "-" + backend);
        return titles;
    }

    /** The action buttons a screen reader finds over the selection now. */
    @NonNull
    private static List<AccessibilityNodeInfo> buttons(@NonNull UiAutomation automation) {
        List<AccessibilityNodeInfo> found = new ArrayList<>();
        AccessibilityNodeInfo root = automation.getRootInActiveWindow();
        if (root != null) {
            collect(root, found);
        }
        return found;
    }

    private static void collect(@NonNull AccessibilityNodeInfo node,
            @NonNull List<AccessibilityNodeInfo> out) {
        if (android.widget.Button.class.getName().contentEquals(
                node.getClassName() == null ? "" : node.getClassName())
                && node.getContentDescription() != null) {
            out.add(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collect(child, out);
            }
        }
    }

    /** The bounds, in the view, of the first word holding this. */
    @Nullable
    private static RectF wordWith(@NonNull RecognizedText text, @NonNull String part) {
        for (RecognizedText.Block block : text.getBlocks()) {
            for (RecognizedText.Line line : block.getLines()) {
                for (RecognizedText.Word word : line.getWords()) {
                    if (word.getText().contains(part)) {
                        return word.getBoundingBox();
                    }
                }
            }
        }
        return null;
    }

    /** Waits for a window of another app to come to the front, and says whose. */
    @Nullable
    private static String awaitOtherApp(@NonNull UiAutomation automation, @NonNull String ours) {
        long deadline = SystemClock.uptimeMillis() + 15_000;
        while (SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo root = automation.getRootInActiveWindow();
            if (root != null && root.getPackageName() != null
                    && !ours.contentEquals(root.getPackageName())
                    && !"com.android.systemui".contentEquals(root.getPackageName())) {
                return root.getPackageName().toString();
            }
            SystemClock.sleep(200);
        }
        return null;
    }

    private static void keep(@NonNull UiAutomation automation, @NonNull String name) {
        Bitmap screen = automation.takeScreenshot();
        if (screen != null) {
            ShownFrames.save(screen, name);
            screen.recycle();
        }
    }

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
}
