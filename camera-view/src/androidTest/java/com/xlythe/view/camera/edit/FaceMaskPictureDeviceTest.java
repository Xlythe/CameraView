package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Environment;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.xlythe.view.camera.FaceTracker;
import com.xlythe.view.camera.gl.FaceMask;
import com.xlythe.view.camera.gl.TrackedFaces;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * MediaPipe's real face landmarker finds the face in a real portrait, and PictureEditor paints
 * the mask onto it: on the face, and nowhere else.
 *
 * <p>Neither the model nor the photo is in the repository. Push Google's
 * {@code face_landmarker.task} and MediaPipe's sample {@code portrait.jpg} to this test app's
 * external files directory first; without them the test is skipped.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class FaceMaskPictureDeviceTest {
    /** The log tag, for what this finds. */
    private static final String TAG = "FaceMaskPicture";
    /** The mask's colour, opaque green, which the portrait has none of. */
    private static final int GREEN = 0xFF00FF00;
    /** How far a channel may stray from green, for JPEG. */
    private static final int TOLERANCE = 60;
    /** The landmark at the tip of the nose, in MediaPipe's numbering. */
    private static final int NOSE_TIP = 1;
    /** The landmark at the top of the forehead. */
    private static final int FOREHEAD = 10;

    @Before
    public void assumeTheModelAndPhoto() {
        Assume.assumeTrue("MediaPipe needs API 24", FaceTracker.isAvailable());
        Assume.assumeTrue("push face_landmarker.task and portrait.jpg to " + file("."),
                file("face_landmarker.task").isFile() && file("portrait.jpg").isFile());
    }

    @Test
    public void theFaceInAPortraitIsFoundAndMasked() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        Bitmap texture = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
        texture.eraseColor(GREEN);
        FaceMask mask = new FaceMask(texture);
        mask.setModel(file("face_landmarker.task"));

        Bitmap portrait = BitmapFactory.decodeFile(file("portrait.jpg").getPath());
        FaceTracker tracker = FaceTracker.create(context, mask, false /* video */, null);
        assertNotNull("MediaPipe would not build the landmarker", tracker);
        TrackedFaces faces;
        try {
            faces = tracker.findFaces(portrait);
        } finally {
            tracker.close();
        }
        assertEquals("the portrait's one face", 1, faces.getFaces().size());
        float[] face = faces.getFaces().get(0);
        int noseX = Math.round(face[NOSE_TIP * 3] * portrait.getWidth());
        int noseY = Math.round(face[NOSE_TIP * 3 + 1] * portrait.getHeight());
        int foreheadY = Math.round(face[FOREHEAD * 3 + 1] * portrait.getHeight());
        Log.i(TAG, "portrait " + portrait.getWidth() + "x" + portrait.getHeight()
                + ": nose tip at " + noseX + "," + noseY + ", forehead at y " + foreheadY);
        assertTrue("the forehead is above the nose", foreheadY < noseY);

        File output = new File(context.getCacheDir(), "masked-portrait.jpg");
        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean edited = new AtomicBoolean();
        PictureEditor editor = new PictureEditor(context, Uri.fromFile(file("portrait.jpg")),
                output, new PictureEdits.Builder().setFaceMask(mask).build());
        editor.setOnPictureEditedListener(new PictureEditor.OnPictureEditedListener() {
            @Override
            public void onPictureEdited(@NonNull File file) {
                edited.set(true);
                done.countDown();
            }

            @Override
            public void onFailure() {
                done.countDown();
            }
        });
        editor.start();
        assertTrue("the editor never reported", done.await(60, TimeUnit.SECONDS));
        assertTrue("the editor failed", edited.get());

        Bitmap masked = BitmapFactory.decodeFile(output.getPath());
        save(masked, "face-mask-portrait.png");
        assertEquals(portrait.getWidth(), masked.getWidth());
        int nose = masked.getPixel(noseX, noseY);
        assertTrue("the nose should be under the mask, was #" + Integer.toHexString(nose),
                isGreen(nose));
        int corner = masked.getPixel(masked.getWidth() / 20, masked.getHeight() / 20);
        assertTrue("the corner should be the photo, was #" + Integer.toHexString(corner),
                !isGreen(corner));
        int belowChin = masked.getPixel(noseX, Math.min(masked.getHeight() - 1,
                noseY + 2 * (noseY - foreheadY)));
        assertTrue("well below the chin should be the photo, was #"
                + Integer.toHexString(belowChin), !isGreen(belowChin));
    }

    private static boolean isGreen(int pixel) {
        return Math.abs(Color.red(pixel) - Color.red(GREEN)) <= TOLERANCE
                && Math.abs(Color.green(pixel) - Color.green(GREEN)) <= TOLERANCE
                && Math.abs(Color.blue(pixel) - Color.blue(GREEN)) <= TOLERANCE;
    }

    @NonNull
    private static File file(@NonNull String name) {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(null);
        return new File(directory == null ? context.getFilesDir() : directory, name);
    }

    /** Keeps a bitmap for the proof to pull off the device. */
    private static void save(@NonNull Bitmap bitmap, @NonNull String name) {
        File directory = ApplicationProvider.getApplicationContext()
                .getExternalFilesDir(Environment.DIRECTORY_PICTURES);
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
