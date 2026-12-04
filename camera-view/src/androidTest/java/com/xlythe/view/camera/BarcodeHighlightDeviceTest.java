package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.AnimationUtils;

import androidx.annotation.NonNull;
import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.test.CameraTestActivity;
import com.xlythe.view.camera.test.DeviceState;
import com.xlythe.view.camera.ui.Motion;

import org.junit.After;
import org.junit.Assume;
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
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The barcode highlight on the real pipeline, on each backend: a code the camera sees is chosen
 * once it holds still, its pixels lift to the middle, and the app's actions grow out of it,
 * beside it and on the screen, where a finger presses them. Put back, they go with it. A lifted
 * code keeps its actions through the app going to the background, and on its side the screen
 * still has room for them.
 *
 * <p>It needs a code in front of the camera, so it runs only when told what that code says,
 * with {@code -e barcodeValue <what it says>}: on an emulator whose virtual scene has the code as
 * its wall poster, with the scene's camera pointed at it. Without that it is skipped, saying
 * so.</p>
 */
@RunWith(Parameterized.class)
public final class BarcodeHighlightDeviceTest {
    private static final String TAG = "BarcodeHighlightTest";

    /** The instrumentation argument naming what the code in front of the camera says. */
    private static final String VALUE_ARGUMENT = "barcodeValue";

    private static final long TIMEOUT_SECONDS = 30;

    /**
     * How long a code may take to be found and chosen. An emulator's ML Kit answers about once a
     * second, and choosing takes two answers that agree.
     */
    private static final long FIND_SECONDS = 90;

    /** The menu ids of the three actions offered. */
    private static final int OPEN = 1;
    private static final int COPY = 2;
    private static final int SHARE = 3;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions =
            GrantPermissionRule.grant(Manifest.permission.CAMERA);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    /** What the code in front of the camera says. */
    private String expected;

