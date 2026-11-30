package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PointF;
import android.net.Uri;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.test.DeviceState;
import com.xlythe.view.camera.viewer.ViewerTestActivity;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A sticker long pressed, which drags it out through the system's drag and drop, and let go on
 * the same view, moves there rather than being added a second time. The view takes drops, as an
 * editor with a sticker grid has it.
 */
@RunWith(AndroidJUnit4.class)
public final class OverlaySelfDropDeviceTest {
    /** The picture's size, in the units the stickers are kept in. */
    private static final int CANVAS_WIDTH = 800;

    /** The picture's height, in the units the stickers are kept in. */
    private static final int CANVAS_HEIGHT = 600;

    @Test
    public void aStickerDraggedOutAndLetGoOnItsViewMoves() throws Exception {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        File heart = copy("editor/heart.png", "self-drop-heart.png");
        AtomicReference<OverlayView> holder = new AtomicReference<>();
        try (ActivityScenario<ViewerTestActivity> scenario =
                ActivityScenario.launch(ViewerTestActivity.class)) {
            scenario.onActivity(activity -> {
                ViewGroup root = (ViewGroup) ((ViewGroup) activity.findViewById(
                        android.R.id.content)).getChildAt(0);
                OverlayView overlays = new OverlayView(activity);
                overlays.setCanvasSize(CANVAS_WIDTH, CANVAS_HEIGHT);
                overlays.setDropTargetEnabled(true);
                // Clear of the system bars, which take no injected touches.
                int height = activity.getResources().getDisplayMetrics().heightPixels;
                FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                        Gravity.CENTER);
                params.topMargin = height / 8;
                params.bottomMargin = height / 16;
                root.addView(overlays, params);
                holder.set(overlays);
            });
            instrumentation.waitForIdleSync();
            DeviceState.awaitInputFocus(scenario);
            onMain(() -> holder.get().addImage(Uri.fromFile(heart), "image/png",
                    new PointF(250, 300)));
            waitForDecode(holder);
            Overlay before = items(holder).get(0);

            OverlayView view = holder.get();
            int[] at = new int[2];
            onMain(() -> view.getLocationOnScreen(at));
            float scale = Math.min(view.getWidth() / (float) CANVAS_WIDTH,
                    view.getHeight() / (float) CANVAS_HEIGHT);
            float originX = at[0] + (view.getWidth() - CANVAS_WIDTH * scale) / 2f;
            float originY = at[1] + (view.getHeight() - CANVAS_HEIGHT * scale) / 2f;
            screenshot(instrumentation, "self-drop-0-before");
            longPressDrag(instrumentation, originX + 250 * scale, originY + 300 * scale,
                    originX + 550 * scale, originY + 300 * scale);
            screenshot(instrumentation, "self-drop-1-after");

            List<Overlay> after = items(holder);
            assertEquals("still one sticker", 1, after.size());
            assertEquals(before.getId(), after.get(0).getId());
            assertEquals("it moved to where it was let go", 550f, after.get(0).getCenterX(), 30f);
            assertEquals(300f, after.get(0).getCenterY(), 30f);
            onMain(() -> holder.get().undo());
            assertEquals("one undo puts it back", 250f, items(holder).get(0).getCenterX(), 1f);
            assertEquals(1, items(holder).size());
        }
    }

    /**
     * Holds a finger down long enough to start a drag, then carries it somewhere and lets go.
     * Injected through UiAutomation: once the drag starts, the events go to the system's drag
     * window, which Android 9 refuses this app's own injection into.
     */
    private static void longPressDrag(@NonNull Instrumentation instrumentation, float x0, float y0,
            float x1, float y1) {
        UiAutomation automation = instrumentation.getUiAutomation();
        long down = SystemClock.uptimeMillis();
        MotionEvent press = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x0, y0, 0);
        press.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        assertTrue(automation.injectInputEvent(press, true));
        press.recycle();
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 400L);
        int steps = 40;
        for (int i = 1; i <= steps; i++) {
            float t = i / (float) steps;
            int action = i == steps ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    x0 + (x1 - x0) * t, y0 + (y1 - y0) * t, 0);
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            automation.injectInputEvent(event, true);
            event.recycle();
            SystemClock.sleep(25);
        }
        SystemClock.sleep(1500);
    }

    private static void onMain(@NonNull Runnable runnable) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(runnable);
    }

    @NonNull
    private static List<Overlay> items(@NonNull AtomicReference<OverlayView> holder) {
        AtomicReference<List<Overlay>> items = new AtomicReference<>();
        onMain(() -> items.set(holder.get().getOverlays()));
        return items.get();
    }

    private static void waitForDecode(@NonNull AtomicReference<OverlayView> holder) {
        long until = SystemClock.uptimeMillis() + 10_000;
        AtomicReference<Boolean> decoded = new AtomicReference<>(false);
        while (SystemClock.uptimeMillis() < until) {
            onMain(() -> decoded.set(holder.get().isDecoded()));
            if (decoded.get()) {
                return;
            }
            SystemClock.sleep(100);
        }
        throw new AssertionError("the sticker never decoded");
    }

    @NonNull
    private static File copy(@NonNull String asset, @NonNull String name) throws IOException {
        Context context = InstrumentationRegistry.getInstrumentation().getContext();
        File file = new File(ApplicationProvider.getApplicationContext().getCacheDir(), name);
        try (InputStream input = context.getAssets().open(asset);
                OutputStream output = new FileOutputStream(file)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
        }
        return file;
    }

    private static void screenshot(@NonNull Instrumentation instrumentation,
            @NonNull String name) throws IOException {
        Bitmap screen = instrumentation.getUiAutomation().takeScreenshot();
        assertNotNull(screen);
        Context context = ApplicationProvider.getApplicationContext();
        File root = context.getExternalFilesDir(null);
        File folder = new File(root == null ? context.getFilesDir() : root, "editor-proof");
        assertTrue(folder.isDirectory() || folder.mkdirs());
        try (OutputStream out = new FileOutputStream(new File(folder, name + ".png"))) {
            screen.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }
}
