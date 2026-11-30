package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * What a tone curve does to a channel.
 *
 * <p>A curve that overshoots between its points turns a highlight grey or a shadow into a
 * negative, and one applied in the wrong order against the channel curves gives a different
 * colour than the editor showed. Both look like a filter, just not the one designed, so the
 * shape is pinned against values worked out by hand.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class ToneCurveTest {
    private static final float TOLERANCE = 1e-4f;

    @Test
    public void aStraightCurveChangesNothing() {
        ToneCurve curve = new ToneCurve.Builder().build();
        for (float value = 0; value <= 1; value += 0.05f) {
            assertEquals(value, curve.apply(ToneCurve.RED, value), TOLERANCE);
            assertEquals(value, curve.apply(ToneCurve.GREEN, value), TOLERANCE);
            assertEquals(value, curve.apply(ToneCurve.BLUE, value), TOLERANCE);
        }
    }

    @Test
    public void aCurvePassesThroughItsPoints() {
        ToneCurve curve = new ToneCurve.Builder().setMaster(0, 0, 0.3f, 0.5f, 0.7f, 0.8f, 1, 1)
                .build();
        assertEquals(0.5f, curve.apply(ToneCurve.RED, 0.3f), TOLERANCE);
        assertEquals(0.8f, curve.apply(ToneCurve.GREEN, 0.7f), TOLERANCE);
        assertEquals(0f, curve.apply(ToneCurve.BLUE, 0f), TOLERANCE);
        assertEquals(1f, curve.apply(ToneCurve.BLUE, 1f), TOLERANCE);
    }

    /** Two points make a straight line between them, and it is flat beyond them. */
    @Test
    public void twoPointsAreALineHeldFlatBeyondThem() {
        ToneCurve curve = new ToneCurve.Builder().setMaster(0.2f, 0.1f, 0.8f, 0.9f).build();
        assertEquals(0.5f, curve.apply(ToneCurve.RED, 0.5f), TOLERANCE);
        assertEquals("flat below the first point", 0.1f, curve.apply(ToneCurve.RED, 0f),
                TOLERANCE);
        assertEquals("and above the last", 0.9f, curve.apply(ToneCurve.RED, 1f), TOLERANCE);
    }

    /**
     * A steep rise into a plateau is where an ordinary spline overshoots, above white here. A
     * monotone one rises all the way to the plateau and stays on it.
     */
    @Test
    public void aSteepRiseIntoAPlateauNeverOvershoots() {
        ToneCurve curve = new ToneCurve.Builder()
                .setMaster(0, 0, 0.4f, 0.9f, 0.5f, 0.95f, 0.6f, 0.95f, 1, 0.95f).build();
        float previous = -1;
        for (int i = 0; i <= 1000; i++) {
            float value = curve.apply(ToneCurve.RED, i / 1000f);
            assertTrue("never falls: " + value + " after " + previous, value >= previous - 1e-6f);
            assertTrue("never above the plateau: " + value, value <= 0.95f + 1e-6f);
            previous = value;
        }
        assertEquals("the plateau is flat", 0.95f, curve.apply(ToneCurve.RED, 0.8f), TOLERANCE);
    }

    /** Smooth through a point rather than a corner: the slope either side of it is the same. */
    @Test
    public void aCurveIsSmoothThroughItsPoints() {
        ToneCurve curve = new ToneCurve.Builder().setMaster(0, 0, 0.5f, 0.7f, 1, 1).build();
        float h = 1e-3f;
        float below = (curve.apply(ToneCurve.RED, 0.5f) - curve.apply(ToneCurve.RED, 0.5f - h))
                / h;
        float above = (curve.apply(ToneCurve.RED, 0.5f + h) - curve.apply(ToneCurve.RED, 0.5f))
                / h;
        assertEquals(below, above, 0.01f);
    }

    /** The brightness curve comes first, then the channel's own, as a Curves panel shows. */
    @Test
    public void theBrightnessCurveComesBeforeTheChannelCurve() {
        // Brightness halves everything; red is lifted to 0.2 + 0.8x.
        ToneCurve curve = new ToneCurve.Builder()
                .setMaster(0, 0, 1, 0.5f)
                .setRed(0, 0.2f, 1, 1)
                .build();
        // Halved then lifted is 0.4; lifted then halved would be 0.3.
        assertEquals(0.4f, curve.apply(ToneCurve.RED, 0.5f), TOLERANCE);
        assertEquals("green has only the brightness curve",
                0.25f, curve.apply(ToneCurve.GREEN, 0.5f), TOLERANCE);
    }

    @Test
    public void contrastDarkensShadowsAndBrightensHighlightsAboutMidGrey() {
        ToneCurve curve = ToneCurve.contrast(1);
        assertEquals(0.5f, curve.apply(ToneCurve.RED, 0.5f), TOLERANCE);
        assertTrue(curve.apply(ToneCurve.RED, 0.25f) < 0.25f);
        assertTrue(curve.apply(ToneCurve.RED, 0.75f) > 0.75f);
        assertEquals("black and white stay", 0f, curve.apply(ToneCurve.RED, 0f), TOLERANCE);
        assertEquals(1f, curve.apply(ToneCurve.RED, 1f), TOLERANCE);
        assertEquals("none is no change", 0.25f,
                ToneCurve.contrast(0).apply(ToneCurve.RED, 0.25f), TOLERANCE);
    }

    @Test
    public void fadeLiftsBlackAndLowersWhite() {
        ToneCurve curve = ToneCurve.fade(1);
        assertEquals(0.25f, curve.apply(ToneCurve.RED, 0f), TOLERANCE);
        assertEquals(0.95f, curve.apply(ToneCurve.RED, 1f), TOLERANCE);
        assertEquals("none is no change", 0f, ToneCurve.fade(0).apply(ToneCurve.RED, 0f),
                TOLERANCE);
    }

    @Test
    public void pointsThatDoNotMakeACurveAreRefused() {
        ToneCurve.Builder builder = new ToneCurve.Builder();
        assertThrows("one point", IllegalArgumentException.class,
                () -> builder.setMaster(0.5f, 0.5f));
        assertThrows("an odd count", IllegalArgumentException.class,
                () -> builder.setRed(0, 0, 1));
        assertThrows("x not rising", IllegalArgumentException.class,
                () -> builder.setGreen(0, 0, 0.5f, 0.5f, 0.5f, 0.7f, 1, 1));
        assertThrows("out of range", IllegalArgumentException.class,
                () -> builder.setBlue(0, 0, 1, 1.5f));
        assertThrows("not a channel", IllegalArgumentException.class,
                () -> builder.build().apply(3, 0.5f));
    }

    @Test
    public void curvesWithTheSamePointsAreEqual() {
        assertEquals(ToneCurve.contrast(0.5f), ToneCurve.contrast(0.5f));
        assertEquals(ToneCurve.contrast(0.5f).hashCode(), ToneCurve.contrast(0.5f).hashCode());
        assertNotEquals(ToneCurve.contrast(0.5f), ToneCurve.fade(0.5f));
    }
}