    public BarcodeHighlightDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue("no camera on this device",
                context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY));
        Bundle arguments = InstrumentationRegistry.getArguments();
        expected = arguments.getString(VALUE_ARGUMENT);
        Assume.assumeTrue("needs a code in front of the camera: run with -e " + VALUE_ARGUMENT
                + " and what it says", expected != null && !expected.isEmpty());
        // The old camera API paints its frames onto the scanner's surface with a Canvas, and
        // reading the planes of a surface filled that way aborts the process, with or without
        // the highlight. It needs its frames scanned from the preview callback, as a panorama's
        // are, before there is a code to highlight.
        Assume.assumeTrue("the old camera API cannot scan barcodes yet",
                backend != CameraView.Backend.LEGACY);
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /**
     * Found and held still, the code is chosen and lifts; its three actions grow out of it into
     * a row beside it, inside the screen, each drawn with its icon in a ring of light; a tap on
     * one is the app's and leaves the code up; put back, the actions go with it, and the code
     * isn't chosen again by itself until it's tapped.
     */
    @Test
    public void aCodeInViewLiftsWithTheAppsActionsBesideIt() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            Events events = new Events();
            scan(scenario, events);
            Barcode chosen = events.awaitChosen(1);
            assertEquals(expected, chosen.getRawValue());
            BarcodeHighlight highlight = child(camera, BarcodeHighlight.class);
            Thread.sleep(landedMillis(camera));

            Placement placement = placement(highlight);
            log(placement, "portrait");
            assertEquals(BarcodeHighlight.CHOSEN, placement.state);
            assertOnScreenBeside(placement);
            Bitmap screen = onScreen(camera);
            save(screen, "lifted");
            assertTheLiftedCodeShows(screen, placement);
            assertTheActionsShow(screen, placement);

            // Pressed through the window, as a finger would.
            tap(camera, placement.centres[2], placement.centres[3]);
            MenuItem pressed = events.awaitPressed(1);
            assertEquals(COPY, pressed.getItemId());
            onMain(() -> assertEquals("a press leaves the code up", BarcodeHighlight.CHOSEN,
                    highlight.getState()));
            assertTrue(events.dismissed.isEmpty());

            onMain(camera::dismissBarcode);
            events.awaitDismissed(1);
            Thread.sleep(scaled(camera, Motion.MORPH_MILLIS) + 500);
            onMain(() -> {
                assertTrue("the actions go with it", highlight.getActions().isEmpty());
                assertEquals(BarcodeHighlight.TRACKING, highlight.getState());
            });
            save(onScreen(camera), "put-back");

            // Put back, it isn't chosen again by itself, but a tap on it chooses it.
            Thread.sleep(4_000);
            assertEquals(1, events.chosen.size());
            float[] code = new float[2];
            onMain(() -> {
                assertFalse("it's still followed", highlight.getCodes().isEmpty());
                float[] shown = highlight.getCodes().get(0).shown;
                code[0] = (shown[0] + shown[2] + shown[4] + shown[6]) / 4f;
                code[1] = (shown[1] + shown[3] + shown[5] + shown[7]) / 4f;
            });
            tap(camera, code[0], code[1]);
            events.awaitChosen(2);
            Thread.sleep(landedMillis(camera));
            assertOnScreenBeside(placement(highlight));
            onMain(camera::exitBarcodeScanner);
        }
    }

    /**
     * A lifted code stays up while the app is in the background, as the app may still be acting
     * on it, and its actions come back with it, pressed into the listener scanning then.
     */
    @Test
    public void aLiftedCodeKeepsItsActionsThroughTheBackground() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario);
            Events before = new Events();
            scan(scenario, before);
            before.awaitChosen(1);
            Thread.sleep(landedMillis(camera));

            scenario.moveToState(Lifecycle.State.CREATED);
            scenario.moveToState(Lifecycle.State.RESUMED);
            camera = open(scenario);
            Events after = new Events();
            scan(scenario, after);
            Thread.sleep(2_000);

            BarcodeHighlight highlight = child(camera, BarcodeHighlight.class);
            Placement placement = placement(highlight);
            log(placement, "after the background");
            assertEquals(BarcodeHighlight.CHOSEN, placement.state);
            assertOnScreenBeside(placement);
            save(onScreen(camera), "after-background");
            tap(camera, placement.centres[0], placement.centres[1]);
            assertEquals(OPEN, after.awaitPressed(1).getItemId());
            assertTrue("not chosen again: it never went back", after.chosen.isEmpty());
            onMain(camera::exitBarcodeScanner);
        }
    }

    /**
     * On its side, with the code lifted to the middle of a short screen, the actions still find
     * room beside it, inside the screen and clear of the system's bars.
     */
    @Test
    public void onItsSideTheActionsStillFitBesideTheCode() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> activity.setRequestedOrientation(
                    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE));
            try {
                waitForLandscape(scenario);
                CameraView camera = open(scenario);
                Events events = new Events();
                scan(scenario, events);
                assertEquals(expected, events.awaitChosen(1).getRawValue());
                Thread.sleep(landedMillis(camera));
                BarcodeHighlight highlight = child(camera, BarcodeHighlight.class);
                Placement placement = placement(highlight);
                log(placement, "landscape");
                assertTrue("landscape", placement.width > placement.height);
                assertOnScreenBeside(placement);
                Bitmap screen = onScreen(camera);
                save(screen, "landscape");
                assertTheActionsShow(screen, placement);
                onMain(camera::exitBarcodeScanner);
            } finally {
                scenario.onActivity(activity -> activity.setRequestedOrientation(
                        ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED));
            }
        }
    }

    /** Turns the highlight on and scans for QR codes, offering three actions for a chosen one. */
    private void scan(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull Events events) {
        AtomicReference<Boolean> started = new AtomicReference<>(false);
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            camera.setBarcodeHighlightEnabled(true);
            started.set(camera.enterBarcodeScanner(events, Barcode.Format.QR_CODE));
        });
        assertTrue("the scanner did not start", started.get());
    }

    /** What the highlight tells the app. */
    private static final class Events implements CameraView.BarcodeDetectorListener {
        final List<Barcode> chosen = new CopyOnWriteArrayList<>();
        final List<Barcode> dismissed = new CopyOnWriteArrayList<>();
        final List<MenuItem> pressed = new CopyOnWriteArrayList<>();

        @Override
        public void onBarcodeFound(List<Barcode> barcodes) {}

        @Override
        public void onBarcodeChosen(@NonNull Barcode barcode) {
            chosen.add(barcode);
        }

        @Override
        public void onBarcodeDismissed(@NonNull Barcode barcode) {
            dismissed.add(barcode);
        }

        @Override
        public void onCreateBarcodeActions(@NonNull Barcode barcode, @NonNull Menu menu) {
            menu.add(Menu.NONE, OPEN, 0, "open").setIcon(android.R.drawable.ic_menu_view);
            menu.add(Menu.NONE, COPY, 1, "copy").setIcon(android.R.drawable.ic_menu_edit);
            menu.add(Menu.NONE, SHARE, 2, "share").setIcon(android.R.drawable.ic_menu_share);
        }

        @Override
        public boolean onBarcodeActionClicked(@NonNull Barcode barcode, @NonNull MenuItem item) {
            pressed.add(item);
            return true;
        }

        Barcode awaitChosen(int count) throws InterruptedException {
            await(chosen, count, FIND_SECONDS, "chosen");
            return chosen.get(count - 1);
        }

        void awaitDismissed(int count) throws InterruptedException {
            await(dismissed, count, TIMEOUT_SECONDS, "dismissed");
        }

        MenuItem awaitPressed(int count) throws InterruptedException {
            await(pressed, count, TIMEOUT_SECONDS, "pressed");
            return pressed.get(count - 1);
        }

        private static void await(@NonNull List<?> list, int count, long seconds,
                @NonNull String what) throws InterruptedException {
            long end = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(seconds);
            while (list.size() < count && SystemClock.uptimeMillis() < end) {
                Thread.sleep(100);
            }
            assertTrue("not " + what + " " + count + " times in " + seconds + " s",
                    list.size() >= count);
        }
    }

    /** Where the highlight has the chosen code and its actions. */
    private static final class Placement {
        int state;
        int count;
        int side;
        int width;
        int height;
        final float[] centres = new float[BarcodeHighlight.MAX_ACTIONS * 2];
        final float[] growth = new float[BarcodeHighlight.MAX_ACTIONS];
        final float[] card = new float[8];
        final RectF cardBounds = new RectF();
        final RectF safe = new RectF();
        float density;
    }

    @NonNull
    private static Placement placement(@NonNull BarcodeHighlight highlight) {
        Placement placement = new Placement();
        onMain(() -> {
            long now = AnimationUtils.currentAnimationTimeMillis();
            placement.state = highlight.getState();
            placement.count = highlight.getActions().size();
            placement.side = highlight.actionsAt(now, placement.centres, placement.growth);
            highlight.chosenCorners(now, placement.card);
            placement.safe.set(highlight.getSafeArea());
            placement.width = highlight.getWidth();
            placement.height = highlight.getHeight();
            placement.density = highlight.getResources().getDisplayMetrics().density;
        });
        float[] q = placement.card;
        placement.cardBounds.set(Math.min(Math.min(q[0], q[2]), Math.min(q[4], q[6])),
                Math.min(Math.min(q[1], q[3]), Math.min(q[5], q[7])),
                Math.max(Math.max(q[0], q[2]), Math.max(q[4], q[6])),
                Math.max(Math.max(q[1], q[3]), Math.max(q[5], q[7])));
        return placement;
    }

    /**
     * Three actions, fully out, inside the safe area and so the screen, in a line clear of the
     * card and as close to it as the margin, centred on it as far as the screen allows.
     */
    private static void assertOnScreenBeside(@NonNull Placement placement) {
        assertEquals(3, placement.count);
        float radius = BarcodeHighlight.ACTION_SIZE_DP * placement.density / 2f;
        float margin = BarcodeHighlight.ACTION_MARGIN_DP * placement.density;
        assertTrue("beside the code, not over it: side " + placement.side,
                placement.side != BarcodeActionLayout.OVER);
        assertTrue("the safe area is inside the view: " + placement.safe,
                placement.safe.left >= 0 && placement.safe.top >= 0
                        && placement.safe.right <= placement.width
                        && placement.safe.bottom <= placement.height);
        for (int i = 0; i < placement.count; i++) {
            float x = placement.centres[i * 2];
            float y = placement.centres[i * 2 + 1];
            String which = "action " + i + " at " + x + "," + y;
            assertEquals(which + " fully out", 1f, placement.growth[i], 0.02f);
            assertTrue(which + " inside " + placement.safe, x - radius >= placement.safe.left - 1
                    && x + radius <= placement.safe.right + 1
                    && y - radius >= placement.safe.top - 1
                    && y + radius <= placement.safe.bottom + 1);
            RectF button = new RectF(x - radius, y - radius, x + radius, y + radius);
            assertFalse(which + " clear of the card " + placement.cardBounds,
                    RectF.intersects(button, placement.cardBounds));
            float gap = gap(button, placement.cardBounds);
            assertEquals(which + " the margin from the card", margin, gap, 2f);
        }
        if (placement.side == BarcodeActionLayout.ABOVE
                || placement.side == BarcodeActionLayout.BELOW) {
            float middle = (placement.centres[0] + placement.centres[4]) / 2f;
            float room = placement.safe.width() / 2f - (placement.centres[4]
                    - placement.centres[0]) / 2f - radius;
            if (Math.abs(placement.cardBounds.centerX() - placement.safe.centerX()) < room) {
                assertEquals("centred on the card", placement.cardBounds.centerX(), middle, 2f);
            }
        }
    }

    /** The space between a button and the card, on the side it's on. */
    private static float gap(@NonNull RectF button, @NonNull RectF card) {
        if (button.bottom <= card.top) {
            return card.top - button.bottom;
        }
        if (button.top >= card.bottom) {
            return button.top - card.bottom;
        }
        if (button.left >= card.right) {
            return button.left - card.right;
        }
        return card.left - button.right;
    }

    /**
     * The card shows a code: its middle has both the dark and the light modules of one, and the
     * preview round it is dimmed.
     */
    private void assertTheLiftedCodeShows(@NonNull Bitmap screen, @NonNull Placement placement) {
        RectF card = new RectF(placement.cardBounds);
        card.inset(card.width() * 0.2f, card.height() * 0.2f);
        int dark = 0;
        int light = 0;
        int total = 0;
        for (int y = (int) card.top; y < card.bottom; y += 3) {
            for (int x = (int) card.left; x < card.right; x += 3) {
                float luma = luma(screen.getPixel(x, y));
                if (luma < 90) {
                    dark++;
                } else if (luma > 150) {
                    light++;
                }
                total++;
            }
        }
        Log.i(TAG, String.format(Locale.US, "%s: card %s dark %d light %d of %d", backend,
                placement.cardBounds.toShortString(), dark, light, total));
        assertTrue("the card has a code's dark modules: " + dark + " of " + total,
                dark > total / 10);
        assertTrue("and its light ones: " + light + " of " + total, light > total / 10);
    }

    /**
     * Each action shows: light at its middle, where its icon is drawn white, and a ring of
     * coloured light round it, over a pool darker than the scrim.
     */
    private void assertTheActionsShow(@NonNull Bitmap screen, @NonNull Placement placement) {
        float radius = BarcodeHighlight.ACTION_SIZE_DP * placement.density / 2f;
        float icon = 12f * placement.density;
        for (int i = 0; i < placement.count; i++) {
            int cx = Math.round(placement.centres[i * 2]);
            int cy = Math.round(placement.centres[i * 2 + 1]);
            float brightest = 0f;
            float darkest = 255f;
            for (int y = Math.round(cy - icon); y <= cy + icon; y++) {
                for (int x = Math.round(cx - icon); x <= cx + icon; x++) {
                    float luma = luma(screen.getPixel(x, y));
                    brightest = Math.max(brightest, luma);
                    darkest = Math.min(darkest, luma);
                }
            }
            float ring = 0f;
            for (int k = 0; k < 64; k++) {
                double angle = 2 * Math.PI * k / 64;
                int x = Math.round(cx + radius * (float) Math.cos(angle));
                int y = Math.round(cy + radius * (float) Math.sin(angle));
                int color = screen.getPixel(x, y);
                ring = Math.max(ring, saturation(color) * luma(color));
            }
            Log.i(TAG, String.format(Locale.US,
                    "%s: action %d at %d,%d icon %.0f on %.0f ring %.0f", backend, i, cx, cy,
                    brightest, darkest, ring));
            // A framework menu icon is thin strokes, so its brightest pixels are edges blended
            // with the pool round them.
            assertTrue("action " + i + "'s icon, white: " + brightest, brightest > 150);
            // Over a white wall the pool is still lit a little by the scene and the ring's glow.
            assertTrue("against its dark pool: " + darkest, brightest - darkest > 100);
            assertTrue("action " + i + "'s ring of coloured light: " + ring, ring > 60);
        }
    }

    private static float luma(int color) {
        return 0.299f * Color.red(color) + 0.587f * Color.green(color)
                + 0.114f * Color.blue(color);
    }

    private static float saturation(int color) {
        float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        return hsv[1];
    }

    /** How long after being chosen the card has landed and its actions are all out. */
    private static long landedMillis(@NonNull View view) {
        return scaled(view, Math.round(Motion.ARRIVAL * Motion.MORPH_MILLIS
                + Motion.MORPH_MILLIS + 3 * BarcodeHighlight.ACTION_STAGGER_MILLIS)) + 800;
    }

    private static long scaled(@NonNull View view, long millis) {
        return Math.round(millis * Math.max(0f, Motion.durationScale(view.getContext())));
    }

    /** Taps a point in the view through the window, as a finger would. */
    private static void tap(@NonNull View view, float x, float y) {
        int[] location = new int[2];
        onMain(() -> view.getLocationOnScreen(location));
        float screenX = location[0] + x;
        float screenY = location[1] + y;
        long down = SystemClock.uptimeMillis();
        MotionEvent press = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, screenX,
                screenY, 0);
        MotionEvent release = MotionEvent.obtain(down, down + 60, MotionEvent.ACTION_UP,
                screenX, screenY, 0);
        InstrumentationRegistry.getInstrumentation().sendPointerSync(press);
        InstrumentationRegistry.getInstrumentation().sendPointerSync(release);
        press.recycle();
        release.recycle();
    }

    private void waitForLandscape(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        long end = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        boolean[] landscape = new boolean[1];
        while (SystemClock.uptimeMillis() < end) {
            scenario.onActivity(activity -> {
                View camera = activity.getCameraView();
                landscape[0] = camera.getWidth() > camera.getHeight();
            });
            if (landscape[0]) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("the activity did not turn onto its side");
    }

    private void log(@NonNull Placement placement, @NonNull String when) {
        Log.i(TAG, String.format(Locale.US, "%s %s: state %d side %d in %dx%d safe %s card %s"
                        + " actions %s growth %s", backend, when, placement.state, placement.side,
                placement.width, placement.height, placement.safe.toShortString(),
                placement.cardBounds.toShortString(),
                Arrays.toString(Arrays.copyOf(placement.centres, placement.count * 2)),
                Arrays.toString(Arrays.copyOf(placement.growth, placement.count))));
    }

    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario)
            throws InterruptedException {
        java.util.concurrent.CountDownLatch opened = new java.util.concurrent.CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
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
        assertTrue("the camera did not open", opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertNotNull(held.get());
        return held.get();
    }

    private static void onMain(@NonNull Runnable runnable) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(runnable);
    }

    @NonNull
    private static <T extends View> T child(@NonNull CameraView camera, @NonNull Class<T> type) {
        AtomicReference<T> found = new AtomicReference<>();
        onMain(() -> {
            for (int i = 0; i < camera.getChildCount(); i++) {
                if (type.isInstance(camera.getChildAt(i))) {
                    found.set(type.cast(camera.getChildAt(i)));
                }
            }
        });
        assertNotNull("CameraView has no " + type.getSimpleName(), found.get());
        return found.get();
    }

    /** What the view shows, cut out of a screenshot. */
    @NonNull
    private static Bitmap onScreen(@NonNull View view) {
        int[] location = new int[2];
        int[] size = new int[2];
        onMain(() -> {
            view.getLocationOnScreen(location);
            size[0] = view.getWidth();
            size[1] = view.getHeight();
        });
        Bitmap screen = InstrumentationRegistry.getInstrumentation().getUiAutomation()
                .takeScreenshot();
        assertNotNull("the screen could not be captured", screen);
        int left = Math.max(location[0], 0);
        int top = Math.max(location[1], 0);
        return Bitmap.createBitmap(screen, left, top, Math.min(size[0], screen.getWidth() - left),
                Math.min(size[1], screen.getHeight() - top));
    }

    /** Keeps a frame in the app's external files, under frames, to look at after the run. */
    private void save(@NonNull Bitmap frame, @NonNull String name) {
        File directory = new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getExternalFilesDir(null), "frames");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            return;
        }
        File file = new File(directory,
                ("barcode-" + backend + "-" + name).toLowerCase(Locale.US) + ".png");
        try (FileOutputStream out = new FileOutputStream(file)) {
            frame.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (IOException e) {
            Log.w(TAG, "Unable to keep " + name, e);
        }
    }
}
