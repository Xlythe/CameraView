package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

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
import java.io.OutputStream;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Cropping, snapping, squaring up and filtering on a device, by the system's own input: a frame
 * dragged near a square snaps to it; a screenshot's bars are cropped off by snapping to them; a
 * page photographed at an angle is squared up, a corner dragged away and snapped back; the page
 * found and squared up under a sticker the edits lay over it; a filter chosen and undone with
 * the crop through one EditHistory; and each result saved by PictureEditor. Each snap is counted where the view asks for haptic feedback. Paced for a
 * screen recording; what the screen shows is written to editor-proof.
 */
@RunWith(AndroidJUnit4.class)
public final class CropDeviceTest {
    private static final String TAG = "CropDevice";

    @Test
    public void framesSnapPagesSquareUpAndFiltersApply() throws Exception {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = ApplicationProvider.getApplicationContext();
        AtomicReference<CropView> holder = new AtomicReference<>();
        AtomicReference<FilterStripView> stripHolder = new AtomicReference<>();
        AtomicInteger ticks = new AtomicInteger();
        EditHistory history = new EditHistory();
        try (ActivityScenario<ViewerTestActivity> scenario =
                     ActivityScenario.launch(ViewerTestActivity.class)) {
            scenario.onActivity(activity -> {
                ViewGroup root = (ViewGroup) ((ViewGroup) activity.findViewById(
                        android.R.id.content)).getChildAt(0);
                LinearLayout column = new LinearLayout(activity);
                column.setOrientation(LinearLayout.VERTICAL);
                CropView crop = new CropView(activity) {
                    @Override
                    public boolean performHapticFeedback(int feedback) {
                        ticks.incrementAndGet();
                        return super.performHapticFeedback(feedback);
                    }
                };
                FilterStripView strip = new FilterStripView(activity);
                // Clear of the system bars, which take no injected touches, whatever the
                // window lays out behind them.
                LinearLayout.LayoutParams cropParams = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
                int margin = activity.getResources().getDisplayMetrics().heightPixels / 8;
                cropParams.setMargins(0, margin, 0, margin / 2);
                column.addView(crop, cropParams);
                column.addView(strip, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
                root.addView(column);
                history.attach(crop);
                history.attach(strip);
                holder.set(crop);
                stripHolder.set(strip);
            });
            instrumentation.waitForIdleSync();
            DeviceState.awaitInputFocus(scenario);
            CropView view = holder.get();

            // 1. A landscape, its frame dragged by a corner to about a square: it snaps there.
            Bitmap landscape = landscape(1200, 800);
            scenario.onActivity(activity -> {
                view.setPicture(landscape);
                stripHolder.get().setPicture(landscape);
            });
            SystemClock.sleep(800);
            RectF frame = frameOnScreen(view, 1200, 800);
            screenshot(instrumentation, "crop-0-landscape");
            float side = frame.height();
            drag(instrumentation, frame.right - 2, frame.bottom - 2,
                    frame.left + side * 1.02f, frame.bottom - 2);
            PictureEdits squared = onMain(scenario, view::getEdits);
            RectF crop = squared.getCrop();
            assertNotNull(crop);
            float proportion = crop.width() * 1200 / (crop.height() * 800);
            Log.i(TAG, "Dragged to a proportion of " + proportion + ", ticks " + ticks.get());
            assertEquals("snapped to a square", 1f, proportion, 0.005f);
            assertTrue("the snap ticked", ticks.get() > 0);
            screenshot(instrumentation, "crop-1-square");

            // 2. A filter chosen on the strip, then undone with the crop through EditHistory.
            View grey = ((ViewGroup) stripHolder.get().getChildAt(0)).getChildAt(1);
            int[] at = new int[2];
            grey.getLocationOnScreen(at);
            tap(instrumentation, at[0] + grey.getWidth() / 2f, at[1] + grey.getHeight() / 2f);
            assertEquals(1, (int) onMain(scenario, stripHolder.get()::getSelectedIndex));
            File filtered = new File(context.getCacheDir(), "crop-filtered.jpg");
            File landscapeFile = save(landscape, "crop-landscape.png");
            PictureEdits withFilter = new PictureEdits.Builder(squared)
                    .setColorMatrix(onMain(scenario, stripHolder.get()::getColorMatrix)).build();
            edit(landscapeFile, filtered, withFilter);
            Bitmap filteredResult = BitmapFactory.decodeFile(filtered.getPath());
            assertNotNull(filteredResult);
            assertEquals(filteredResult.getWidth(), filteredResult.getHeight(), 2);
            int c = filteredResult.getPixel(filteredResult.getWidth() / 2,
                    filteredResult.getHeight() / 4);
            assertEquals("grey", Color.red(c), Color.blue(c), 12);
            proof("crop-2-saved-square-grey", filteredResult);
            scenario.onActivity(activity -> history.undo());
            assertEquals("the filter went first", 0,
                    (int) onMain(scenario, stripHolder.get()::getSelectedIndex));
            scenario.onActivity(activity -> history.undo());
            assertEquals("then the crop", null, onMain(scenario, view::getEdits).getCrop());
            SystemClock.sleep(600);

            // 3. A screenshot: its top edge dragged near the status bar snaps to its end.
            Bitmap shot = screenshotPicture(1080, 2400, 126, 168);
            scenario.onActivity(activity -> view.setPicture(shot));
            SystemClock.sleep(800);
            frame = frameOnScreen(view, 1080, 2400);
            float scale = frame.height() / 2400f;
            int before = ticks.get();
            drag(instrumentation, frame.centerX(), frame.top + 1, frame.centerX(),
                    frame.top + 126 * scale - 4);
            drag(instrumentation, frame.centerX(), frame.bottom - 1, frame.centerX(),
                    frame.bottom - 168 * scale + 4);
            RectF trimmed = onMain(scenario, view::getEdits).getCrop();
            assertNotNull(trimmed);
            Log.i(TAG, "Screenshot cropped to " + trimmed);
            assertEquals(126 / 2400f, trimmed.top, 0.002f);
            assertEquals(1 - 168 / 2400f, trimmed.bottom, 0.002f);
            assertTrue(ticks.get() >= before + 2);
            screenshot(instrumentation, "crop-3-screenshot-bars");
            File trimmedFile = new File(context.getCacheDir(), "crop-trimmed.png");
            edit(save(shot, "crop-shot.png"), trimmedFile,
                    onMain(scenario, view::getEdits));
            Bitmap trimmedResult = BitmapFactory.decodeFile(trimmedFile.getPath());
            assertEquals(2400 - 126 - 168, trimmedResult.getHeight(), 3);
            assertTrue("no status bar left", Color.blue(trimmedResult.getPixel(5, 1)) > 0xC0
                    || Color.red(trimmedResult.getPixel(5, 1)) > 0x40);
            proof("crop-4-saved-screenshot", trimmedResult);

            // 4. A page photographed at an angle: found, squared up, a corner dragged and
            // snapped back, then saved at A4's proportions with its text cleaned up.
            // An A4 page as a phone's camera sees it, leaning back and to one side.
            float[] corners = project(210, 297, 430, 0.5, 0.3, 0.1, 1300, 1600, 1200);
            Bitmap photo = photographed(page(840, 1188), 1600, 1200, corners);
            scenario.onActivity(activity -> {
                view.setPicture(photo);
                view.setPerspectiveMode(true);
            });
            // Long enough for the handles to pull onto the page.
            SystemClock.sleep(1600);
            assertTrue(onMain(scenario, view::hasDocument));
            screenshot(instrumentation, "crop-5-perspective-found");
            RectF whole = pictureOnScreen(view, 1600, 1200);
            float cx = whole.left + corners[0] * whole.width();
            float cy = whole.top + corners[1] * whole.height();
            drag(instrumentation, cx, cy, cx - 60, cy - 50);
            float[] moved = onMain(scenario, view::getEdits).getPerspective();
            assertNotNull(moved);
            assertTrue("dragged away", Math.abs(moved[0] - corners[0]) > 0.02f);
            before = ticks.get();
            drag(instrumentation, cx - 60, cy - 50, cx + 6, cy + 5);
            float[] snapped = onMain(scenario, view::getEdits).getPerspective();
            assertNotNull(snapped);
            assertEquals("snapped back", corners[0], snapped[0], 0.015f);
            assertTrue(ticks.get() > before);
            screenshot(instrumentation, "crop-6-corner-snapped");
            scenario.onActivity(activity -> view.setPerspectiveMode(false));
            SystemClock.sleep(800);
            screenshot(instrumentation, "crop-7-squared-up");
            File pageFile = new File(context.getCacheDir(), "crop-page.jpg");
            File photoFile = save(photo, "crop-photo.jpg");
            proof("crop-8-photo-before", photo);
            edit(photoFile, pageFile, new PictureEdits.Builder(onMain(scenario, view::getEdits))
                    .setDocumentCleanup(true).build());
            Bitmap squaredPage = BitmapFactory.decodeFile(pageFile.getPath());
            assertNotNull(squaredPage);
            Log.i(TAG, "Squared up to " + squaredPage.getWidth() + "x"
                    + squaredPage.getHeight());
            assertEquals("A4", 210f / 297f,
                    squaredPage.getWidth() / (float) squaredPage.getHeight(), 0.012f);
            int mark = squaredPage.getPixel(squaredPage.getWidth() / 10,
                    squaredPage.getWidth() / 10);
            assertTrue("the red mark is at the top left", Color.red(mark) > 160
                    && Color.blue(mark) < 110);
            proof("crop-9-page-after", squaredPage);
            SystemClock.sleep(800);

            // 5. The page under a sticker the edits lay over its middle: the view draws the
            // sticker, still finds the page beneath it, and squares the two up together.
            Bitmap sticker = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888);
            Paint red = new Paint(Paint.ANTI_ALIAS_FLAG);
            red.setColor(Color.rgb(220, 30, 60));
            float pageX = (corners[0] + corners[2] + corners[4] + corners[6]) / 4 * 1600;
            float pageY = (corners[1] + corners[3] + corners[5] + corners[7]) / 4 * 1200;
            new Canvas(sticker).drawCircle(pageX, pageY, 220, red);
            scenario.onActivity(activity -> view.setEdits(
                    new PictureEdits.Builder().setOverlay(sticker).build()));
            SystemClock.sleep(800);
            screenshot(instrumentation, "crop-10-page-under-sticker");
            assertTrue("the page is found beneath the sticker",
                    onMain(scenario, view::hasDocument));
            assertTrue(onMain(scenario, view::fitDocument));
            // Long enough for the outline to land on the page and the page to square up.
            SystemClock.sleep(2000);
            screenshot(instrumentation, "crop-11-squared-up-with-sticker");
            float[] under = onMain(scenario, view::getEdits).getPerspective();
            assertNotNull(under);
            for (int i = 0; i < 8; i++) {
                assertEquals("corner " + i / 2, corners[i], under[i], 0.015f);
            }
            File stickerPage = new File(context.getCacheDir(), "crop-sticker-page.jpg");
            edit(photoFile, stickerPage, onMain(scenario, view::getEdits));
            Bitmap squaredWithSticker = BitmapFactory.decodeFile(stickerPage.getPath());
            assertNotNull(squaredWithSticker);
            assertEquals("A4", 210f / 297f, squaredWithSticker.getWidth()
                    / (float) squaredWithSticker.getHeight(), 0.012f);
            int middle = squaredWithSticker.getPixel(squaredWithSticker.getWidth() / 2,
                    squaredWithSticker.getHeight() / 2);
            assertTrue("the sticker is squared up with the page", Color.red(middle) > 160
                    && Color.green(middle) < 90);
            proof("crop-12-sticker-page-after", squaredWithSticker);
            SystemClock.sleep(800);
        }
    }

