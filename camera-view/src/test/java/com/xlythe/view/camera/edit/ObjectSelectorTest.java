package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;

import androidx.annotation.NonNull;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Picking an object out of a picture: the mask the size of the picture, the cutout at the
 * object's bounds, and what a tap or a loop takes.
 *
 * <p>The segmenter is stood in for by a fixed grid, the role ML Kit's selfie model plays on a
 * device, stretched over a 100 by 50 picture whose every pixel says where it is: red is x and
 * green is y. Two "people" stand in it, each a block of subject cells, apart from each other.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class ObjectSelectorTest {
    /** The picture's size; each grid cell covers 10 by 10 of its pixels. */
    private static final int WIDTH = 100;
    private static final int HEIGHT = 50;

    /** Two people: one at cells 1-2, rows 1-3, and one at cells 6-8, rows 1-3. */
    private static final String[] PEOPLE = {
            "..........",
            ".##...###.",
            ".##...###.",
            ".##...###.",
            "..........",
    };

    /** How many times the picture was segmented. */
    private final AtomicInteger segmentations = new AtomicInteger();

    @Test
    public void aTapOnAPersonTakesThemAlone() {
        ObjectSelector selector = selector(PEOPLE);

        Selection selection = selector.selectAt(15, 25);

        assertNotNull(selection);
        assertTrue(selection.isFound());
        assertEquals("solid in the middle of the person", 255, selection.alphaAt(15, 25));
        assertEquals("the other person is not taken", 0, selection.alphaAt(75, 25));
        assertEquals("nor the background far from them", 0, selection.alphaAt(50, 45));
        Rect bounds = selection.getBounds();
        assertTrue("the bounds hold the person: " + bounds, bounds.contains(12, 12, 28, 38));
        assertTrue("and not the other: " + bounds, bounds.right <= 40);
    }

    @Test
    public void theMaskIsTheSizeOfThePictureAndAlphaOnly() {
        Selection selection = selector(PEOPLE).selectAt(15, 25);

        Bitmap mask = selection.getMask();
        assertEquals(WIDTH, mask.getWidth());
        assertEquals(HEIGHT, mask.getHeight());
        assertEquals(Bitmap.Config.ALPHA_8, mask.getConfig());
        assertEquals(255, mask.getPixel(15, 25) >>> 24);
        assertEquals(0, mask.getPixel(75, 25) >>> 24);
    }

    @Test
    public void theCutoutIsThePictureAtTheBoundsAndClearAroundTheObject() {
        Selection selection = selector(PEOPLE).selectAt(15, 25);
        Rect bounds = selection.getBounds();

        Bitmap cutout = selection.getCutout();
        assertEquals(bounds.width(), cutout.getWidth());
        assertEquals(bounds.height(), cutout.getHeight());
        int inside = cutout.getPixel(15 - bounds.left, 25 - bounds.top);
        assertEquals("the picture's own pixel", Color.rgb(15, 25, 0) | 0xFF000000, inside);
        int corner = cutout.getPixel(0, 0);
        assertEquals("the corner of the bounds is off the person's soft edge",
                selection.alphaAt(bounds.left, bounds.top), Color.alpha(corner));
    }

    @Test
    public void aTapOnTheBackgroundFarFromAnyoneTakesNothing() {
        assertNull(selector(PEOPLE).selectAt(45, 5));
    }

    @Test
    public void aLoopAroundOnePersonTakesThemWhole() {
        // A loose loop that cuts through the person's edge, but holds most of them.
        float[] loop = {5, 5, 32, 5, 32, 45, 5, 45};

        Selection selection = selector(PEOPLE).selectWithin(loop);

        assertNotNull(selection);
        assertTrue(selection.isFound());
        assertEquals(255, selection.alphaAt(25, 15));
        assertEquals(0, selection.alphaAt(75, 25));
    }

    @Test
    public void aLoopAroundBothTakesBoth() {
        Selection selection = selector(PEOPLE).selectWithin(
                new float[] {0, 0, 100, 0, 100, 50, 0, 50});

        assertEquals(255, selection.alphaAt(15, 25));
        assertEquals(255, selection.alphaAt(75, 25));
        assertEquals("not the gap between them", 0, selection.alphaAt(45, 25));
    }

    @Test
    public void aLoopAroundSomethingElseCutsOutWhatItEncloses() {
        // Between the two people, where the model sees nothing.
        float[] loop = {40, 10, 55, 10, 55, 40, 40, 40};

        Selection selection = selector(PEOPLE).selectWithin(loop);

        assertNotNull(selection);
        assertFalse("nothing was found, so the loop is the selection", selection.isFound());
        assertEquals(new Rect(40, 10, 55, 40), selection.getBounds());
        assertEquals(255, selection.alphaAt(45, 20));
        assertEquals(0, selection.alphaAt(39, 20));
        assertEquals(Color.rgb(45, 20, 0) | 0xFF000000,
                selection.getCutout().getPixel(45 - 40, 20 - 10));
    }

    @Test
    public void aLoopOfTooFewPointsTakesNothing() {
        assertNull(selector(PEOPLE).selectWithin(new float[] {0, 0, 50, 50}));
    }

    @Test
    public void thePictureIsSegmentedOnceForEverySelection() {
        ObjectSelector selector = selector(PEOPLE);

        selector.selectAt(15, 25);
        selector.selectAt(75, 25);
        selector.selectWithin(new float[] {0, 0, 100, 0, 100, 50, 0, 50});

        assertEquals(1, segmentations.get());
    }

    @Test
    public void aPictureThatCannotBeSegmentedSelectsNothing() {
        ObjectSelector selector = new ObjectSelector(picture(), new ObjectSelector.MaskSource() {
            @NonNull
            @Override
            public ObjectSelector.Grid segment(@NonNull Bitmap picture) throws IOException {
                throw new IOException("the model is not on this device");
            }

            @Override
            public void close() {}
        });

        assertNull(selector.selectAt(15, 25));
        assertNull(selector.selectWithin(new float[] {0, 0, 100, 0, 100, 50, 0, 50}));
    }

    @Test
    public void closingReleasesTheSegmenter() {
        AtomicInteger closed = new AtomicInteger();
        ObjectSelector selector = new ObjectSelector(picture(), new ObjectSelector.MaskSource() {
            @NonNull
            @Override
            public ObjectSelector.Grid segment(@NonNull Bitmap picture) {
                return new ObjectSelector.Grid(SelectionMathTest.grid(PEOPLE), 10, 5);
            }

            @Override
            public void close() {
                closed.incrementAndGet();
            }
        });

        selector.close();

        assertEquals(1, closed.get());
    }

    @Test
    public void mlKitIsOnThisClasspath() {
        assertTrue(ObjectSelector.isAvailable());
    }

    /** A selector over {@link #picture()}, segmented as the rows say. */
    private ObjectSelector selector(String[] rows) {
        return new ObjectSelector(picture(), new ObjectSelector.MaskSource() {
            @NonNull
            @Override
            public ObjectSelector.Grid segment(@NonNull Bitmap picture) {
                segmentations.incrementAndGet();
                return new ObjectSelector.Grid(SelectionMathTest.grid(rows), rows[0].length(),
                        rows.length);
            }

            @Override
            public void close() {}
        });
    }

    /** A picture whose every pixel says where it is: red is x, green is y. */
    private static Bitmap picture() {
        int[] pixels = new int[WIDTH * HEIGHT];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                pixels[y * WIDTH + x] = Color.rgb(x, y, 0);
            }
        }
        return Bitmap.createBitmap(pixels, WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
    }
}
