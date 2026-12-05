package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The geometry of picking an object out of a segmentation: its objects, which one a tap or a loop
 * means, the loop's fill, and the picture-sized mask.
 *
 * <p>The grids are drawn in the tests as text, one character a cell: {@code #} is a subject cell,
 * at confidence 1, {@code +} one at 0.6, {@code -} one at 0.4, below the subject threshold, and
 * {@code .} background, at 0.</p>
 */
public class SelectionMathTest {
    /** Two people standing apart, and a third against the right edge. */
    private static final String[] TWO_APART = {
            "..........",
            ".##....##.",
            ".##....##.",
            ".##....###",
            "........##",
    };

    @Test
    public void eachGroupOfTouchingCellsIsOneObject() {
        int[] labels = SelectionMath.label(grid(TWO_APART), 10, 5);

        int left = labels[1 * 10 + 1];
        int right = labels[1 * 10 + 7];
        assertNotEquals(0, left);
        assertNotEquals(0, right);
        assertNotEquals("standing apart, they are two objects", left, right);
        assertEquals("a cell on the right touches the right one along an edge",
                right, labels[4 * 10 + 9]);
        assertEquals("the background is no object", 0, labels[0]);
    }

    @Test
    public void cellsTouchingOnlyAtACornerAreSeparate() {
        float[] confidence = grid(new String[] {
                "#.",
                ".#",
        });
        int[] labels = SelectionMath.label(confidence, 2, 2);

        assertNotEquals(labels[0], labels[3]);
    }

    @Test
    public void aCellBelowTheThresholdIsBackground() {
        int[] labels = SelectionMath.label(grid(new String[] {"+-#"}), 3, 1);

        assertNotEquals("0.6 is the subject", 0, labels[0]);
        assertEquals("0.4 is not", 0, labels[1]);
        assertNotEquals("so the two either side are two objects", labels[0], labels[2]);
    }

    @Test
    public void aTapTakesTheObjectUnderIt() {
        int[] labels = SelectionMath.label(grid(TWO_APART), 10, 5);

        assertEquals(labels[1 * 10 + 1], SelectionMath.objectAt(labels, 10, 5, 2.5f, 2.5f));
        assertEquals(labels[1 * 10 + 7], SelectionMath.objectAt(labels, 10, 5, 7.2f, 1.9f));
    }

    @Test
    public void aTapJustBesideAnObjectTakesItAndOneFarFromAnyTakesNothing() {
        // A large grid, so a fingertip's reach is a few cells.
        int width = 100;
        int height = 100;
        float[] confidence = new float[width * height];
        for (int y = 40; y < 60; y++) {
            for (int x = 40; x < 60; x++) {
                confidence[y * width + x] = 1f;
            }
        }
        int[] labels = SelectionMath.label(confidence, width, height);
        int object = labels[50 * width + 50];

        assertEquals("two cells off its edge is within reach",
                object, SelectionMath.objectAt(labels, width, height, 37.5f, 50f));
        assertEquals("twenty is not", 0, SelectionMath.objectAt(labels, width, height, 20f, 50f));
    }

    @Test
    public void aTapOutsideTheGridIsHeldToIt() {
        int[] labels = SelectionMath.label(grid(TWO_APART), 10, 5);

        assertEquals(labels[3 * 10 + 9], SelectionMath.objectAt(labels, 10, 5, 12f, 3.5f));
    }

    @Test
    public void aLoopTakesTheObjectsMostlyInsideIt() {
        int[] labels = SelectionMath.label(grid(TWO_APART), 10, 5);
        // Around the left person, loosely.
        float[] loop = {0f, 0f, 4f, 0f, 4f, 4f, 0f, 4f};

        boolean[] taken = SelectionMath.objectsWithin(labels, 10, 5, loop);

        assertTrue(taken[labels[1 * 10 + 1]]);
        assertFalse(taken[labels[1 * 10 + 7]]);
        assertFalse("the background is never taken", taken[0]);
    }

    @Test
    public void aLoopThroughTheMiddleOfAnObjectTakesItOnlyIfHalfIsInside() {
        int[] labels = SelectionMath.label(grid(new String[] {
                "####",
                "####",
        }), 4, 2);
        int object = labels[0];

        assertTrue("half inside",
                SelectionMath.objectsWithin(labels, 4, 2, new float[] {0, 0, 2, 0, 2, 2, 0, 2})[object]);
        assertFalse("a quarter inside",
                SelectionMath.objectsWithin(labels, 4, 2, new float[] {0, 0, 1, 0, 1, 2, 0, 2})[object]);
    }

    @Test
    public void aLoopAroundNothingTakesNothing() {
        int[] labels = SelectionMath.label(grid(TWO_APART), 10, 5);

        boolean[] taken = SelectionMath.objectsWithin(labels, 10, 5,
                new float[] {3.5f, 0f, 6.5f, 0f, 6.5f, 5f, 3.5f, 5f});

        assertFalse(SelectionMath.anyTaken(taken));
    }

    @Test
    public void aLoopFillsItsInsideByPixelCentres() {
        // A square from (1, 1) to (3, 3): the four pixels whose centres are inside.
        boolean[] inside = SelectionMath.fill(new float[] {1, 1, 3, 1, 3, 3, 1, 3}, 4, 4);

        assertArrayEquals(new boolean[] {
                false, false, false, false,
                false, true, true, false,
                false, true, true, false,
                false, false, false, false,
        }, inside);
    }

    @Test
    public void aConcaveLoopLeavesItsNotchOut() {
        // A U shape: two arms joined at the bottom.
        float[] u = {0, 0, 1, 0, 1, 2, 2, 2, 2, 0, 3, 0, 3, 3, 0, 3};

        boolean[] inside = SelectionMath.fill(u, 3, 3);

        assertTrue(inside[0]);
        assertFalse("the notch between the arms", inside[1]);
        assertTrue(inside[2]);
        assertTrue("the bottom joins them", inside[2 * 3 + 1]);
    }

    @Test
    public void aLoopOfFewerThanThreePointsEnclosesNothing() {
        boolean[] inside = SelectionMath.fill(new float[] {0, 0, 4, 4}, 4, 4);

        for (boolean each : inside) {
            assertFalse(each);
        }
    }

    @Test
    public void theMaskIsSolidInsideClearOutsideAndSoftAtTheEdge() {
        // One subject cell in the middle of a 3x3 grid, stretched over a 30x30 picture.
        float[] confidence = grid(new String[] {
                "...",
                ".#.",
                "...",
        });
        int[] labels = SelectionMath.label(confidence, 3, 3);

        byte[] alpha = SelectionMath.pictureMask(confidence, labels, 3, 3, null, labels[4],
                30, 30);

        assertEquals("the middle of the cell", 255, alpha[15 * 30 + 15] & 0xFF);
        assertEquals("a corner far from it", 0, alpha[0] & 0xFF);
        int edge = alpha[15 * 30 + 10] & 0xFF;
        assertTrue("half a cell out, between the two: " + edge, edge > 0 && edge < 255);
    }

    @Test
    public void anObjectLeftOutStaysClearThoughItNearlyTouches() {
        float[] confidence = grid(new String[] {"#.#"});
        int[] labels = SelectionMath.label(confidence, 3, 1);
        int left = labels[0];

        byte[] alpha = SelectionMath.pictureMask(confidence, labels, 3, 1, null, left, 30, 10);

        assertEquals(255, alpha[5 * 30 + 4] & 0xFF);
        assertEquals("the right object is not the one taken", 0, alpha[5 * 30 + 25] & 0xFF);
    }

    @Test
    public void theBoundsHoldEveryPixelThatIsNotClear() {
        byte[] alpha = new byte[5 * 4];
        alpha[1 * 5 + 1] = 10;
        alpha[2 * 5 + 3] = (byte) 255;

        assertArrayEquals(new int[] {1, 1, 4, 3}, SelectionMath.bounds(alpha, 5, 4));
        assertNull(SelectionMath.bounds(new byte[20], 5, 4));
    }

    @Test
    public void theMiddleOfALoopIsTheCentreOfWhatItEncloses() {
        assertArrayEquals(new float[] {45f, 25f},
                SelectionMath.centroid(new float[] {20, 5, 70, 5, 70, 45, 20, 45}), 1e-4f);
        assertArrayEquals("either way round", new float[] {45f, 25f},
                SelectionMath.centroid(new float[] {20, 45, 70, 45, 70, 5, 20, 5}), 1e-4f);
    }

    @Test
    public void theMiddleOfAnLIsWeightedByItsArea() {
        // A 2 by 2 square with a 2 by 1 bar off its right: four parts at (1, 1), two at (3, 0.5).
        float[] middle = SelectionMath.centroid(new float[] {0, 0, 4, 0, 4, 1, 2, 1, 2, 2, 0, 2});

        assertArrayEquals(new float[] {5f / 3f, 5f / 6f}, middle, 1e-4f);
    }

    @Test
    public void aLoopEnclosingNothingHasTheMeanOfItsPointsAsItsMiddle() {
        assertArrayEquals(new float[] {2f, 2f},
                SelectionMath.centroid(new float[] {0, 0, 2, 2, 4, 4}), 1e-4f);
    }

    /** A grid from rows of characters, as described on the class. */
    static float[] grid(String[] rows) {
        int width = rows[0].length();
        float[] confidence = new float[width * rows.length];
        for (int y = 0; y < rows.length; y++) {
            for (int x = 0; x < width; x++) {
                switch (rows[y].charAt(x)) {
                    case '#':
                        confidence[y * width + x] = 1f;
                        break;
                    case '+':
                        confidence[y * width + x] = 0.6f;
                        break;
                    case '-':
                        confidence[y * width + x] = 0.4f;
                        break;
                    default:
                        confidence[y * width + x] = 0f;
                }
            }
        }
        return confidence;
    }
}
