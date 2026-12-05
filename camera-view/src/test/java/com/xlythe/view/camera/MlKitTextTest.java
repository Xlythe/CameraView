package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.graphics.Matrix;
import android.graphics.Point;
import android.graphics.Rect;

import com.google.mlkit.vision.text.Text;
import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.RecognizedTextAccess;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.Collections;

/**
 * ML Kit's result turned into the library's own, with nothing of ML Kit's left in it.
 *
 * <p>ML Kit's model does not run off a device, so its result is stood in for by mocks of its own
 * classes, holding what the model would report.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class MlKitTextTest {
    private static final float TOLERANCE = 1e-4f;

    @Test
    public void blocksLinesAndWordsAreCarriedOverWithTheirCornersMapped() {
        Text.Element hello = element("Hello", new Point[] {
                new Point(0, 0), new Point(50, 0), new Point(50, 20), new Point(0, 20)}, 0.9f);
        Text.Element world = element("world", new Point[] {
                new Point(60, 0), new Point(110, 0), new Point(110, 20), new Point(60, 20)},
                0.7f);
        Text.Line line = mock(Text.Line.class);
        when(line.getText()).thenReturn("Hello world");
        when(line.getCornerPoints()).thenReturn(new Point[] {
                new Point(0, 0), new Point(110, 0), new Point(110, 20), new Point(0, 20)});
        when(line.getConfidence()).thenReturn(0.8f);
        when(line.getRecognizedLanguage()).thenReturn("en");
        when(line.getElements()).thenReturn(Arrays.asList(hello, world));
        Text.TextBlock block = mock(Text.TextBlock.class);
        when(block.getText()).thenReturn("Hello world");
        when(block.getBoundingBox()).thenReturn(new Rect(0, 0, 110, 20));
        when(block.getRecognizedLanguage()).thenReturn("und");
        when(block.getLines()).thenReturn(Collections.singletonList(line));
        Text text = mock(Text.class);
        when(text.getTextBlocks()).thenReturn(Collections.singletonList(block));
        Matrix doubled = new Matrix();
        doubled.setScale(2, 2);

        RecognizedText mapped = MlKitText.map(text, doubled);

        assertEquals("Hello world", mapped.getText());
        RecognizedText.Block mappedBlock = mapped.getBlocks().get(0);
        assertNull("ML Kit's undetermined language is no language", mappedBlock.getLanguage());
        assertEquals("a block's confidence is its lines'", 0.8f, mappedBlock.getConfidence(),
                TOLERANCE);
        assertArrayEquals("a block with no corners takes its box's",
                new float[] {0, 0, 220, 0, 220, 40, 0, 40}, mappedBlock.getCornerPoints(),
                TOLERANCE);
        RecognizedText.Line mappedLine = mappedBlock.getLines().get(0);
        assertEquals("en", mappedLine.getLanguage());
        assertEquals(2, mappedLine.getWords().size());
        RecognizedText.Word mappedWorld = mappedLine.getWords().get(1);
        assertEquals("world", mappedWorld.getText());
        assertEquals(0.7f, mappedWorld.getConfidence(), TOLERANCE);
        assertArrayEquals(new float[] {120, 0, 220, 0, 220, 40, 120, 40},
                mappedWorld.getCornerPoints(), TOLERANCE);
        assertEquals("each word knows where it sits in its line", "Hello world",
                RecognizedTextAccess.textBetween(mappedLine, 0, 1));
    }

    /** The same word twice on a line is found twice, each after the last. */
    @Test
    public void aRepeatedWordIsFoundWhereItIs() {
        // Built before the line's stubbing, which Mockito cannot have another inside.
        Text.Element first = element("no", null, 1);
        Text.Element second = element("no", null, 1);
        Text.Line line = mock(Text.Line.class);
        when(line.getText()).thenReturn("no no");
        when(line.getElements()).thenReturn(Arrays.asList(first, second));
        Text.TextBlock block = mock(Text.TextBlock.class);
        when(block.getText()).thenReturn("no no");
        when(block.getLines()).thenReturn(Collections.singletonList(line));
        Text text = mock(Text.class);
        when(text.getTextBlocks()).thenReturn(Collections.singletonList(block));

        RecognizedText.Line mapped =
                MlKitText.map(text, new Matrix()).getBlocks().get(0).getLines().get(0);

        assertEquals("no", RecognizedTextAccess.textBetween(mapped, 1, 1));
        assertEquals("no no", RecognizedTextAccess.textBetween(mapped, 0, 1));
    }

    @Test
    public void cornersComeFromThePointsOrElseTheBox() {
        Matrix identity = new Matrix();
        assertArrayEquals(new float[] {1, 2, 3, 4, 5, 6, 7, 8}, MlKitText.corners(new Point[] {
                new Point(1, 2), new Point(3, 4), new Point(5, 6), new Point(7, 8)}, null,
                Float.NaN, identity), TOLERANCE);
        assertArrayEquals(new float[] {1, 2, 3, 2, 3, 4, 1, 4},
                MlKitText.corners(new Point[0], new Rect(1, 2, 3, 4), Float.NaN, identity),
                TOLERANCE);
        assertArrayEquals("nothing to go on is a point at the origin", new float[8],
                MlKitText.corners(null, null, Float.NaN, identity), TOLERANCE);
    }

    /** A slanted word's corners are kept as ML Kit gives them, starting at its top left. */
    @Test
    public void cornersAlreadyInOrderAreKept() {
        Point[] slanted = {new Point(57, 679), new Point(297, 668), new Point(300, 720),
                new Point(60, 731)};

        assertArrayEquals(new float[] {57, 679, 297, 668, 300, 720, 60, 731},
                MlKitText.corners(slanted, new Rect(57, 668, 300, 731), -2.6f, new Matrix()),
                TOLERANCE);
    }

    /**
     * A word whose first corner ML Kit put at its bottom left, as it does once text runs past a
     * quarter turn from the pixels' up, starts at its top left again, by the angle ML Kit gives.
     */
    @Test
    public void cornersStartWhereTheTextStarts() {
        // A word running down the pixels, its letters' tops to the right, starting one corner
        // late: at the bottom left of its letters, the top left of the box.
        Point[] late = {new Point(668, 60), new Point(720, 57), new Point(731, 297),
                new Point(679, 300)};

        float[] corners = MlKitText.corners(late, new Rect(668, 57, 731, 300), 87.4f,
                new Matrix());

        assertArrayEquals(new float[] {720, 57, 731, 297, 679, 300, 668, 60}, corners,
                TOLERANCE);
    }

    /** The way most of the text runs is its lines' angles, each counted by its length. */
    @Test
    public void theTextRunsTheWayMostOfItsLinesDo() {
        Text.Line across = line("A long line running across", 0f);
        Text.Line up = line("Up", -90f);
        Text.TextBlock block = mock(Text.TextBlock.class);
        when(block.getLines()).thenReturn(Arrays.asList(across, up));
        Text text = mock(Text.class);
        when(text.getTextBlocks()).thenReturn(Collections.singletonList(block));

        float angle = MlKitText.angle(text);

        // Two letters up against 26 across: about 4 degrees anticlockwise of across.
        assertEquals(-4.4f, angle, 0.1f);
    }

    @Test
    public void noTextRunsNoWay() {
        Text text = mock(Text.class);
        when(text.getTextBlocks()).thenReturn(Collections.<Text.TextBlock>emptyList());

        assertEquals(Float.NaN, MlKitText.angle(text), 0f);
    }

    private static Text.Line line(String text, float angle) {
        Text.Line line = mock(Text.Line.class);
        when(line.getText()).thenReturn(text);
        when(line.getAngle()).thenReturn(angle);
        return line;
    }

    private static Text.Element element(String text, Point[] corners, float confidence) {
        Text.Element element = mock(Text.Element.class);
        when(element.getText()).thenReturn(text);
        when(element.getCornerPoints()).thenReturn(corners);
        when(element.getConfidence()).thenReturn(confidence);
        return element;
    }
}