    // ---------- Pictures ----------

    @NonNull
    private static Bitmap landscape(int width, int height) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(0xFF90CAF9);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xFFFFE082);
        canvas.drawCircle(width * 0.8f, height * 0.25f, height * 0.1f, paint);
        paint.setColor(0xFF2E7D32);
        canvas.drawRect(0, height * 0.6f, width, height, paint);
        paint.setColor(0xFFE53935);
        canvas.drawRect(width * 0.1f, height * 0.45f, width * 0.25f, height * 0.7f, paint);
        return bitmap;
    }

    @NonNull
    private static Bitmap screenshotPicture(int width, int height, int statusBar,
            int navigationBar) {
        Bitmap shot = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(shot);
        canvas.drawColor(0xFFF5F5F5);
        Random random = new Random(3);
        Paint paint = new Paint();
        for (int i = 0; i < 40; i++) {
            paint.setColor(Color.rgb(random.nextInt(256), random.nextInt(256),
                    random.nextInt(256)));
            float x = random.nextInt(width);
            float y = statusBar + random.nextInt(height - statusBar - navigationBar);
            canvas.drawRect(x, y, x + width / 4f, y + height / 30f, paint);
        }
        paint.setColor(0xFF1A237E);
        canvas.drawRect(0, 0, width, statusBar, paint);
        paint.setColor(Color.WHITE);
        canvas.drawRect(width * 0.05f, statusBar * 0.3f, width * 0.15f, statusBar * 0.7f, paint);
        canvas.drawRect(width * 0.85f, statusBar * 0.3f, width * 0.95f, statusBar * 0.7f, paint);
        paint.setColor(Color.BLACK);
        canvas.drawRect(0, height - navigationBar, width, height, paint);
        paint.setColor(Color.WHITE);
        for (int i = 1; i <= 3; i++) {
            canvas.drawCircle(width * i / 4f, height - navigationBar / 2f, navigationBar * 0.25f,
                    paint);
        }
        return shot;
    }

    /** White paper with rows of text, a red mark at its top left and a blue one bottom right. */
    @NonNull
    private static Bitmap page(int width, int height) {
        Bitmap page = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(page);
        canvas.drawColor(Color.WHITE);
        Paint ink = new Paint();
        ink.setColor(0xFF202020);
        float margin = width * 0.1f;
        float line = height / 24f;
        Random random = new Random(7);
        for (float y = height * 0.2f; y < height * 0.8f; y += line * 1.6f) {
            float x = margin;
            while (x < width - margin) {
                float word = line * (1 + random.nextInt(4));
                canvas.drawRect(x, y, Math.min(width - margin, x + word), y + line * 0.6f, ink);
                x += word + line * 0.6f;
            }
        }
        Paint mark = new Paint();
        float size = width * 0.12f;
        mark.setColor(Color.RED);
        canvas.drawRect(margin * 0.4f, margin * 0.4f, margin * 0.4f + size, margin * 0.4f + size,
                mark);
        mark.setColor(Color.BLUE);
        canvas.drawRect(width - margin * 0.4f - size, height - margin * 0.4f - size,
                width - margin * 0.4f, height - margin * 0.4f, mark);
        return page;
    }

    /** Something lying on a dark, grainy table at an angle, with a shadow across it. */
    @NonNull
    private static Bitmap photographed(@NonNull Bitmap thing, int width, int height,
            @NonNull float[] corners) {
        Bitmap photo = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(photo);
        canvas.drawColor(0xFF3A2A20);
        Random random = new Random(11);
        Paint grain = new Paint();
        for (int i = 0; i < width * height / 40; i++) {
            int shade = 0x30 + random.nextInt(0x28);
            grain.setColor(Color.rgb(shade + 8, shade, shade - 6));
            float x = random.nextInt(width);
            float y = random.nextInt(height);
            canvas.drawRect(x, y, x + 2, y + 2, grain);
        }
        Matrix matrix = new Matrix();
        float[] to = new float[8];
        for (int i = 0; i < 8; i += 2) {
            to[i] = corners[i] * width;
            to[i + 1] = corners[i + 1] * height;
        }
        matrix.setPolyToPoly(new float[] {0, 0, thing.getWidth(), 0, thing.getWidth(),
                thing.getHeight(), 0, thing.getHeight()}, 0, to, 0, 4);
        canvas.drawBitmap(thing, matrix, new Paint(Paint.FILTER_BITMAP_FLAG));
        Paint shadow = new Paint();
        shadow.setShader(new android.graphics.LinearGradient(0, 0, width, 0, 0x00000000,
                0x66000000, android.graphics.Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, width, height, shadow);
        return photo;
    }

    /**
     * Where a camera of a focal length, in pixels, pointing at the middle of a picture of a size,
     * sees the corners of a rectangle of a size tilted toward it, as fractions clockwise from the
     * top left.
     */
    @NonNull
    private static float[] project(double rectWidth, double rectHeight, double distance,
            double tiltX, double tiltY, double turn, double focal, int width, int height) {
        double[][] world = {
            {-rectWidth / 2, -rectHeight / 2}, {rectWidth / 2, -rectHeight / 2},
            {rectWidth / 2, rectHeight / 2}, {-rectWidth / 2, rectHeight / 2},
        };
        float[] corners = new float[8];
        for (int i = 0; i < 4; i++) {
            double x = world[i][0] * Math.cos(turn) - world[i][1] * Math.sin(turn);
            double y = world[i][0] * Math.sin(turn) + world[i][1] * Math.cos(turn);
            double y1 = y * Math.cos(tiltX);
            double z1 = y * Math.sin(tiltX);
            double x2 = x * Math.cos(tiltY) + z1 * Math.sin(tiltY);
            double z2 = -x * Math.sin(tiltY) + z1 * Math.cos(tiltY);
            double depth = distance + z2;
            corners[i * 2] = (float) ((focal * x2 / depth + width / 2.0) / width);
            corners[i * 2 + 1] = (float) ((focal * y1 / depth + height / 2.0) / height);
        }
        return corners;
    }

    // ---------- Where things are ----------

    /** Where the frame of a picture of a size lies on screen, with no edits: fitted, padded. */
    @NonNull
    private static RectF frameOnScreen(@NonNull View view, int width, int height) {
        return pictureOnScreen(view, width, height);
    }

    @NonNull
    private static RectF pictureOnScreen(@NonNull View view, int width, int height) {
        int[] at = new int[2];
        view.getLocationOnScreen(at);
        float padding = 24 * view.getResources().getDisplayMetrics().density;
        float availableWidth = view.getWidth() - 2 * padding;
        float availableHeight = view.getHeight() - 2 * padding;
        float scale = Math.min(availableWidth / width, availableHeight / height);
        float left = at[0] + padding + (availableWidth - width * scale) / 2;
        float top = at[1] + padding + (availableHeight - height * scale) / 2;
        return new RectF(left, top, left + width * scale, top + height * scale);
    }

    // ---------- Helpers ----------

    private static <T> T onMain(@NonNull ActivityScenario<ViewerTestActivity> scenario,
            @NonNull Callable<T> question) {
        AtomicReference<T> answer = new AtomicReference<>();
        scenario.onActivity(activity -> {
            try {
                answer.set(question.call());
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        return answer.get();
    }

    @NonNull
    private static File save(@NonNull Bitmap bitmap, @NonNull String name) throws IOException {
        File file = new File(ApplicationProvider.getApplicationContext().getCacheDir(), name);
        try (OutputStream out = new FileOutputStream(file)) {
            assertTrue(bitmap.compress(name.endsWith(".png") ? Bitmap.CompressFormat.PNG
                    : Bitmap.CompressFormat.JPEG, 95, out));
        }
        return file;
    }

    private static void edit(@NonNull File source, @NonNull File output,
            @NonNull PictureEdits edits) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Boolean> succeeded = new AtomicReference<>(false);
        new Handler(Looper.getMainLooper()).post(() -> {
            PictureEditor editor = new PictureEditor(ApplicationProvider.getApplicationContext(),
                    Uri.fromFile(source), output, edits);
            editor.setOnPictureEditedListener(new PictureEditor.OnPictureEditedListener() {
                @Override
                public void onPictureEdited(@NonNull File file) {
                    succeeded.set(true);
                    done.countDown();
                }

                @Override
                public void onFailure() {
                    done.countDown();
                }
            });
            editor.start();
        });
        assertTrue(done.await(60, TimeUnit.SECONDS));
        assertTrue("edited " + source, succeeded.get());
    }

    private static void drag(@NonNull Instrumentation instrumentation, float x0, float y0,
            float x1, float y1) {
        long down = SystemClock.uptimeMillis();
        int steps = 30;
        for (int i = 0; i <= steps; i++) {
            float t = i / (float) steps;
            int action = i == 0 ? MotionEvent.ACTION_DOWN
                    : i == steps ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            MotionEvent event = MotionEvent.obtain(down, down + i * 25L, action,
                    x0 + (x1 - x0) * t, y0 + (y1 - y0) * t, 0);
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            instrumentation.sendPointerSync(event);
            event.recycle();
            SystemClock.sleep(25);
        }
        SystemClock.sleep(500);
    }

    private static void tap(@NonNull Instrumentation instrumentation, float x, float y) {
        long down = SystemClock.uptimeMillis();
        MotionEvent press = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0);
        press.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        instrumentation.sendPointerSync(press);
        press.recycle();
        MotionEvent release = MotionEvent.obtain(down, down + 60, MotionEvent.ACTION_UP, x, y, 0);
        release.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        instrumentation.sendPointerSync(release);
        release.recycle();
        SystemClock.sleep(500);
    }

    private static void screenshot(@NonNull Instrumentation instrumentation,
            @NonNull String name) throws IOException {
        Bitmap screen = instrumentation.getUiAutomation().takeScreenshot();
        assertNotNull(screen);
        proof(name, screen);
    }

    private static void proof(@NonNull String name, @NonNull Bitmap bitmap) throws IOException {
        Context context = ApplicationProvider.getApplicationContext();
        File root = context.getExternalFilesDir(null);
        File folder = new File(root == null ? context.getFilesDir() : root, "editor-proof");
        assertTrue(folder.isDirectory() || folder.mkdirs());
        try (OutputStream out = new FileOutputStream(new File(folder, name + ".png"))) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }
}
