package com.xlythe.view.camera.text;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.graphics.Matrix;
import android.graphics.Point;
import android.graphics.Rect;

import com.google.mlkit.vision.text.Text;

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
                mappedLine.textBetween(0, 1));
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

        assertEquals("no", mapped.textBetween(1, 1));
        assertEquals("no no", mapped.textBetween(0, 1));
    }

    @Test
    public void cornersComeFromThePointsOrElseTheBox() {
        Matrix identity = new Matrix();
        assertArrayEquals(new float[] {1, 2, 3, 4, 5, 6, 7, 8}, MlKitText.corners(new Point[] {
                new Point(1, 2), new Point(3, 4), new Point(5, 6), new Point(7, 8)}, null,
                identity), TOLERANCE);
        assertArrayEquals(new float[] {1, 2, 3, 2, 3, 4, 1, 4},
                MlKitText.corners(new Point[0], new Rect(1, 2, 3, 4), identity), TOLERANCE);
        assertArrayEquals("nothing to go on is a point at the origin", new float[8],
                MlKitText.corners(null, null, identity), TOLERANCE);
    }

    private static Text.Element element(String text, Point[] corners, float confidence) {
        Text.Element element = mock(Text.Element.class);
        when(element.getText()).thenReturn(text);
        when(element.getCornerPoints()).thenReturn(corners);
        when(element.getConfidence()).thenReturn(confidence);
        return element;
    }
}
