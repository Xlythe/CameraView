package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.UiAutomation;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.Suggestion;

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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The actions an app offers for what detections notice, drawn by the camera on the real pipeline,
 * on each backend: with a page holding a code in front of the camera, the code's action and the
 * page's come out beside the code as buttons a screen reader finds by their titles, on the code's
 * side of the view, and a tap on one is the app's, with its suggestion. The screen is kept under
 * the app's external files, in {@code frames}.
 *
 * <p>It needs the code in front of the camera: run with {@code -e barcodeValue <what it says>} on
 * an emulator whose virtual scene has the page as its wall poster, with the scene's camera
 * pointed at it. Without that it is skipped, saying so.</p>
 */
@RunWith(Parameterized.class)
public final class SuggestionActionsDeviceTest {
    private static final String TAG = "SuggestionActions";

    /** The instrumentation argument naming what the code in front of the camera says. */
    private static final String VALUE_ARGUMENT = "barcodeValue";

    /** How long the code may take to be suggested; an emulator's ML Kit is slow to start. */
    private static final long FIND_SECONDS = 90;

    /** Long enough for the actions to be out and settled. */
    private static final long OUT_MILLIS = 3_000;

    /** The code's action's id, and the page's. */
    private static final int OPEN = 1;
    private static final int SCAN = 2;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions =
            GrantPermissionRule.grant(Manifest.permission.CAMERA);

    private final CameraView.Backend backend;

    public SuggestionActionsDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeYuvBuffersWork();
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void theCodesAndThePagesActionsComeOutBesideThemAndATapIsTheApps()
            throws Exception {
        String expected = InstrumentationRegistry.getArguments().getString(VALUE_ARGUMENT);
        Assume.assumeTrue("no code in front of the camera; run with -e " + VALUE_ARGUMENT
                + " <what it says>", expected != null);
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        List<String> offered = new CopyOnWriteArrayList<>();
        List<Suggestion> pressedFor = new CopyOnWriteArrayList<>();
        List<Integer> pressed = new CopyOnWriteArrayList<>();
        try (ActivityScenario<CameraTestActivity> scenario =
                ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            int supported = onMain(() -> camera.setDetections(
                    Suggestion.BARCODE | Suggestion.DOCUMENT));
            Assume.assumeTrue("codes cannot be read here", (supported & Suggestion.BARCODE) != 0);
            onMain(() -> camera.setSuggestionActionCallback(
                    new CameraView.SuggestionActionCallback() {
                        @Override
                        public void onCreateSuggestionActions(@NonNull Suggestion suggestion,
                                @NonNull Menu menu) {
                            offered.add(suggestion.getKind() == Suggestion.BARCODE
                                    ? "code" : "page");
                            if (suggestion.getKind() == Suggestion.BARCODE) {
                                menu.add(Menu.NONE, OPEN, 0, "Open")
                                        .setIcon(new ColorDrawable(Color.WHITE));
                            } else {
                                menu.add(Menu.NONE, SCAN, 0, "Scan")
                                        .setIcon(new ColorDrawable(Color.WHITE));
                            }
                        }

                        @Override
                        public boolean onSuggestionActionClicked(
                                @NonNull Suggestion suggestion, @NonNull MenuItem item) {
                            pressedFor.add(suggestion);
                            pressed.add(item.getItemId());
                            return true;
                        }
                    }));
            long started = SystemClock.uptimeMillis();
            Suggestion code = awaitCode(camera, expected);
            assertNotNull(backend + " never suggested " + expected, code);
            Log.i(TAG, backend + " suggested the code after "
                    + (SystemClock.uptimeMillis() - started) + " ms; offered for " + offered);

            SystemClock.sleep(OUT_MILLIS);
            List<AccessibilityNodeInfo> buttons = buttons(automation);
            List<String> titles = new ArrayList<>();
            for (AccessibilityNodeInfo button : buttons) {
                titles.add(String.valueOf(button.getContentDescription()));
            }
            Log.i(TAG, backend + " buttons out: " + titles + "; in view: "
                    + onMain(camera::getSuggestions));
            keep(automation, "actions-" + backend);
            assertTrue(backend + " drew no Open beside the code: " + titles,
                    titles.contains("Open"));

            // The code's button is beside the code, not across the view from it.
            AccessibilityNodeInfo open = buttons.get(titles.indexOf("Open"));
            Rect bounds = new Rect();
            open.getBoundsInScreen(bounds);
            int[] origin = onMain(() -> {
                int[] at = new int[2];
                camera.getLocationOnScreen(at);
                return at;
            });
            Suggestion now = latestCode(camera, expected);
            float x = 0;
            for (PointF corner : now.getCorners()) {
                x += corner.x / 4;
            }
            float off = Math.abs(bounds.centerX() - origin[0] - x);
            Log.i(TAG, backend + " Open at " + bounds + ", the code's middle at "
                    + (origin[0] + x) + " across");
            assertTrue(backend + " put Open " + off + " px across from the code",
                    off < onMain(camera::getWidth) / 3f);

            tap(automation, bounds.centerX(), bounds.centerY());
            long deadline = SystemClock.uptimeMillis() + 5_000;
            while (pressed.isEmpty() && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(100);
            }
            assertEquals(backend + " never heard the press", 1, pressed.size());
            assertEquals(OPEN, (int) pressed.get(0));
            assertEquals(Suggestion.BARCODE, pressedFor.get(0).getKind());

            onMain(() -> camera.setSuggestionActionCallback(null));
            onMain(() -> camera.setDetections(0));
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
    }

    /**
     * A business card's text offers the system's actions on its number and its email address,
     * after the app's own Add contact, beside the card. Run with {@code -e cardNumber <digits in
     * its number>} and the scene's camera on the whole card. On an emulator the card's number
     * and address are set large: the old camera API's preview frames there are soft, and read an
     * ordinary card's number a digit wrong for as long as the test waits.
     */
    @Test
    public void aCardsTextOffersTheSystemsActionsAfterTheApps() throws Exception {
        String digits = InstrumentationRegistry.getArguments().getString("cardNumber");
        Assume.assumeTrue("no card in front of the camera; run with -e cardNumber <digits>",
                digits != null);
        Assume.assumeTrue("the system reads text from API 28",
                android.os.Build.VERSION.SDK_INT >= 28);
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        List<String> offered = new CopyOnWriteArrayList<>();
        try (ActivityScenario<CameraTestActivity> scenario =
                ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            int supported = onMain(() -> camera.setDetections(
                    Suggestion.BARCODE | Suggestion.DOCUMENT | Suggestion.TEXT));
            Assume.assumeTrue("text cannot be read here", (supported & Suggestion.TEXT) != 0);
            onMain(() -> camera.setSuggestionActionCallback((suggestion, menu) -> {
                StringBuilder held = new StringBuilder(suggestion.getKind() + ":");
                for (int i = 0; i < menu.size(); i++) {
                    held.append(' ').append(menu.getItem(i).getTitle());
                }
                offered.add(held.toString());
                if (suggestion.getKind() == Suggestion.TEXT
                        && suggestion.getDocumentType() == Suggestion.DOCUMENT_CARD) {
                    menu.add(Menu.NONE, 4, 0, "Add contact")
                            .setIcon(new ColorDrawable(Color.WHITE));
                }
            }));
            // Until the system's actions are out beside the app's: a soft frame can misread a
            // digit of the number, so that the system offers nothing for it, and the card's text
            // is read again each second.
            long deadline = SystemClock.uptimeMillis() + FIND_SECONDS * 1000;
            List<String> titles = new ArrayList<>();
            while (SystemClock.uptimeMillis() < deadline
                    && !(titles.contains("Add contact") && titles.size() >= 2)) {
                SystemClock.sleep(1000);
                titles.clear();
                for (AccessibilityNodeInfo button : buttons(automation)) {
                    titles.add(String.valueOf(button.getContentDescription()));
                }
            }
            SystemClock.sleep(OUT_MILLIS);
            titles.clear();
            for (AccessibilityNodeInfo button : buttons(automation)) {
                titles.add(String.valueOf(button.getContentDescription()));
            }
            Log.i(TAG, backend + " card's buttons: " + titles + "; menus as the app saw them: "
                    + offered + "; in view: " + onMain(camera::getSuggestions)
                    + "; text read: " + readText(camera));
            keep(automation, "card-actions-" + backend);
            assertTrue(backend + " never offered Add contact: " + titles + ", " + offered,
                    titles.contains("Add contact"));
            assertTrue(backend + " offered no system action beside Add contact: " + titles
                    + "; text read: " + readText(camera), titles.size() >= 2);
            assertEquals("the app's own come first", "Add contact", titles.get(0));
            onMain(() -> camera.setSuggestionActionCallback(null));
            onMain(() -> camera.setDetections(0));
            scenario.onActivity(activity -> activity.getCameraView().close());
        }
    }

    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            // The test activity's title bar lies over the top of the camera, where actions for
            // something near the top go, and would take the tap meant for them.
            if (activity.getActionBar() != null) {
                activity.getActionBar().hide();
            }
            CameraView camera = activity.getCameraView();
            held.set(camera);
            DeviceState.turnTheFlashOff(camera);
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
        assertTrue("the camera never opened on " + backend + " "
                + DeviceState.whyTheCameraMightNotOpen(), opened.await(30, TimeUnit.SECONDS));
        return held.get();
    }

