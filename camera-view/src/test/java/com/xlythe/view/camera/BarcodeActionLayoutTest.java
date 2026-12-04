package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.RectF;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class BarcodeActionLayoutTest {
    /** A button's diameter, the space between two, and between them and the code. */
    private static final float SIZE = 40;
    private static final float GAP = 12;
    private static final float MARGIN = 16;
    /** A phone held upright, less a 16 px margin. */
    private static final RectF PORTRAIT = new RectF(16, 16, 1064, 1904);
    /** The same phone on its side. */
    private static final RectF LANDSCAPE = new RectF(16, 16, 1904, 1064);

    @Test
    public void aRowAboveTheCodeCentredOnItAsATextSelectionsToolbarGoes() {
        float[] out = new float[6];

        int side = BarcodeActionLayout.place(new RectF(216, 636, 864, 1284), PORTRAIT, 3, SIZE,
                GAP, MARGIN, false, out);

        assertEquals(BarcodeActionLayout.ABOVE, side);
        // 636 less the margin and half a button; 144 across, about the code's middle at 540.
        assertArrayEquals(new float[] {488, 600, 540, 600, 592, 600}, out, 0.01f);
    }

    @Test
    public void belowWhenThereIsNoRoomAbove() {
        float[] out = new float[4];

        int side = BarcodeActionLayout.place(new RectF(216, 40, 864, 688), PORTRAIT, 2, SIZE,
                GAP, MARGIN, false, out);

        assertEquals(BarcodeActionLayout.BELOW, side);
        assertArrayEquals(new float[] {514, 724, 566, 724}, out, 0.01f);
    }

    @Test
    public void justRoomAboveIsRoomAbove() {
        float[] out = new float[2];
        // The button's top lands on the safe area's: 72 less 16 less 40.
        int side = BarcodeActionLayout.place(new RectF(400, 72, 600, 272), PORTRAIT, 1, SIZE, GAP,
                MARGIN, false, out);

        assertEquals(BarcodeActionLayout.ABOVE, side);
        assertEquals(36, out[1], 0.01f);
    }

    @Test
    public void theRowSlidesToStayOnScreenBesideACodeNearAnEdge() {
        float[] out = new float[6];

        BarcodeActionLayout.place(new RectF(-100, 900, 100, 1100), PORTRAIT, 3, SIZE, GAP,
                MARGIN, false, out);

        assertEquals("its first button's left on the safe area's", 16, out[0] - SIZE / 2, 0.01f);
        assertEquals(36 + 2 * (SIZE + GAP), out[4], 0.01f);

        BarcodeActionLayout.place(new RectF(1000, 900, 1200, 1100), PORTRAIT, 3, SIZE, GAP,
                MARGIN, false, out);

        assertEquals("its last button's right on the safe area's", 1064, out[4] + SIZE / 2,
                0.01f);
    }

    @Test
    public void theButtonsFollowTheCode() {
        float[] before = new float[4];
        float[] after = new float[4];

        BarcodeActionLayout.place(new RectF(300, 800, 500, 1000), PORTRAIT, 2, SIZE, GAP, MARGIN,
                false, before);
        BarcodeActionLayout.place(new RectF(330, 780, 530, 980), PORTRAIT, 2, SIZE, GAP, MARGIN,
                false, after);

        for (int i = 0; i < 2; i++) {
            assertEquals(30, after[i * 2] - before[i * 2], 0.01f);
            assertEquals(-20, after[i * 2 + 1] - before[i * 2 + 1], 0.01f);
        }
    }

    @Test
    public void rightToLeftTheFirstButtonIsOnTheRight() {
        float[] out = new float[6];

        BarcodeActionLayout.place(new RectF(216, 636, 864, 1284), PORTRAIT, 3, SIZE, GAP, MARGIN,
                true, out);

        assertArrayEquals(new float[] {592, 600, 540, 600, 488, 600}, out, 0.01f);
    }

    @Test
    public void aColumnAtTheCodesEndWhenThereIsNoRoomAboveOrBelow() {
        // A code filling the height of a phone on its side.
        RectF code = new RectF(700, 30, 1200, 1050);
        float[] out = new float[6];

        int side = BarcodeActionLayout.place(code, LANDSCAPE, 3, SIZE, GAP, MARGIN, false, out);

        assertEquals(BarcodeActionLayout.END, side);
        // To its right, 1200 plus the margin and half a button; centred on its middle at 540.
        assertArrayEquals(new float[] {1236, 488, 1236, 540, 1236, 592}, out, 0.01f);

        side = BarcodeActionLayout.place(code, LANDSCAPE, 3, SIZE, GAP, MARGIN, true, out);

        assertEquals("right to left, the end is on the left", BarcodeActionLayout.END, side);
        assertEquals(664, out[0], 0.01f);
    }

    @Test
    public void aColumnAtItsStartWhenTheEndHasNoRoom() {
        RectF code = new RectF(1300, 30, 1880, 1050);
        float[] out = new float[4];

        int side = BarcodeActionLayout.place(code, LANDSCAPE, 2, SIZE, GAP, MARGIN, false, out);

        assertEquals(BarcodeActionLayout.START, side);
        assertEquals(1264, out[0], 0.01f);
    }

    @Test
    public void overTheCodesLowerEdgeWhenThereIsNoRoomBesideIt() {
        // A code filling the whole screen.
        RectF code = new RectF(0, 0, 1080, 1920);
        float[] out = new float[4];

        int side = BarcodeActionLayout.place(code, PORTRAIT, 2, SIZE, GAP, MARGIN, false, out);

        assertEquals(BarcodeActionLayout.OVER, side);
        // Inside its lower edge by the margin, which is also as low as the safe area allows.
        assertEquals(1920 - MARGIN - SIZE / 2, out[1], 0.01f);
        assertEquals(PORTRAIT.bottom, out[1] + SIZE / 2, 0.01f);
    }

    @Test
    public void everyButtonStaysInsideTheSafeAreaWhereverTheCodeIs() {
        float[] out = new float[10];
        for (RectF safe : new RectF[] {PORTRAIT, LANDSCAPE}) {
            for (float x = -400; x <= safe.right + 400; x += 97) {
                for (float y = -400; y <= safe.bottom + 400; y += 89) {
                    for (float size : new float[] {60, 300, 900}) {
                        RectF code = new RectF(x, y, x + size, y + size);
                        int count = Math.min(5, BarcodeActionLayout.fit(safe.width(), SIZE, GAP));
                        int side = BarcodeActionLayout.place(code, safe, count, SIZE, GAP, MARGIN,
                                false, out);
                        for (int i = 0; i < count; i++) {
                            String at = "button " + i + " beside " + code + " on side " + side;
                            assertTrue(at, out[i * 2] - SIZE / 2 >= safe.left - 0.01f);
                            assertTrue(at, out[i * 2] + SIZE / 2 <= safe.right + 0.01f);
                            assertTrue(at, out[i * 2 + 1] - SIZE / 2 >= safe.top - 0.01f);
                            assertTrue(at, out[i * 2 + 1] + SIZE / 2 <= safe.bottom + 0.01f);
                            if (side != BarcodeActionLayout.OVER) {
                                assertTrue("clear of the code: " + at, !RectF.intersects(code,
                                        new RectF(out[i * 2] - SIZE / 2, out[i * 2 + 1] - SIZE / 2,
                                                out[i * 2] + SIZE / 2,
                                                out[i * 2 + 1] + SIZE / 2)));
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    public void fitCountsTheButtonsALineHoldsWithGapsBetweenThem() {
        assertEquals(0, BarcodeActionLayout.fit(39, SIZE, GAP));
        assertEquals(1, BarcodeActionLayout.fit(40, SIZE, GAP));
        assertEquals(1, BarcodeActionLayout.fit(91, SIZE, GAP));
        assertEquals(2, BarcodeActionLayout.fit(92, SIZE, GAP));
        assertEquals(20, BarcodeActionLayout.fit(1048, SIZE, GAP));
    }
}
