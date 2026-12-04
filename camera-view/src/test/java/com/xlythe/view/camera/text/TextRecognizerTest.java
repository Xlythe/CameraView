package com.xlythe.view.camera.text;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.os.Looper;

import androidx.annotation.NonNull;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Which scripts an app can read, reading a picture, and where text the camera reads lands on the
 * preview.
 *
 * <p>The tests include only the Latin model, as an app that reads English would. ML Kit itself
 * is not initialised off a device, which is the case of a device without the model.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class TextRecognizerTest {
    private static final float TOLERANCE = 1e-3f;

    @Before
    public void setUp() {
        TextRecognizer.setEngineForTesting(null);
    }

    @After
    public void tearDown() {
        TextRecognizer.setEngineForTesting(null);
    }

    @Test
    public void onlyTheScriptsTheAppIncludesAreAvailable() {
        assertTrue(TextRecognizer.isAvailable(TextRecognizer.SCRIPT_LATIN));
        assertFalse(TextRecognizer.isAvailable(TextRecognizer.SCRIPT_CHINESE));
        assertFalse(TextRecognizer.isAvailable(TextRecognizer.SCRIPT_DEVANAGARI));
        assertFalse(TextRecognizer.isAvailable(TextRecognizer.SCRIPT_JAPANESE));
        assertFalse(TextRecognizer.isAvailable(TextRecognizer.SCRIPT_KOREAN));
        assertFalse("not a script", TextRecognizer.isAvailable(5));
        assertFalse(TextRecognizer.isAvailable(-1));
    }


    /** A script the app left out fails on the main thread rather than throwing. */
    @Test
    public void aScriptTheAppLeftOutFails() {
        Answer answer = recognize(TextRecognizer.SCRIPT_KOREAN);
        assertTrue("told it failed", answer.failed);
        assertSame(Looper.getMainLooper(), answer.looper);
    }

    /** Where ML Kit cannot build its model, as off a device, the caller is told it failed. */
    @Test
    public void aModelThatCannotBeBuiltFails() {
        Answer answer = recognize(TextRecognizer.SCRIPT_LATIN);
        assertTrue(answer.failed);
    }

    @Test
    public void whatTheEngineReadsIsHandedOn() {
        RecognizedText sample = TextSelectionTest.sample();
        AtomicReference<Integer> script = new AtomicReference<>();
        TextRecognizer.setEngineForTesting((picture, asked, callback) -> {
            script.set(asked);
            callback.onTextRecognized(sample);
        });

        Answer answer = recognize(TextRecognizer.SCRIPT_JAPANESE);

        assertEquals(Integer.valueOf(TextRecognizer.SCRIPT_JAPANESE), script.get());
        assertSame(sample, answer.text);
    }

    /** Portrait on a portrait phone: scaled to cover the view, and nothing turned. */
    @Test
    public void anUprightFrameIsScaledToCoverTheView() {
        Matrix toView = TextRecognizer.uprightToView(480, 640, 0, false, 1080, 1920);
        float[] corners = {0, 0, 480, 640};
        toView.mapPoints(corners);
        // 1920 / 640 = 3 covers the height; 480 * 3 = 1440 is 180 too wide either side.
        assertArrayEquals(new float[] {-180, 0, 1260, 1920}, corners, TOLERANCE);
    }

    /** A front camera's preview is mirrored, so what was read on the left lands on the right. */
    @Test
    public void aMirroredPreviewMirrorsTheText() {
        Matrix toView = TextRecognizer.uprightToView(1080, 1920, 0, true, 1080, 1920);
        float[] point = {100, 50};
        toView.mapPoints(point);
        assertArrayEquals(new float[] {980, 50}, point, TOLERANCE);
    }

    /**
     * A phone turned to landscape: the frame was stood up for the phone held upright, so it is
     * turned back a quarter for the display.
     */
    @Test
    public void aFrameStoodUpForTheNaturalOrientationIsTurnedForTheDisplay() {
        Matrix toView = TextRecognizer.uprightToView(1080, 1920, 90, false, 1920, 1080);
        float[] topLeft = {0, 0};
        toView.mapPoints(topLeft);
        // Turned back a quarter, the frame's top left is the view's bottom left.
        assertArrayEquals(new float[] {0, 1080}, topLeft, TOLERANCE);
    }

    private static Answer recognize(int script) {
        Answer answer = new Answer();
        TextRecognizer.recognize(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888), script,
                answer);
        ShadowLooper.idleMainLooper();
        return answer;
    }

    /** What a recognition said, and on which thread. */
    private static final class Answer implements TextRecognizer.Callback {
        /** The text read, or null. */
        RecognizedText text;
        /** Whether it failed. */
        boolean failed;
        /** The looper it answered on. */
        Looper looper;

        @Override
        public void onTextRecognized(@NonNull RecognizedText text) {
            this.text = text;
            looper = Looper.myLooper();
        }

        @Override
        public void onFailure() {
            failed = true;
            looper = Looper.myLooper();
        }
    }
}
