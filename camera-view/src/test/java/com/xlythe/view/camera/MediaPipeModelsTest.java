package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * MediaPipe is looked for by name, so an app without it is told so rather than crashing, and a
 * model is read whole from a file or the app's assets into the direct buffer MediaPipe takes.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class MediaPipeModelsTest {
    @Test
    public void aTaskTheAppIncludesIsAvailable() {
        assertTrue(MediaPipeModels.isAvailable(
                "com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker"));
    }

    @Test
    public void aTaskTheAppLeavesOutIsNot() {
        assertFalse(MediaPipeModels.isAvailable("com.google.mediapipe.tasks.vision.NotATask"));
    }

    @Test
    public void lookingDoesNotLoadMediaPipesNativeLibrary() {
        // Initialising the class would load a library this machine does not have, and throw.
        assertTrue(MediaPipeModels.isAvailable(
                "com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer"));
        assertTrue(MediaPipeModels.isAvailable(
                "com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer"));
    }

    @Test
    public void aFileIsReadWhole() throws IOException {
        Context context = RuntimeEnvironment.getApplication();
        byte[] model = new byte[200_000];
        for (int i = 0; i < model.length; i++) {
            model[i] = (byte) (i * 31);
        }
        File file = new File(context.getCacheDir(), "model.task");
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(model);
        }

        assertArrayEquals(model, MediaPipeModels.read(context, file, "ignored.task"));
    }

    @Test
    public void aMissingModelIsAnError() {
        Context context = RuntimeEnvironment.getApplication();

        assertThrows(IOException.class,
                () -> MediaPipeModels.read(context, null, "no_such_model.task"));
        assertThrows(IOException.class, () -> MediaPipeModels.read(context,
                new File(context.getCacheDir(), "no_such_model.task"), "ignored.task"));
    }

    @Test
    public void aModelIsHandedOverInADirectBufferFromItsStart() {
        byte[] model = {1, 2, 3, 4, 5};

        ByteBuffer buffer = MediaPipeModels.direct(model);

        assertTrue(buffer.isDirect());
        assertEquals(0, buffer.position());
        byte[] read = new byte[buffer.remaining()];
        buffer.get(read);
        assertArrayEquals(model, read);
    }
}
