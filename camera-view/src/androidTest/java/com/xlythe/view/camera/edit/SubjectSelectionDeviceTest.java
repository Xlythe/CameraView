package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;

/**
 * ML Kit's real subject segmentation on rendered still lifes whose subjects' outlines are known:
 * a mug, two balls that touch, a book and a ball. Every subject is selected at once, and a tap
 * on each picks that subject alone; each is scored as intersection over union against its true
 * outline, and logged.
 *
 * <p>The pictures aren't in the repository. Push {@code subject-N.png}, with
 * {@code subject-N-mask.png} for every subject and {@code subject-N-object-K.png} for each one,
 * to this test app's external files directory; without them the test is skipped. Google Play
 * services downloads the model on first use, which this waits for.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class SubjectSelectionDeviceTest {
    /** The log tag, for what this measures. */
    private static final String TAG = "SubjectSelection";

    /** How long Play services has to download the model. */
    private static final long MODEL_WAIT_MILLIS = 180_000;

    @Before
    public void assumeThePictures() {
        Assume.assumeTrue("subject segmentation needs API 24",
                ObjectSelector.isSubjectSegmentationAvailable());
        Assume.assumeTrue("push subject-1.png to " + file("."), file("subject-1.png").isFile());
    }

    @Test
    public void subjectsAreFoundAndEachTapPicksOne() throws Exception {
        MlKitSubjectSource subjects = new MlKitSubjectSource();
        try {
            waitForTheModel(subjects, picture("subject-1.png"));
            for (int scene = 1; file("subject-" + scene + ".png").isFile(); scene++) {
                Bitmap picture = picture("subject-" + scene + ".png");
                boolean[] truth = mask(picture("subject-" + scene + "-mask.png"));
                ObjectSelector selector = new ObjectSelector(picture, subjects);
                long start = SystemClock.elapsedRealtime();
                Selection all = selector.selectSubjects();
                long took = SystemClock.elapsedRealtime() - start;
                assertNotNull("scene " + scene + ": no subjects found", all);
                keep(all.getMask(), "subject-" + scene + "-found.png");
                float allIou = iou(all, truth, picture.getWidth());
                Log.i(TAG, String.format(Locale.US, "scene %d: every subject IoU %.3f (%d ms)",
                        scene, allIou, took));
                for (int k = 1; file(name(scene, k)).isFile(); k++) {
                    boolean[] object = mask(picture(name(scene, k)));
                    float[] middle = centroid(object, picture.getWidth());
                    Selection tapped = selector.selectAt(middle[0], middle[1]);
                    float tapIou = tapped == null ? 0f : iou(tapped, object, picture.getWidth());
                    if (tapped != null) {
                        keep(tapped.getMask(), "subject-" + scene + "-tap-" + k + ".png");
                    }
                    Log.i(TAG, String.format(Locale.US,
                            "scene %d: a tap on subject %d at %.0f,%.0f IoU %.3f", scene, k,
                            middle[0], middle[1], tapIou));
                }
            }
        } finally {
            subjects.close();
        }
    }

    /** Asks until Play services has the model, or gives up. */
    private static void waitForTheModel(@NonNull MlKitSubjectSource subjects,
            @NonNull Bitmap picture) throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + MODEL_WAIT_MILLIS;
        while (true) {
            try {
                subjects.segment(picture);
                return;
            } catch (IOException error) {
                Log.i(TAG, "Waiting for the subject segmentation model: " + error.getCause());
                assertTrue("the model never arrived", SystemClock.elapsedRealtime() < deadline);
                Thread.sleep(5000);
            }
        }
    }

    private static String name(int scene, int object) {
        return "subject-" + scene + "-object-" + object + ".png";
    }

    /** How much of the selection and the truth overlap, over how much either covers. */
    private static float iou(@NonNull Selection selection, @NonNull boolean[] truth, int width) {
        int both = 0;
        int either = 0;
        for (int i = 0; i < truth.length; i++) {
            boolean selected = selection.alphaAt(i % width, i / width) >= 128;
            if (selected && truth[i]) {
                both++;
            }
            if (selected || truth[i]) {
                either++;
            }
        }
        return either == 0 ? 0f : both / (float) either;
    }

    private static float[] centroid(@NonNull boolean[] mask, int width) {
        double x = 0;
        double y = 0;
        int count = 0;
        for (int i = 0; i < mask.length; i++) {
            if (mask[i]) {
                x += i % width;
                y += i / width;
                count++;
            }
        }
        return new float[] {(float) (x / count), (float) (y / count)};
    }

    private static boolean[] mask(@NonNull Bitmap bitmap) {
        int[] pixels = new int[bitmap.getWidth() * bitmap.getHeight()];
        bitmap.getPixels(pixels, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(),
                bitmap.getHeight());
        boolean[] mask = new boolean[pixels.length];
        for (int i = 0; i < pixels.length; i++) {
            mask[i] = (pixels[i] & 0xFF) >= 128;
        }
        return mask;
    }

    @NonNull
    private static Bitmap picture(@NonNull String name) {
        Bitmap bitmap = BitmapFactory.decodeFile(file(name).getPath());
        assertNotNull("couldn't read " + name, bitmap);
        return bitmap;
    }

    private static File file(@NonNull String name) {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(null);
        return new File(directory == null ? context.getFilesDir() : directory, name);
    }

    /** Keeps a mask for the proof to pull off the device. */
    private static void keep(@Nullable Bitmap bitmap, @NonNull String name) {
        if (bitmap == null) {
            return;
        }
        File out = file("subject-out/" + name);
        out.getParentFile().mkdirs();
        try (OutputStream stream = new FileOutputStream(out)) {
            Bitmap copy = bitmap.copy(Bitmap.Config.ARGB_8888, false);
            copy.compress(Bitmap.CompressFormat.PNG, 100, stream);
        } catch (IOException error) {
            Log.w(TAG, "Couldn't keep " + name, error);
        }
    }
}
