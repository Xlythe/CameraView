package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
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
 * MediaPipe's real interactive segmenter picks out what is tapped in a real photo: the hand
 * under a tap on MediaPipe's own sample of two hands, and the rider under a tap on its sample of
 * people on a horse, and not the rest of either picture.
 *
 * <p>Neither the model nor the photos are in the repository. Push Google's
 * {@code interactive_segmentation.task}, {@code right_hands.jpg} and
 * {@code segmentation_input_rotation0.jpg} to this test app's external files directory first;
 * without them the test is skipped.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class InteractiveSelectionDeviceTest {
    /** The log tag, for what this measures. */
    private static final String TAG = "InteractiveSelection";

    @Before
    public void assumeTheModelAndPhotos() {
        Assume.assumeTrue("MediaPipe needs API 24", ObjectSelector.isInteractiveAvailable());
        Assume.assumeTrue("push the model and photos to " + file("."),
                file("interactive_segmentation.task").isFile()
                        && file("right_hands.jpg").isFile()
                        && file("segmentation_input_rotation0.jpg").isFile());
    }

    /** A tap on the right hand takes it, and leaves the other hand and the white wall. */
    @Test
    public void aTapOnAHandSelectsThatHand() throws IOException {
        Bitmap picture = BitmapFactory.decodeFile(file("right_hands.jpg").getPath());
        int w = picture.getWidth();
        int h = picture.getHeight();
        Selection hand = select(picture, w * 0.78f, h * 0.65f, "hand");

        assertNotNull("the tap selected nothing", hand);
        assertTrue("found by the model", hand.isFound());
        assertTrue("the back of the hand is taken", hand.alphaAt((int) (w * 0.78f),
                (int) (h * 0.65f)) > 128);
        assertTrue("the other hand is not", hand.alphaAt((int) (w * 0.22f), (int) (h * 0.45f))
                < 128);
        assertTrue("nor the wall between them", hand.alphaAt((int) (w * 0.5f), (int) (h * 0.1f))
                < 128);
        assertTrue("its bounds stay on the right: " + hand.getBounds(),
                hand.getBounds().left > w * 0.4f);
    }

    /** A tap on the rider at the front takes her, and leaves the trees above. */
    @Test
    public void aTapOnAPersonSelectsThem() throws IOException {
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

    @NonNull
    private static Selection select(@NonNull Bitmap picture, float x, float y,
            @NonNull String name) throws IOException {
        ObjectSelector selector = new ObjectSelector(ApplicationProvider.getApplicationContext(),
                picture, file("interactive_segmentation.task"));
        try {
            long start = SystemClock.elapsedRealtime();
            Selection selection = selector.selectAt(x, y);
            Log.i(TAG, name + ": tap took " + (SystemClock.elapsedRealtime() - start) + " ms, "
                    + (selection == null ? "nothing" : "bounds " + selection.getBounds()));
            if (selection != null) {
                save(selection.getCutout(), "interactive-" + name + "-cutout.png");
            }
            return selection;
        } finally {
            selector.close();
        }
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
