package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Environment;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * MediaPipe's real interactive segmenter picks out an object that is not a person: a tap on one
 * of two shapes on a patterned table takes that shape, and a loop around the other takes it.
 *
 * <p>The model is not in the repository. Push Google's {@code magic_touch.tflite} to this test
 * app's external files directory first; without it the test is skipped.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class InteractiveSelectionDeviceTest {
    /** The log tag, for what this measures. */
    private static final String TAG = "InteractiveSelection";
    /** The picture's size. */
    private static final int WIDTH = 800;
    private static final int HEIGHT = 600;

    @Before
    public void assumeTheModel() {
        Assume.assumeTrue("MediaPipe needs API 24", ObjectSelector.isInteractiveAvailable());
        Assume.assumeTrue("push magic_touch.tflite to " + model(), model().isFile());
    }

    @Test
    public void aTapAndALoopEachTakeTheirOwnObject() throws IOException {
        Bitmap picture = picture();
        ObjectSelector selector = new ObjectSelector(ApplicationProvider.getApplicationContext(),
                picture, model());
        try {
            long start = SystemClock.elapsedRealtime();
            Selection mug = selector.selectAt(200, 300);
            long tapMillis = SystemClock.elapsedRealtime() - start;
            start = SystemClock.elapsedRealtime();
            Selection box = selector.selectWithin(new float[] {480, 150, 720, 150, 720, 450,
                    480, 450});
            long loopMillis = SystemClock.elapsedRealtime() - start;
            save(picture, "interactive-picture.png");
            if (mug != null) save(mug.getCutout(), "interactive-tap-cutout.png");
            if (box != null) save(box.getCutout(), "interactive-loop-cutout.png");
            Log.i(TAG, "tap took " + tapMillis + " ms, " + describe(mug) + "; loop took "
                    + loopMillis + " ms, " + describe(box));

            assertNotNull("the tap selected nothing", mug);
            assertTrue("found by the model, not cut out by hand", mug.isFound());
            assertTrue("the disc's middle is taken", mug.alphaAt(200, 300) > 200);
            assertTrue("its edge is taken", mug.alphaAt(200, 230) > 128);
            assertEquals("the box is not", 0, mug.alphaAt(600, 300), 64);
            assertEquals("nor the table far away", 0, mug.alphaAt(60, 40), 64);

            assertNotNull("the loop selected nothing", box);
            assertTrue(box.alphaAt(600, 300) > 200);
            assertEquals("the disc is not in the loop", 0, box.alphaAt(200, 300), 64);
        } finally {
            selector.close();
        }
    }

    @Test
    public void aTapOnTheTableNeverThrows() {
        ObjectSelector selector = new ObjectSelector(ApplicationProvider.getApplicationContext(),
                picture(), model());
        try {
            // Taps off the picture's objects still ask the model; whatever it finds is returned
            // or nothing is, and the selector never throws.
            Selection corner = selector.selectAt(5, 5);
            Log.i(TAG, "a tap on the table: " + describe(corner));
        } finally {
            selector.close();
        }
    }

    @NonNull
    private static String describe(Selection selection) {
        return selection == null ? "nothing" : "bounds " + selection.getBounds() + ", found "
                + selection.isFound();
    }

    /** A red disc and a blue box on a checked table cloth. */
    @NonNull
    private static Bitmap picture() {
        Bitmap picture = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(picture);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        for (int y = 0; y < HEIGHT; y += 40) {
            for (int x = 0; x < WIDTH; x += 40) {
                paint.setColor(((x + y) / 40) % 2 == 0 ? Color.rgb(235, 225, 200)
                        : Color.rgb(200, 190, 165));
                canvas.drawRect(x, y, x + 40, y + 40, paint);
            }
        }
        paint.setColor(Color.rgb(200, 30, 30));
        canvas.drawCircle(200, 300, 100, paint);
        paint.setColor(Color.rgb(30, 60, 200));
        canvas.drawRect(520, 200, 680, 400, paint);
        return picture;
    }

    @NonNull
    private static File model() {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(null);
        return new File(directory == null ? context.getFilesDir() : directory,
                "magic_touch.tflite");
    }

    /** Keeps a bitmap for the proof to pull off the device. */
    private static void save(@NonNull Bitmap bitmap, @NonNull String name) {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES);
        if (directory == null) {
            return;
        }
        try (FileOutputStream out = new FileOutputStream(new File(directory, name))) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (IOException e) {
            Log.w(TAG, "Unable to keep " + name, e);
        }
    }
}
