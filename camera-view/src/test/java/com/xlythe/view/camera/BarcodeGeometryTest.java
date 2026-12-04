package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Matrix;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.nio.ByteBuffer;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class BarcodeGeometryTest {
    /** A frame as a camera writes it, landscape. */
    private static final int RAW_WIDTH = 640;
    private static final int RAW_HEIGHT = 480;

    @Test
    public void uprightCornersGoBackToWhereTheCameraWroteThem() {
        float[] raw = {100, 50, 300, 70, 280, 260, 90, 240};
        for (int rotation : new int[] {0, 90, 180, 270}) {
            // Turn the frame upright the way ML Kit does, independently of the code under test.
            Matrix upright = new Matrix();
            upright.postRotate(rotation);
            float[] corner = {RAW_WIDTH, RAW_HEIGHT};
            float[] origin = {0, 0};
            float[] size = corner.clone();
            upright.mapPoints(size);
            upright.mapPoints(origin);
            upright.postTranslate(-Math.min(origin[0], size[0]), -Math.min(origin[1], size[1]));
            float[] points = raw.clone();
            upright.mapPoints(points);

            BarcodeGeometry.uprightToRaw(points, 4, RAW_WIDTH, RAW_HEIGHT, rotation);

            assertArrayEquals("at " + rotation, raw, points, 0.01f);
        }
    }

    @Test
    public void paddingKeepsTheMiddleAndGrowsEachSide() {
        float[] quad = {0, 0, 100, 0, 100, 100, 0, 100};

        BarcodeGeometry.pad(quad, 0.1f);

        assertArrayEquals(new float[] {-10, -10, 110, -10, 110, 110, -10, 110}, quad, 0.001f);
    }

    @Test
    public void aCodesLiftedPixelsAreAboutTheFramesOwn() {
        assertArrayEquals(new int[] {200, 100}, BarcodeGeometry.liftSize(200, 100));
        assertArrayEquals("no larger than the most",
                new int[] {BarcodeGeometry.MAX_LIFT, BarcodeGeometry.MAX_LIFT / 2},
                BarcodeGeometry.liftSize(2000, 1000));
        assertArrayEquals("no smaller than the fewest",
                new int[] {BarcodeGeometry.MIN_LIFT, BarcodeGeometry.MIN_LIFT},
                BarcodeGeometry.liftSize(4, 4));
    }

    @Test
    public void theSquaresCornersLandOnTheCodesAndItsMiddleWhereTheDiagonalsCross() {
        // Seen in perspective: the far side is shorter.
        float[] quad = {40, 20, 160, 30, 190, 170, 10, 150};
        double[] map = new double[8];
        BarcodeGeometry.squareToQuad(quad, map);
        float[] at = new float[2];

        float[][] unit = {{0, 0}, {1, 0}, {1, 1}, {0, 1}};
        for (int i = 0; i < 4; i++) {
            BarcodeGeometry.map(map, unit[i][0], unit[i][1], at, 0);
            assertEquals(quad[i * 2], at[0], 0.01f);
            assertEquals(quad[i * 2 + 1], at[1], 0.01f);
        }
        BarcodeGeometry.map(map, 0.5f, 0.5f, at, 0);
        float[] crossing = crossing(quad);
        assertEquals("perspective puts the middle where the diagonals cross",
                crossing[0], at[0], 0.01f);
        assertEquals(crossing[1], at[1], 0.01f);
    }

    @Test
    public void aCodeIsCutOutSquaredUpFromItsOwnTopLeft() {
        // A 100 by 100 frame with a code lying on its side: its own top left is at the frame's
        // top right, and its own top runs down the frame.
        int size = 100;
        float[] quad = {80, 20, 80, 80, 20, 80, 20, 20};
        byte[] luma = new byte[size * size];
        // Only the code's own top left quarter is white.
        for (int y = 20; y < 50; y++) {
            for (int x = 50; x < 80; x++) {
                luma[y * size + x] = (byte) 255;
            }
        }
        byte[] chroma = new byte[(size / 2) * (size / 2)];
        java.util.Arrays.fill(chroma, (byte) 128);
        int[] out = new int[10 * 10];

        BarcodeGeometry.cut(ByteBuffer.wrap(luma), size, 1, ByteBuffer.wrap(chroma),
                ByteBuffer.wrap(chroma), size / 2, 1, size, size, quad, 10, 10, out);

        for (int row = 0; row < 10; row++) {
            for (int column = 0; column < 10; column++) {
                boolean white = row < 5 && column < 5;
                assertEquals("at " + column + ", " + row, white ? 0xFFFFFFFF : 0xFF000000,
                        out[row * 10 + column]);
            }
        }
    }

    @Test
    public void colourComesThroughTheChromaPlanes() {
        byte[] luma = new byte[4 * 4];
        java.util.Arrays.fill(luma, (byte) 76);
        byte[] cb = new byte[2 * 2];
        byte[] cr = new byte[2 * 2];
        // Pure red, in full-range BT.601.
        java.util.Arrays.fill(cb, (byte) 85);
        java.util.Arrays.fill(cr, (byte) 255);
        int[] out = new int[1];

        BarcodeGeometry.cut(ByteBuffer.wrap(luma), 4, 1, ByteBuffer.wrap(cb), ByteBuffer.wrap(cr),
                2, 1, 4, 4, new float[] {0, 0, 4, 0, 4, 4, 0, 4}, 1, 1, out);

        assertTrue("red: " + Integer.toHexString(out[0]), ((out[0] >> 16) & 0xFF) > 240);
        assertTrue("not green: " + Integer.toHexString(out[0]), ((out[0] >> 8) & 0xFF) < 16);
    }

    @Test
    public void unliftedACodeIsWhereItSitsAndLiftedItIsTheCardSquaredUp() {
        float[] scene = {40, 20, 160, 30, 190, 170, 10, 150};
        float[] out = new float[8];

        BarcodeGeometry.lift(scene, 0f, 500, 900, 600, 600, out);
        assertArrayEquals(scene, out, 0.01f);

        BarcodeGeometry.lift(scene, 1f, 500, 900, 600, 600, out);
        assertArrayEquals(new float[] {200, 600, 800, 600, 800, 1200, 200, 1200}, out, 0.01f);
    }

    @Test
    public void aCodeOnItsSideTurnsTheShortWayUpright() {
        // Turned a quarter clockwise: its own top runs down the screen.
        float[] scene = {200, 0, 200, 200, 0, 200, 0, 0};
        float[] half = new float[8];

        BarcodeGeometry.lift(scene, 0.5f, 100, 100, 200, 200, half);

        // Half way, it has turned an eighth of the way back, so its own top runs down and to the
        // right at 45 degrees, rather than the long way round through upside down.
        double top = Math.toDegrees(Math.atan2(half[3] - half[1], half[2] - half[0]));
        assertEquals(45, top, 0.5);
    }

    @Test
    public void aMirroredCodeLiftsToBeReadAsPrinted() {
        // As a front lens shows it: its corners run anticlockwise.
        float[] scene = {200, 0, 0, 0, 0, 200, 200, 200};
        assertTrue(BarcodeGeometry.isMirrored(scene));
        float[] out = new float[8];

        BarcodeGeometry.lift(scene, 1f, 100, 100, 200, 200, out);

        assertFalse(BarcodeGeometry.isMirrored(out));
        assertArrayEquals(new float[] {0, 0, 200, 0, 200, 200, 0, 200}, out, 0.01f);
    }

    @Test
    public void bracketsSitOnTheCornersWithArmsHeldToTheirLimits() {
        float[] quad = {0, 0, 400, 0, 400, 400, 0, 400};
        float[] points = new float[BarcodeGeometry.BRACKET_POINTS * 4 * 2];

        int count = BarcodeGeometry.brackets(quad, 0.22f, 12f, 32f, 1f, 4f, points, 0);

        assertEquals(4 * BarcodeGeometry.BRACKET_POINTS, count);
        // The top left bracket starts on the left side, 32 down (88 held to 32), and ends on the
        // top side, 32 along.
        assertEquals(0f, points[0], 0.01f);
        assertEquals(32f, points[1], 0.01f);
        int last = (BarcodeGeometry.BRACKET_POINTS - 1) * 2;
        assertEquals(32f, points[last], 0.01f);
        assertEquals(0f, points[last + 1], 0.01f);
        // Its bend passes close to the corner, within its radius.
        int bend = (3 + 2) * 2;
        assertTrue(Math.hypot(points[bend], points[bend + 1]) < 4f);
    }

    @Test
    public void armsHalfWayAlongEachSideMeetAsTheWholeOutline() {
        float[] quad = {0, 0, 400, 0, 400, 300, 0, 300};
        float[] points = new float[BarcodeGeometry.BRACKET_POINTS * 4 * 2];

        BarcodeGeometry.brackets(quad, 0.5f, 12f, 32f, 0f, 12f, points, 0);

        for (int corner = 0; corner < 4; corner++) {
            int end = (corner * BarcodeGeometry.BRACKET_POINTS
                    + BarcodeGeometry.BRACKET_POINTS - 1) * 2;
            int next = ((corner + 1) % 4) * BarcodeGeometry.BRACKET_POINTS * 2;
            assertEquals("corner " + corner, points[next], points[end], 0.01f);
            assertEquals(points[next + 1], points[end + 1], 0.01f);
        }
    }

    @Test
    public void aTapIsOnACodeInsideItAndBesideItOutside() {
        float[] quad = {0, 0, 100, 0, 100, 100, 0, 100};
        float[] mirrored = {100, 0, 0, 0, 0, 100, 100, 100};

        assertEquals(0f, BarcodeGeometry.distanceOutside(quad, 50, 50), 0f);
        assertEquals(0f, BarcodeGeometry.distanceOutside(mirrored, 50, 50), 0f);
        assertEquals(20f, BarcodeGeometry.distanceOutside(quad, 120, 50), 0.01f);
        assertEquals(20f, BarcodeGeometry.distanceOutside(mirrored, 50, -20), 0.01f);
    }

    /** Where a quad's diagonals cross. */
    private static float[] crossing(float[] q) {
        float x1 = q[0];
        float y1 = q[1];
        float x2 = q[4];
        float y2 = q[5];
        float x3 = q[2];
        float y3 = q[3];
        float x4 = q[6];
        float y4 = q[7];
        float den = (x1 - x2) * (y3 - y4) - (y1 - y2) * (x3 - x4);
        float a = x1 * y2 - y1 * x2;
        float b = x3 * y4 - y3 * x4;
        return new float[] {
                (a * (x3 - x4) - (x1 - x2) * b) / den, (a * (y3 - y4) - (y1 - y2) * b) / den};
    }
}