    /** The text of each text suggestion in view now, a line a bar, for a failure to say. */
    @NonNull
    private static List<String> readText(@NonNull CameraView camera) {
        List<String> read = new ArrayList<>();
        for (Suggestion suggestion : onMain(camera::getSuggestions)) {
            if (suggestion.getText() != null) {
                read.add(suggestion.getText().getText().replace('\n', '|'));
            }
        }
        return read;
    }

    /** Waits for a suggestion of the code that says this, or returns null. */
    private static Suggestion awaitCode(@NonNull CameraView camera, @NonNull String value)
            throws InterruptedException {
        long deadline = SystemClock.uptimeMillis() + FIND_SECONDS * 1000;
        while (SystemClock.uptimeMillis() < deadline) {
            Suggestion code = latestCode(camera, value);
            if (code != null) {
                return code;
            }
            SystemClock.sleep(200);
        }
        return null;
    }

    /** The code that says this among what's in view now, or null. */
    private static Suggestion latestCode(@NonNull CameraView camera, @NonNull String value) {
        for (Suggestion suggestion : onMain(camera::getSuggestions)) {
            if (suggestion.getBarcode() != null
                    && value.equals(suggestion.getBarcode().getRawValue())) {
                return suggestion;
            }
        }
        return null;
    }

    /** The buttons a screen reader finds in the app's window now. */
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
        CharSequence name = node.getClassName();
        if (name != null && android.widget.Button.class.getName().contentEquals(name)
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
