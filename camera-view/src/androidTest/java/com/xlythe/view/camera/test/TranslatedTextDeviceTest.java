package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.app.UiAutomation;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.TextRecognizer;
import com.xlythe.view.camera.text.TextSelectionView;
import com.xlythe.view.camera.text.TranslatedText;
import com.xlythe.view.camera.viewer.MediaView;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Translated text drawn back into a picture, and text selected in a picture, on a device, with
 * ML Kit's bundled Latin model reading for real.
 */
@RunWith(AndroidJUnit4.class)
public final class TranslatedTextDeviceTest {
    /** How long ML Kit is given to read a picture, its first run included. */
    private static final long RECOGNITION_SECONDS = 30;
    /** The sign's panel. */
    private static final int BLUE = Color.rgb(20, 70, 160);

    /**
     * A sign in white on blue, given new words and drawn, reads back as the new words where the
     * old ones were, still white on blue.
     */
    @Test
    public void aTranslatedSignReadsBackInPlace() throws Exception {
        Bitmap sign = sign();
        RecognizedText text = recognize(sign);
        RecognizedText.Block exit = block(text, "EXIT");
        assertNotNull("the sign should read: " + text.getText(), exit);
        TranslatedText translated = new TranslatedText.Builder(text, sign)
                .setText(exit, "SALIDA")
                .build();

        Bitmap drawn = sign.copy(Bitmap.Config.ARGB_8888, true);
        translated.draw(new Canvas(drawn));
        RecognizedText again = recognize(drawn);

        String read = again.getText().toUpperCase(Locale.US);
        assertTrue("the new words should read: " + read, read.contains("SALIDA"));
        assertFalse("the old words should be gone: " + read, read.contains("EXIT"));
        RecognizedText.Block salida = block(again, "SALIDA");
        RectF was = exit.getBoundingBox();
        RectF now = salida.getBoundingBox();
        assertTrue("where the old words were: " + was + " now " + now,
                was.contains(now.centerX(), now.centerY()));
        int[] ink = inkAndPaper(drawn, now);
        assertTrue("on the sign's blue", near(ink[1], BLUE));
        assertTrue("in white", near(ink[0], Color.WHITE));
    }

    /**
     * A long press on a word in a picture in MediaView selects it, where the picture is drawn
     * on the screen.
     */
    @Test
    public void aLongPressSelectsAWordInMediaView() throws Exception {
        Bitmap sign = sign();
        RecognizedText text = recognize(sign);
        File file = new File(ApplicationProvider.getApplicationContext().getCacheDir(),
                "sign.jpg");
        try (FileOutputStream out = new FileOutputStream(file)) {
            sign.compress(Bitmap.CompressFormat.JPEG, 95, out);
        }
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            AtomicReference<MediaView> media = new AtomicReference<>();
            scenario.onActivity(activity -> {
                MediaView view = new MediaView(activity);
                activity.setContentView(view, new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                view.setFile(file);
                view.setRecognizedText(text);
                media.set(view);
            });
            TextSelectionView selection = awaitSelection(scenario, media.get());
            assertNotNull("the selection should be laid over the picture", selection);

            // The block's node is where the picture draws it, as a screen reader finds it.
            AccessibilityNodeInfo node = awaitNode("EXIT");
            assertNotNull("the word should be on the screen", node);
            Rect word = new Rect();
            node.getBoundsInScreen(word);
            longPress(word.centerX(), word.centerY());
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            AtomicReference<String> selected = new AtomicReference<>();
            scenario.onActivity(activity -> selected.set(selection.getSelectedText()));
            assertEquals("EXIT", selected.get().trim().toUpperCase(Locale.US));
        }
    }

    /** Waits for MediaView to lay its selection over the picture, once the picture has drawn. */
    @Nullable
    private static TextSelectionView awaitSelection(
            @NonNull ActivityScenario<CameraTestActivity> scenario, @NonNull MediaView media) {
        long deadline = SystemClock.uptimeMillis() + 10_000;
        AtomicReference<TextSelectionView> found = new AtomicReference<>();
        while (found.get() == null && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity(activity -> {
                for (int i = 0; i < media.getChildCount(); i++) {
                    if (media.getChildAt(i) instanceof TextSelectionView
                            && media.getChildAt(i).isShown()
                            && ((TextSelectionView) media.getChildAt(i)).getText() != null) {
                        found.set((TextSelectionView) media.getChildAt(i));
                    }
                }
            });
            SystemClock.sleep(100);
        }
        return found.get();
    }

    /** Waits for a node in the active window showing the text. */
    @Nullable
    private static AccessibilityNodeInfo awaitNode(@NonNull String text) {
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        long deadline = SystemClock.uptimeMillis() + 5000;
        while (SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo found = find(automation.getRootInActiveWindow(), text);
            if (found != null) {
                return found;
            }
            SystemClock.sleep(200);
        }
        return null;
    }

    /** The node under root whose text is the given text, ignoring case. */
    @Nullable
    private static AccessibilityNodeInfo find(@Nullable AccessibilityNodeInfo root,
            @NonNull String text) {
        if (root == null) {
            return null;
        }
        if (root.getText() != null && root.getText().toString().trim().equalsIgnoreCase(text)) {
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

    /** The block whose text holds the word, ignoring case, or null. */
    @Nullable
    private static RecognizedText.Block block(@NonNull RecognizedText text, @NonNull String word) {
        for (RecognizedText.Block block : text.getBlocks()) {
            if (block.getText().toUpperCase(Locale.US).contains(word)) {
                return block;
            }
        }
        return null;
    }

    /**
     * The lightest and darkest colours inside a box, as ink and paper on a sign whose letters
     * are lighter than it.
     */
    @NonNull
    private static int[] inkAndPaper(@NonNull Bitmap picture, @NonNull RectF box) {
        int lightest = Color.BLACK;
        int darkest = Color.WHITE;
        for (int y = (int) box.top; y < (int) box.bottom; y += 2) {
            for (int x = (int) box.left; x < (int) box.right; x += 2) {
                int pixel = picture.getPixel(x, y);
                if (luma(pixel) > luma(lightest)) {
                    lightest = pixel;
                }
                if (luma(pixel) < luma(darkest)) {
                    darkest = pixel;
                }
            }
        }
        return new int[] {lightest, darkest};
    }

    private static float luma(int color) {
        return 0.299f * Color.red(color) + 0.587f * Color.green(color)
                + 0.114f * Color.blue(color);
    }

    /** Whether two colours are within 40 levels in every channel. */
    private static boolean near(int a, int b) {
        return Math.abs(Color.red(a) - Color.red(b)) <= 40
                && Math.abs(Color.green(a) - Color.green(b)) <= 40
                && Math.abs(Color.blue(a) - Color.blue(b)) <= 40;
    }

    private static void longPress(float x, float y) {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        long down = SystemClock.uptimeMillis();
        instrumentation.sendPointerSync(
                MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0));
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout() * 2L);
        instrumentation.sendPointerSync(MotionEvent.obtain(down, SystemClock.uptimeMillis(),
                MotionEvent.ACTION_UP, x, y, 0));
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

    /** A station sign: EXIT in white on a blue panel, on a light grey wall. */
    @NonNull
    private static Bitmap sign() {
        Bitmap sign = Bitmap.createBitmap(1000, 700, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(sign);
        canvas.drawColor(Color.rgb(235, 235, 235));
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(BLUE);
        canvas.drawRect(100, 120, 900, 520, paint);
        paint.setColor(Color.WHITE);
        paint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        paint.setTextSize(160);
        paint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText("EXIT", 500, 380, paint);
        return sign;
    }
}
