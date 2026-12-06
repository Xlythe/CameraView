package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.media.FakeImage;
import android.media.Image;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognizer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.List;

/**
 * Text read from pixels turned so that ML Kit boxes it where it is: text running up or upside
 * down is turned and read again, and a camera's next frames are turned before they are read.
 *
 * <p>ML Kit's model does not run off a device, so it is stood in for by a mock answering with
 * text running a given way.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class TextReaderTest {
    @Before
    public void bringUpMlKit() {
        // An InputImage reads ML Kit's context as it is made.
        MlKitForTests.bringUp();
    }

    @After
    public void takeDownMlKit() {
        MlKitForTests.takeDown();
    }

    @Test
    public void textRunningTheWayMlKitBoxesRightIsLeftAsItRuns() {
        assertEquals(0, TextReader.turnFor(0f));
        assertEquals(0, TextReader.turnFor(-15f));
        assertEquals("running down", 0, TextReader.turnFor(90f));
        assertEquals(0, TextReader.turnFor(TextReader.MOST_ANTICLOCKWISE));
        assertEquals(0, TextReader.turnFor(TextReader.MOST_CLOCKWISE));
        assertEquals("no text", 0, TextReader.turnFor(Float.NaN));
    }

    @Test
    public void textRunningOtherwiseIsTurnedTheLeastThatBringsItIn() {
        assertEquals("running up: a quarter turn lays it across", 90, TextReader.turnFor(-90f));
        assertEquals("rising steeply", 90, TextReader.turnFor(-45f));
        assertEquals("upside down", 180, TextReader.turnFor(180f));
        assertEquals("upside down", 180, TextReader.turnFor(-180f));
        // Two quarter turns would leave it at -30, past the edge; three bring it to 60.
        assertEquals("nearly upside down", 270, TextReader.turnFor(150f));
    }

    /** A frame whose text runs up is read again turned a quarter, and so are those after it. */
    @Test
    public void textRunningUpIsReadAgainTurnedAndTheTurnIsKept() {
        Text up = text(-90f);
        Text across = text(0f);
        TextRecognizer client = mock(TextRecognizer.class);
        when(client.process(any(InputImage.class))).thenReturn(Tasks.forResult(up),
                Tasks.forResult(across));
        TextReader reader = new TextReader(client);

        TextReader.Read first = result(reader.read(frame(), 90));

        assertEquals(across, first.text);
        assertEquals("turned past upright", 90, first.turn);
        // Four by two, turned a quarter to stand upright and a quarter more for the text.
        assertEquals(4, first.width);
        assertEquals(2, first.height);
        List<InputImage> images = processed(client, 2);
        assertEquals(2, images.get(0).getWidth());
        assertEquals(4, images.get(1).getWidth());

        TextReader.Read next = result(reader.read(frame(), 90));

        assertEquals("the next frame is turned before its first read", 90, next.turn);
        images = processed(client, 3);
        assertEquals(4, images.get(2).getWidth());
        assertEquals(0, images.get(2).getRotationDegrees());
    }

    /** Text that still runs the wrong way once turned is not chased round again. */
    @Test
    public void aFrameIsReadAtMostTwice() {
        Text up = text(-90f);
        TextRecognizer client = mock(TextRecognizer.class);
        when(client.process(any(InputImage.class))).thenReturn(Tasks.forResult(up));
        TextReader reader = new TextReader(client);

        TextReader.Read read = result(reader.read(frame(), 0));

        assertEquals(90, read.turn);
        verify(client, times(2)).process(any(InputImage.class));
    }

    @Test
    public void textReadRightTheFirstTimeIsReadOnce() {
        Text across = text(3f);
        TextRecognizer client = mock(TextRecognizer.class);
        when(client.process(any(InputImage.class))).thenReturn(Tasks.forResult(across));
        TextReader reader = new TextReader(client);

        TextReader.Read read = result(reader.read(frame(), 270));

        assertEquals(0, read.turn);
        assertEquals(2, read.width);
        assertEquals(4, read.height);
        verify(client, times(1)).process(any(InputImage.class));
    }

    /** ML Kit is handed the frame turned, as NV21, and told it needs no turn of its own. */
    @Test
    public void mlKitIsHandedTheFrameTurned() {
        Text across = text(0f);
        TextRecognizer client = mock(TextRecognizer.class);
        when(client.process(any(InputImage.class))).thenReturn(Tasks.forResult(across));

        result(new TextReader(client).read(frame(), 90));

        InputImage image = processed(client, 1).get(0);
        assertEquals(InputImage.IMAGE_FORMAT_NV21, image.getFormat());
        assertEquals(0, image.getRotationDegrees());
        ByteBuffer bytes = image.getByteBuffer();
        byte[] read = new byte[bytes.remaining()];
        bytes.get(read);
        // The four by two frame's left column, bottom first, is the top row.
        assertEquals(5, read[0]);
        assertEquals(1, read[1]);
        assertEquals(8, read[6]);
        assertEquals(4, read[7]);
    }

    /** ML Kit's answer with one line of text running at an angle. */
    private static Text text(float angle) {
        Text.Line line = mock(Text.Line.class);
        when(line.getText()).thenReturn("Line");
        when(line.getAngle()).thenReturn(angle);
        Text.TextBlock block = mock(Text.TextBlock.class);
        when(block.getLines()).thenReturn(Collections.singletonList(line));
        Text text = mock(Text.class);
        when(text.getTextBlocks()).thenReturn(Collections.singletonList(block));
        return text;
    }

    /** A camera frame four pixels wide and two high, luma 1 to 8 row by row. */
    private static Image frame() {
        return FakeImage.yuv420(4, 2, 0 /* row padding */, 1 /* chroma pixel stride */);
    }

    private static <T> T result(Task<T> task) {
        assertTrue("answered at once by the stand-in", task.isComplete());
        return task.getResult();
    }

    private static List<InputImage> processed(TextRecognizer client, int count) {
        ArgumentCaptor<InputImage> images = ArgumentCaptor.forClass(InputImage.class);
        verify(client, times(count)).process(images.capture());
        return images.getAllValues();
    }
}
