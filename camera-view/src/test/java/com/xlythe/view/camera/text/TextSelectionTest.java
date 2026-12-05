package com.xlythe.view.camera.text;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.graphics.RectF;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.Collections;

/**
 * Which words a touch lands on and what a selection of them reads as.
 *
 * <p>The text is laid out by hand: a block of two lines in English, and a block of one line in
 * Japanese, which is written without spaces, so copying must not invent any.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class TextSelectionTest {
    private static final float TOLERANCE = 1e-4f;

    /** "Hello world" on one line, "second line" under it, then "東京タワー" in a block of its own. */
    static RecognizedText sample() {
        RecognizedText.Line first = line("Hello world", 0, 0,
                word("Hello", 0, 0, 50, 20, 0, 5), word("world", 60, 0, 110, 20, 6, 11));
        RecognizedText.Line second = line("second line", 0, 30,
                word("second", 0, 30, 60, 50, 0, 6), word("line", 70, 30, 110, 50, 7, 11));
        RecognizedText.Line japanese = line("東京タワー", 0, 100,
                word("東京", 0, 100, 40, 120, 0, 2), word("タワー", 40, 100, 100, 120, 2, 5));
        return new RecognizedText(Arrays.asList(
                new RecognizedText.Block("Hello world\nsecond line", box(0, 0, 110, 50), 0.9f,
                        "en", Arrays.asList(first, second)),
                new RecognizedText.Block("東京タワー", box(0, 100, 100, 120), 0.8f, "ja",
                        Collections.singletonList(japanese))));
    }

    @Test
    public void aTouchInsideAWordTakesIt() {
        TextSelection selection = new TextSelection(sample());
        assertEquals(6, selection.size());
        assertEquals(0, selection.wordAt(25, 10, 0));
        assertEquals(1, selection.wordAt(85, 10, 0));
        assertEquals(3, selection.wordAt(90, 40, 0));
        assertEquals(5, selection.wordAt(70, 110, 0));
    }

    @Test
    public void aTouchJustOffAWordTakesTheNearestWithinTheSlop() {
        TextSelection selection = new TextSelection(sample());
        assertEquals("in the gap, nearer world", 1, selection.wordAt(57, 10, 5));
        assertEquals("too far from anything", -1, selection.wordAt(300, 300, 5));
        assertEquals("however far, for a dragged handle", 5, selection.nearestWord(300, 300));
    }

    @Test
    public void aSelectionReadsAsTheLineDoes() {
        TextSelection selection = new TextSelection(sample());
        selection.select(0, 1);
        assertEquals("Hello world", selection.getSelectedText());

        selection.select(1, 2);
        assertEquals("a new line between lines", "world\nsecond", selection.getSelectedText());
    }

    /** A script written without spaces is copied without them. */
    @Test
    public void wordsInAScriptWithoutSpacesAreJoinedWithout() {
        TextSelection selection = new TextSelection(sample());
        selection.select(4, 5);
        assertEquals("東京タワー", selection.getSelectedText());
    }

    @Test
    public void selectingAllTakesEveryBlock() {
        TextSelection selection = new TextSelection(sample());
        selection.selectAll();
        assertEquals("Hello world\nsecond line\n東京タワー", selection.getSelectedText());
        assertEquals(new RectF(0, 0, 110, 120), selection.getSelectionBounds());
    }

    @Test
    public void theEndsMoveButNeverCross() {
        TextSelection selection = new TextSelection(sample());
        selection.select(2, 2);

        selection.moveEnd(4);
        assertEquals(2, selection.getStart());
        assertEquals(4, selection.getEnd());

        selection.moveStart(5);
        assertEquals("the start stops at the end", 4, selection.getStart());

        selection.moveEnd(0);
        assertEquals("and the end at the start", 4, selection.getEnd());

        selection.moveStart(-1);
        assertEquals("no word moves nothing", 4, selection.getStart());
    }

    @Test
    public void selectingBackwardsIsTheSameSelection() {
        TextSelection selection = new TextSelection(sample());
        selection.select(3, 1);
        assertEquals(1, selection.getStart());
        assertEquals(3, selection.getEnd());
        assertThrows(IndexOutOfBoundsException.class, () -> selection.select(0, 6));
    }

    @Test
    public void clearingSelectsNothing() {
        TextSelection selection = new TextSelection(sample());
        selection.select(0, 0);
        selection.clear();
        assertFalse(selection.hasSelection());
        assertEquals("", selection.getSelectedText());
        assertNull(selection.getSelectionBounds());
    }

    /** A mirrored preview turns the corners round; a point inside is still inside. */
    @Test
    public void aWordMirroredIsStillHit() {
        float[] clockwise = {0, 0, 10, 0, 10, 10, 0, 10};
        float[] anticlockwise = {10, 0, 0, 0, 0, 10, 10, 10};
        assertTrue(TextSelection.contains(clockwise, 5, 5));
        assertTrue(TextSelection.contains(anticlockwise, 5, 5));
        assertFalse(TextSelection.contains(anticlockwise, 15, 5));
        assertEquals(5, TextSelection.distance(clockwise, 15, 5), TOLERANCE);
    }

    /** A slanted word is hit inside its slant, not its bounding box's corners. */
    @Test
    public void aSlantedWordIsHitByItsCorners() {
        // A diamond: its bounding box holds (1, 1), the diamond does not.
        float[] diamond = {5, 0, 10, 5, 5, 10, 0, 5};
        assertFalse(TextSelection.contains(diamond, 1, 1));
        assertTrue(TextSelection.contains(diamond, 5, 5));
    }

    static RecognizedText.Line line(String text, float left, float top,
            RecognizedText.Word... words) {
        float right = left;
        float bottom = top;
        for (RecognizedText.Word word : words) {
            RectF bounds = word.getBoundingBox();
            right = Math.max(right, bounds.right);
            bottom = Math.max(bottom, bounds.bottom);
        }
        return new RecognizedText.Line(text, box(left, top, right, bottom), 0.9f, null,
                Arrays.asList(words));
    }

    static RecognizedText.Word word(String text, float left, float top, float right,
            float bottom, int start, int end) {
        return new RecognizedText.Word(text, box(left, top, right, bottom), 0.9f, null, start,
                end);
    }

    static float[] box(float left, float top, float right, float bottom) {
        return new float[] {left, top, right, top, right, bottom, left, bottom};
    }
}
