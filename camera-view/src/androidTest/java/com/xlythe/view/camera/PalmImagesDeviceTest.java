package com.xlythe.view.camera;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;

/**
 * MediaPipe's real gesture model, as the palm detector drives it, sees an open palm in a photo of
 * open hands and none in a portrait or a photo of people on a horse.
 *
 * <p>Neither the model nor the photos are in the repository. Push Google's
 * {@code gesture_recognizer.task} and MediaPipe's sample photos {@code right_hands.jpg},
 * {@code portrait.jpg} and {@code segmentation_input_rotation0.jpg} to this test app's external
 * files directory first; without them the test is skipped.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class PalmImagesDeviceTest {
    /** The log tag, for what this finds. */
    private static final String TAG = "PalmImages";
    /** How many times each photo is shown, as frames of a still scene. */
    private static final int FRAMES = 10;

    @Before
    public void assumeTheModelAndPhotos() {
        Assume.assumeTrue("MediaPipe needs API 24", PalmDetector.isAvailable());
        for (String name : new String[] {"gesture_recognizer.task", "right_hands.jpg",
                "portrait.jpg", "segmentation_input_rotation0.jpg"}) {
            Assume.assumeTrue("push " + name + " to " + file(name), file(name).isFile());
        }
    }

    @Test
    public void openHandsAreAnOpenPalm() throws IOException {
        assertTrue(palms("right_hands.jpg") > 0);
    }

    @Test
    public void aFaceIsNot() throws IOException {
        assertFalse(palms("portrait.jpg") > 0);
    }

    @Test
    public void peopleOnAHorseAreNot() throws IOException {
        assertFalse(palms("segmentation_input_rotation0.jpg") > 0);
    }

    /** How many of {@link #FRAMES} showings of a photo the model sees an open palm in. */
    private static int palms(@NonNull String photo) throws IOException {
        Context context = ApplicationProvider.getApplicationContext();
        Bitmap picture = BitmapFactory.decodeFile(file(photo).getPath());
        MediaPipeGestures gestures = MediaPipeGestures.create(context, MediaPipeModels.direct(
                MediaPipeModels.read(context, file("gesture_recognizer.task"), "unused")));
        int palms = 0;
        try {
            for (int i = 0; i < FRAMES; i++) {
                if (gestures.hasOpenPalm(picture, (i + 1) * 33L)) {
                    palms++;
                }
            }
        } finally {
            gestures.close();
        }
        Log.i(TAG, photo + ": open palm in " + palms + " of " + FRAMES + " frames");
        return palms;
    }

    @NonNull
    private static File file(@NonNull String name) {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(null);
        return new File(directory == null ? context.getFilesDir() : directory, name);
    }
}
