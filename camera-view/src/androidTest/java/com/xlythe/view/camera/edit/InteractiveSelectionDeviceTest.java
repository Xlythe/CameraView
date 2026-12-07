package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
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
 * MediaPipe's real interactive segmenter picks out whatever is tapped in a real picture: a cup on
 * a desk, which no person segmenter would find, and the riders in MediaPipe's own sample of
 * people on a horse. Each test first checks that MediaPipe is the one selecting, rather than the
 * fallback to ML Kit's selfie segmenter.
 *
 * <p>Neither the model nor the pictures are in the repository. Push Google's
 * {@code interactive_segmentation.task}, the emulator's own camera picture
 * ({@code emulator/resources/default.jpg} in the SDK) as {@code selection-scene.jpg}, and
 * {@code segmentation_input_rotation0.jpg} to this test app's external files directory; a test
 * whose picture is missing is skipped. Each mask and cutout is kept in the external pictures
 * directory. Google's single model {@code magic_touch.tflite}, pushed beside them, is checked to
 * be turned down.</p>
 *
 * <p>The tests run against the tasks-vision the range resolves to, the newest;
 * {@code -Pcameraview.tasksVision=1.2.3} runs them against the floor.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class InteractiveSelectionDeviceTest {
    /** The log tag, for what this measures. */
    private static final String TAG = "InteractiveSelection";

    @Before
    public void assumeTheModel() {
        Assume.assumeTrue("MediaPipe needs API 24", ObjectSelector.isInteractiveAvailable());
        Assume.assumeTrue("push the model to " + file("."),
                file("interactive_segmentation.task").isFile());
    }

    /** A tap on the cup takes the cup, and leaves the laptop and the desk around it. */
    @Test
    public void aTapOnACupSelectsTheCup() throws IOException {
        Assume.assumeTrue(file("selection-scene.jpg").isFile());
        Bitmap picture = BitmapFactory.decodeFile(file("selection-scene.jpg").getPath());
        Selection cup = select(picture, 478, 838, "cup");

        assertNotNull("the tap selected nothing", cup);
        assertTrue(cup.isFound());
        assertTrue("the cup is taken", cup.alphaAt(490, 830) > 128);
        assertTrue("the laptop is not", cup.alphaAt(400, 700) < 128);
        assertTrue("nor the desk in front", cup.alphaAt(500, 930) < 128);
    }

    /** A tap on the rider at the front takes her, and leaves the trees above. */
    @Test
    public void aTapOnAPersonSelectsThem() throws IOException {
        Assume.assumeTrue(file("segmentation_input_rotation0.jpg").isFile());
        Bitmap picture = BitmapFactory.decodeFile(
                file("segmentation_input_rotation0.jpg").getPath());
        int w = picture.getWidth();
        int h = picture.getHeight();
        Selection person = select(picture, w * 0.5f, h * 0.88f, "person");

        assertNotNull("the tap selected nothing", person);
        assertTrue(person.isFound());
        assertTrue("her shirt is taken", person.alphaAt((int) (w * 0.5f), (int) (h * 0.88f))
                > 128);
        assertTrue("the trees are not", person.alphaAt((int) (w * 0.85f), (int) (h * 0.08f))
                < 128);
    }

    /**
     * A single model such as {@code magic_touch.tflite}, which MediaPipe's segmenter refuses and
     * its legacy one segments nothing with, leaves people selected.
     */
    @Test
    public void aSingleModelLeavesPeopleSelected() {
        File single = file("magic_touch.tflite");
        Assume.assumeTrue("push magic_touch.tflite to " + file("."), single.isFile());
        ObjectSelector selector = new ObjectSelector(ApplicationProvider.getApplicationContext(),
                Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888), single);
        try {
            assertFalse("the selfie segmenter is selecting", selector.isInteractive());
        } finally {
            selector.close();
        }
    }

    private static Selection select(@NonNull Bitmap picture, float x, float y,
            @NonNull String name) {
        ObjectSelector selector = new ObjectSelector(ApplicationProvider.getApplicationContext(),
                picture, file("interactive_segmentation.task"));
        try {
            assertTrue("MediaPipe's interactive segmenter is selecting, not the selfie fallback",
                    selector.isInteractive());
            long start = SystemClock.elapsedRealtime();
            Selection selection = selector.selectAt(x, y);
            long took = SystemClock.elapsedRealtime() - start;
            if (selection == null) {
                Log.i(TAG, name + ": interactive tap took " + took + " ms, nothing");
                return null;
            }
            int taken = 0;
            int width = picture.getWidth();
            int height = picture.getHeight();
            for (int py = 0; py < height; py++) {
                for (int px = 0; px < width; px++) {
                    if (selection.alphaAt(px, py) > 128) {
                        taken++;
                    }
                }
            }
            Log.i(TAG, name + ": interactive tap took " + took + " ms, bounds "
                    + selection.getBounds() + ", " + (100f * taken / (width * height))
                    + "% of the picture");
            save(selection.getCutout(), "interactive-" + name + "-cutout.png");
            save(visible(selection.getMask()), "interactive-" + name + "-mask.png");
            return selection;
        } finally {
            selector.close();
        }
    }

    /** An alpha-only mask drawn white on black, so it can be looked at. */
    @NonNull
    private static Bitmap visible(@NonNull Bitmap mask) {
        Bitmap shown = Bitmap.createBitmap(mask.getWidth(), mask.getHeight(),
                Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(shown);
        canvas.drawColor(Color.BLACK);
        Paint paint = new Paint();
        paint.setColor(Color.WHITE);
        canvas.drawBitmap(mask, 0, 0, paint);
        return shown;
    }

    @NonNull
    private static File file(@NonNull String name) {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(null);
        return new File(directory == null ? context.getFilesDir() : directory, name);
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
