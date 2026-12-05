package com.xlythe.view.camera.text;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.graphics.Matrix;
import android.graphics.RectF;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Collections;

/** Recognised text as the library hands it out: its text, its corners, and where they map. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class RecognizedTextTest {
    private static final float TOLERANCE = 1e-4f;

    @Test
    public void theTextIsEachBlockOnItsOwnLine() {
        RecognizedText text = TextSelectionTest.sample();
        assertEquals("Hello world\nsecond line\n東京タワー", text.getText());
        assertFalse(text.isEmpty());
        assertTrue(new RecognizedText(Collections.emptyList()).isEmpty());
        assertEquals("", new RecognizedText(Collections.emptyList()).getText());
    }

    @Test
    public void transformingMapsEveryCornerAndKeepsTheText() {
        RecognizedText text = TextSelectionTest.sample();
        Matrix doubled = new Matrix();
        doubled.setScale(2, 2);
        doubled.postTranslate(10, 0);

        RecognizedText mapped = text.transform(doubled);

        assertEquals(text.getText(), mapped.getText());
        RecognizedText.Word world = mapped.getBlocks().get(0).getLines().get(0).getWords().get(1);
        assertEquals("world", world.getText());
        assertArrayEquals(new float[] {130, 0, 230, 0, 230, 40, 130, 40},
                world.getCornerPoints(), TOLERANCE);
        assertEquals(new RectF(10, 0, 230, 100),
                mapped.getBlocks().get(0).getBoundingBox());
        assertEquals("the original is untouched", new RectF(60, 0, 110, 20),
                text.getBlocks().get(0).getLines().get(0).getWords().get(1).getBoundingBox());
        assertEquals("copying keeps what the line has between its words", "Hello world",
                mapped.getBlocks().get(0).getLines().get(0).textBetween(0, 1));
    }

    @Test
    public void aSlantedWordsBoxHoldsAllFourCorners() {
        RecognizedText.Word slanted = new RecognizedText.Word("tilt",
                new float[] {0, 10, 10, 0, 15, 5, 5, 15}, 0.5f, "en", 0, 4);
        assertEquals(new RectF(0, 0, 15, 15), slanted.getBoundingBox());
        assertEquals(0.5f, slanted.getConfidence(), TOLERANCE);
        assertEquals("en", slanted.getLanguage());
    }

    @Test
    public void theCornersHandedOutAreACopy() {
        RecognizedText.Word word = TextSelectionTest.word("a", 0, 0, 1, 1, 0, 1);
        word.getCornerPoints()[0] = 99;
        assertEquals(0, word.getCornerPoints()[0], TOLERANCE);
        assertThrows(IllegalArgumentException.class,
                () -> new RecognizedText.Word("a", new float[4], 1, null, 0, 1));
    }

    /** A word the line's text does not hold is joined with a space, rather than lost. */
    @Test
    public void aWordNotFoundInItsLineIsJoinedWithASpace() {
        RecognizedText.Line line = TextSelectionTest.line("ab", 0, 0,
                TextSelectionTest.word("x", 0, 0, 5, 5, -1, -1),
                TextSelectionTest.word("y", 5, 0, 10, 5, -1, -1));
        assertEquals("x y", line.textBetween(0, 1));
    }

    @Test
    public void equalTextIsEqual() {
        assertEquals(TextSelectionTest.sample(), TextSelectionTest.sample());
        assertEquals(TextSelectionTest.sample().hashCode(), TextSelectionTest.sample().hashCode());
        assertNotEquals(TextSelectionTest.sample(),
                TextSelectionTest.sample().transform(new Matrix() {{ setScale(2, 2); }}));
    }
}
