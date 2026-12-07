package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.util.Log;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.MlKitForTests;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Selecting any object through MediaPipe's interactive segmenter: it is asked about the point
 * tapped, or the middle of the loop drawn, and what it finds there is the selection. Where
 * MediaPipe or its model is missing, the selector falls back to selecting people.
 *
 * <p>The segmenter is stood in for by one that finds a fixed object, as the model does on a
 * device, over a 100 by 50 picture: a cup at cells 3 to 5 of a 10 by 5 grid, rows 1 to 3.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class ObjectSelectorInteractiveTest {
    private static final int WIDTH = 100;
    private static final int HEIGHT = 50;
    private static final float TOLERANCE = 1e-4f;
    /**
     * How {@code magic_touch.tflite} starts: a flatbuffer's root offset, then TensorFlow Lite's
     * file identifier.
     */
    private static final byte[] FLATBUFFER_START = {0x1c, 0, 0, 0, 'T', 'F', 'L', '3', 0, 0};
    /**
     * How Google's {@code interactive_segmentation.task} starts: two bytes of padding, then a zip
     * entry.
     */
    private static final byte[] BUNDLE_START = {0, 0, 'P', 'K', 3, 4, 0x14, 0, 0, 0};

    /** What the model finds at any point: one object, which is not a person. */
    private static final String[] CUP = {
            "..........",
            "...###....",
            "...###....",
            "...###....",
            "..........",
    };

    private final FakePointSource source = new FakePointSource(CUP);

    @Test
    public void aTapSelectsTheObjectTheModelFindsThere() {
        ObjectSelector selector = new ObjectSelector(picture(WIDTH, HEIGHT), source);

        Selection selection = selector.selectAt(42, 25);

        assertNotNull(selection);
        assertTrue("the model found it", selection.isFound());
        assertEquals(255, selection.alphaAt(42, 25));
        assertEquals("nothing outside it", 0, selection.alphaAt(80, 25));
        assertEquals("asked about the tap, as a fraction of the picture", 0.42f,
                source.points.get(0)[0], TOLERANCE);
        assertEquals(0.5f, source.points.get(0)[1], TOLERANCE);
    }

    @Test
    public void eachTapAsksTheModelAgainAboutTheSamePicture() {
        ObjectSelector selector = new ObjectSelector(picture(WIDTH, HEIGHT), source);

        selector.selectAt(42, 25);
        selector.selectAt(45, 20);

        assertEquals(2, source.points.size());
        assertSame("the picture is prepared once", source.pictures.get(0),
                source.pictures.get(1));
    }

    @Test
    public void aTapWhereTheModelFindsNothingSelectsNothing() {
        FakePointSource empty = new FakePointSource(new String[] {"..........", ".........."});
        ObjectSelector selector = new ObjectSelector(picture(WIDTH, HEIGHT), empty);

        assertNull(selector.selectAt(42, 25));
    }

    @Test
    public void aLoopAsksAboutItsMiddleAndTakesWhatIsInside() {
        ObjectSelector selector = new ObjectSelector(picture(WIDTH, HEIGHT), source);
        float[] loop = {20, 5, 70, 5, 70, 45, 20, 45};

        Selection selection = selector.selectWithin(loop);

        assertNotNull(selection);
        assertTrue(selection.isFound());
        assertEquals("the loop's middle", 0.45f, source.points.get(0)[0], TOLERANCE);
        assertEquals(0.5f, source.points.get(0)[1], TOLERANCE);
        assertEquals("the object, not the whole loop", 0, selection.alphaAt(65, 25));
        assertEquals(255, selection.alphaAt(45, 25));
    }

    @Test
    public void aLoopAroundNothingTheModelFindsCutsOutWhatItEncloses() {
        ObjectSelector selector = new ObjectSelector(picture(WIDTH, HEIGHT), source);
        // Right of the cup, which the model finds wherever it is asked.
        float[] loop = {70, 5, 95, 5, 95, 45, 70, 45};

        Selection selection = selector.selectWithin(loop);

        assertNotNull(selection);
        assertFalse("cut out by the loop, not found by the model", selection.isFound());
        assertEquals(255, selection.alphaAt(80, 25));
    }

    @Test
    public void aModelThatFailsSelectsNothingForATapAndTheLoopForALoop() {
        source.fail = true;
        ObjectSelector selector = new ObjectSelector(picture(WIDTH, HEIGHT), source);

        assertNull(selector.selectAt(42, 25));
        Selection loop = selector.selectWithin(new float[] {20, 5, 70, 5, 70, 45, 20, 45});
        assertNotNull(loop);
        assertFalse(loop.isFound());
    }

    @Test
    public void aLargePictureIsShrunkForTheModelAndTheCopyReleased() {
        Bitmap picture = picture(2048, 1536);
        ObjectSelector selector = new ObjectSelector(picture, source);

        Selection selection = selector.selectAt(860, 768);

        assertNotNull(selection);
        Bitmap given = source.pictures.get(0);
        assertEquals(1024, given.getWidth());
        assertEquals(768, given.getHeight());
        assertEquals("the selection is the size of the picture", 2048,
                selection.getMask().getWidth());
        selector.close();
        assertTrue("the copy is released", given.isRecycled());
        assertFalse("the picture is the caller's", picture.isRecycled());
        assertEquals(1, source.closes);
    }

    @Test
    public void aSmallPictureIsGivenToTheModelAsItIs() {
        Bitmap picture = picture(WIDTH, HEIGHT);
        ObjectSelector selector = new ObjectSelector(picture, source);

        selector.selectAt(42, 25);
        selector.close();

        assertSame(picture, source.pictures.get(0));
        assertFalse(picture.isRecycled());
    }

    @Test
    public void withoutTheModelPeopleAreSelectedInstead() {
        MlKitForTests.bringUp();
        try {
            Context context = RuntimeEnvironment.getApplication();

            ObjectSelector selector = new ObjectSelector(context, picture(WIDTH, HEIGHT));

            assertNull("no interactive_segmentation.task in the test assets",
                    ReflectionHelpers.getField(selector, "mPointSource"));
            assertNotNull("ML Kit's selfie segmenter instead",
                    ReflectionHelpers.getField(selector, "mSource"));
            selector.close();

            ObjectSelector fromFile = new ObjectSelector(context, picture(WIDTH, HEIGHT),
                    new File(context.getCacheDir(), "missing.tflite"));
            assertNull(ReflectionHelpers.getField(fromFile, "mPointSource"));
            fromFile.close();
        } finally {
            MlKitForTests.takeDown();
        }
    }

    @Test
    public void aModelMediaPipeWillNotBuildIsReportedAsAnError() throws IOException {
        MlKitForTests.bringUp();
        try {
            Context context = RuntimeEnvironment.getApplication();
            // A bundle, so MediaPipe is the one to turn it down.
            File model = new File(context.getCacheDir(), "interactive_segmentation.task");
            try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(model))) {
                out.putNextEntry(new ZipEntry("interactive_segmentation_encoder.int8.tflite"));
                out.write("not a model".getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
            ShadowLog.clear();

            ObjectSelector selector = new ObjectSelector(context, picture(WIDTH, HEIGHT), model);

            assertFalse("people are selected instead", selector.isInteractive());
            ShadowLog.LogItem reported = null;
            for (ShadowLog.LogItem item : ShadowLog.getLogsForTag("CameraView")) {
                if (item.type == Log.ERROR && item.msg.contains("would not build")) {
                    reported = item;
                }
            }
            assertNotNull("reported as an error, not swallowed", reported);
            assertNotNull("with its cause", reported.throwable);
            selector.close();
        } finally {
            MlKitForTests.takeDown();
        }
    }

    /**
     * A single model shipped under the bundle's name, as {@code magic_touch.tflite} has been, is
     * named as the wrong model before MediaPipe sees it. MediaPipe's own refusal points at its
     * legacy segmenter, which segments nothing with it.
     */
    @Test
    public void aSingleModelIsReportedAsTheWrongModel() throws IOException {
        MlKitForTests.bringUp();
        try {
            Context context = RuntimeEnvironment.getApplication();
            File model = new File(context.getCacheDir(), "interactive_segmentation.task");
            try (FileOutputStream out = new FileOutputStream(model)) {
                out.write(FLATBUFFER_START);
            }
            ShadowLog.clear();

            ObjectSelector selector = new ObjectSelector(context, picture(WIDTH, HEIGHT), model);

            assertFalse("people are selected instead", selector.isInteractive());
            List<String> errors = new ArrayList<>();
            for (ShadowLog.LogItem item : ShadowLog.getLogsForTag("CameraView")) {
                if (item.type == Log.ERROR) {
                    errors.add(item.msg);
                }
            }
            assertEquals("named as the wrong model, and never handed to MediaPipe",
                    Collections.singletonList(ObjectSelector.SINGLE_MODEL), errors);
            selector.close();
        } finally {
            MlKitForTests.takeDown();
        }
    }

    @Test
    public void onlyATensorFlowLiteModelIsASingleModel() throws IOException {
        ByteArrayOutputStream zip = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(zip)) {
            out.putNextEntry(new ZipEntry("interactive_segmentation_decoder.int8.tflite"));
            out.closeEntry();
        }

        assertTrue(ObjectSelector.isSingleModel(new ByteArrayInputStream(FLATBUFFER_START)));
        assertFalse("a bundle as MediaPipe writes it",
                ObjectSelector.isSingleModel(new ByteArrayInputStream(BUNDLE_START)));
        assertFalse("any other zip",
                ObjectSelector.isSingleModel(new ByteArrayInputStream(zip.toByteArray())));
        assertFalse("too short to tell", ObjectSelector.isSingleModel(
                new ByteArrayInputStream(new byte[] {0x1c, 0, 0, 0, 'T', 'F'})));
        assertFalse(ObjectSelector.isSingleModel(new ByteArrayInputStream(new byte[0])));
    }

    @Test
    public void mediaPipeIsFoundOnTheClasspath() {
        assertTrue(ObjectSelector.isInteractiveAvailable());
    }

    /** A picture whose every pixel says where it is. */
    private static Bitmap picture(int width, int height) {
        int[] pixels = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                pixels[y * width + x] = Color.rgb(x % 256, y % 256, 0);
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
    }

    /** Finds the same object wherever it is asked, and records what it was asked. */
    private static final class FakePointSource implements ObjectSelector.PointSource {
        final List<float[]> points = new ArrayList<>();
        final List<Bitmap> pictures = new ArrayList<>();
        final String[] rows;
        boolean fail;
        int closes;

        FakePointSource(String[] rows) {
            this.rows = rows;
        }

        @NonNull
        @Override
        public ObjectSelector.Grid segmentAt(@NonNull Bitmap picture, float x, float y)
                throws IOException {
            if (fail) {
                throw new IOException("the model failed");
            }
            points.add(new float[] {x, y});
            pictures.add(picture);
            return new ObjectSelector.Grid(SelectionMathTest.grid(rows), rows[0].length(),
                    rows.length);
        }

        @Override
        public void close() {
            closes++;
        }
    }
}
