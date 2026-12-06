package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;

import com.xlythe.view.camera.edit.DocumentDetector;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.nio.ByteBuffer;
import java.util.Random;

/** Pages, receipts and cards found in camera frames, as a phone held over them sees them. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 37)
public class DocumentFinderTest {
    /** A frame's size as framing analysis asks for it. */
    private static final int WIDTH = 640;
    private static final int HEIGHT = 480;

    /** A row stride wider than the frame, as camera buffers often have. */
    private static final int ROW_STRIDE = 704;

    @Test
    public void aPageInTheFrameIsFoundByItsCornersInFramePixels() {
        float[] corners = {150, 60, 470, 90, 500, 430, 120, 400};
        Bitmap frame = photographed(paper(420, 594, Color.WHITE), corners, 0xFF303030);

        DocumentFinder.Document document = new DocumentFinder().find(
                luma(frame, ROW_STRIDE), WIDTH, HEIGHT, ROW_STRIDE);

        assertNotNull(document);
        assertEquals(DocumentFinder.PAGE, document.shape);
        for (int i = 0; i < 8; i++) {
            assertEquals("corner value " + i, corners[i], document.corners[i], 8f);
        }
        assertTrue("confidence " + document.confidence, document.confidence > 0.7f);
    }

    @Test
    public void aLongNarrowSlipIsAReceipt() {
        float[] corners = {270, 40, 370, 40, 370, 440, 270, 440};
        Bitmap frame = photographed(paper(160, 640, Color.WHITE), corners, 0xFF282828);

        DocumentFinder.Document document = new DocumentFinder().find(
                luma(frame, WIDTH), WIDTH, HEIGHT, WIDTH);

        assertNotNull(document);
        assertEquals(DocumentFinder.RECEIPT, document.shape);
    }

    @Test
    public void aCardInACardsProportionsIsACard() {
        // An ID card, 85.6 by 54 mm, a little turned.
        float[] corners = {180, 140, 452, 128, 458, 300, 186, 312};
        Bitmap frame = photographed(paper(428, 270, Color.WHITE), corners, 0xFF2A2A2A);

        DocumentFinder.Document document = new DocumentFinder().find(
                luma(frame, WIDTH), WIDTH, HEIGHT, WIDTH);

        assertNotNull(document);
        assertEquals(DocumentFinder.CARD, document.shape);
    }

    @Test
    public void aDarkCardOnALightTableIsFoundToo() {
        float[] corners = {200, 150, 440, 150, 440, 300, 200, 300};
        Bitmap frame = photographed(paper(428, 270, 0xFF1B3A6B), corners, 0xFFE8E4DC);

        DocumentFinder.Document document = new DocumentFinder().find(
                luma(frame, WIDTH), WIDTH, HEIGHT, WIDTH);

        assertNotNull(document);
        assertEquals(DocumentFinder.CARD, document.shape);
        for (int i = 0; i < 8; i++) {
            assertEquals("corner value " + i, corners[i], document.corners[i], 8f);
        }
    }

    @Test
    public void aSceneWithNoPageHasNone() {
        Bitmap frame = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Random random = new Random(3);
        int[] pixels = new int[WIDTH * HEIGHT];
        for (int i = 0; i < pixels.length; i++) {
            int value = 90 + random.nextInt(60);
            pixels[i] = Color.rgb(value, value, value);
        }
        frame.setPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT);

        assertNull(new DocumentFinder().find(luma(frame, WIDTH), WIDTH, HEIGHT, WIDTH));
    }

    @Test
    public void aPageRunningOutOfTheFrameIsNotOffered() {
        float[] corners = {-40, 60, 470, 90, 500, 430, -60, 400};
        Bitmap frame = photographed(paper(420, 594, Color.WHITE), corners, 0xFF303030);

        assertNull(new DocumentFinder().find(luma(frame, WIDTH), WIDTH, HEIGHT, WIDTH));
    }

    @Test
    public void aPreviewCallbacksNv21FrameIsReadAsItsPlaneIs() {
        float[] corners = {150, 60, 470, 90, 500, 430, 120, 400};
        Bitmap frame = photographed(paper(420, 594, Color.WHITE), corners, 0xFF303030);
        ByteBuffer plane = luma(frame, WIDTH);
        byte[] nv21 = new byte[WIDTH * HEIGHT * 3 / 2];
        plane.get(nv21, 0, WIDTH * HEIGHT);
        for (int i = WIDTH * HEIGHT; i < nv21.length; i++) {
            nv21[i] = (byte) 128;
        }

        DocumentFinder finder = new DocumentFinder();
        DocumentFinder.Document fromNv21 = finder.findInNv21(nv21, WIDTH, HEIGHT);
        DocumentFinder.Document fromPlane = finder.find(
                luma(frame, ROW_STRIDE), WIDTH, HEIGHT, ROW_STRIDE);

        assertNotNull(fromNv21);
        assertNotNull(fromPlane);
        for (int i = 0; i < 8; i++) {
            assertEquals("corner value " + i, fromPlane.corners[i], fromNv21.corners[i], 0.01f);
        }
    }

    @Test
    public void readingAFrameMovesNothingInTheCamerasBuffer() {
        float[] corners = {150, 60, 470, 90, 500, 430, 120, 400};
        ByteBuffer plane = luma(photographed(paper(420, 594, Color.WHITE), corners, 0xFF303030),
                ROW_STRIDE);
        plane.position(5);

        new DocumentFinder().find(plane, WIDTH, HEIGHT, ROW_STRIDE);

        assertEquals(5, plane.position());
    }

    @Test
    public void framesOfDifferentSizesShareOneFinder() {
        DocumentFinder finder = new DocumentFinder();
        float[] small = {60, 30, 260, 30, 260, 210, 60, 210};
        Bitmap smallFrame = photographed(paper(400, 360, Color.WHITE), small, 0xFF303030,
                320, 240);
        float[] large = {150, 60, 470, 90, 500, 430, 120, 400};
        Bitmap largeFrame = photographed(paper(420, 594, Color.WHITE), large, 0xFF303030);

        DocumentFinder.Document first = finder.find(luma(smallFrame, 320), 320, 240, 320);
        DocumentFinder.Document second = finder.find(
                luma(largeFrame, ROW_STRIDE), WIDTH, HEIGHT, ROW_STRIDE);

        assertNotNull(first);
        assertNotNull(second);
        assertEquals(small[4], first.corners[4], 6f);
        assertEquals(large[4], second.corners[4], 8f);
    }

    @Test
    public void aFrameTooSmallToReadHasNone() {
        byte[] tiny = new byte[20 * 10];
        assertNull(new DocumentFinder().find(ByteBuffer.wrap(tiny), 20, 10, 20));
    }

    @Test
    public void paperIsAPageAndCardsAndReceiptsGoByTheirProportions() {
        assertEquals(DocumentFinder.PAGE, DocumentFinder.shapeOf(1.414f));
        assertEquals(DocumentFinder.PAGE, DocumentFinder.shapeOf(1.294f));
        assertEquals(DocumentFinder.CARD, DocumentFinder.shapeOf(1.586f));
        assertEquals(DocumentFinder.CARD, DocumentFinder.shapeOf(1.75f));
        assertEquals(DocumentFinder.RECEIPT, DocumentFinder.shapeOf(3f));
    }

    @Test
    public void aPageSeenAtAnAngleKeepsItsProportionsRoughly() {
        // An A4 page, its top edge further away and so shorter.
        float[] tilted = {130, 50, 330, 50, 360, 330, 100, 330};
        float aspect = DocumentFinder.aspect(tilted);
        assertEquals(1.24f, aspect, 0.05f);
        assertEquals(DocumentFinder.PAGE, DocumentFinder.shapeOf(aspect));
        // Turned on its side, it is still the same shape.
        float[] sideways = {50, 130, 330, 130, 330, 330, 50, 330};
        assertEquals(1.4f, DocumentFinder.aspect(sideways), 0.01f);
    }

    @Test
    public void confidenceGrowsWithHowCleanlyThePageStandsOut() {
        assertEquals(1f, DocumentFinder.confidence(1f, 0.6f), 1e-6f);
        assertEquals(0f, DocumentFinder.confidence(0.85f, 0f), 1e-6f);
        assertTrue(DocumentFinder.confidence(0.95f, 0.2f)
                < DocumentFinder.confidence(0.95f, 0.4f));
        assertTrue(DocumentFinder.confidence(0.9f, 0.4f)
                < DocumentFinder.confidence(0.99f, 0.4f));
    }

    @Test
    public void aGreyPageOnAGreyTableIsLessSureThanWhiteOnBlack() {
        float[] corners = {150, 60, 470, 90, 500, 430, 120, 400};
        DocumentFinder finder = new DocumentFinder();
        DocumentFinder.Document clean = finder.find(luma(photographed(
                paper(420, 594, Color.WHITE), corners, 0xFF202020), WIDTH), WIDTH, HEIGHT, WIDTH);
        DocumentFinder.Document faint = finder.find(luma(photographed(
                paper(420, 594, 0xFFB0B0B0), corners, 0xFF808080), WIDTH), WIDTH, HEIGHT, WIDTH);

        assertNotNull(clean);
        assertNotNull(faint);
        assertTrue(faint.confidence + " < " + clean.confidence,
                faint.confidence < clean.confidence);
    }

    @Test
    public void theDetectorSaysHowFullyAndHowClearlyAPageStandsOut() {
        int width = 200;
        int height = 150;
        int[] luma = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                boolean page = x >= 50 && x < 150 && y >= 30 && y < 120;
                luma[y * width + x] = page ? 230 : 40;
            }
        }

        DocumentDetector.Page page = DocumentDetector.find(luma, width, height);

        assertNotNull(page);
        assertTrue("fill " + page.fill, page.fill > 0.98f);
        assertEquals((230 - 40) / 255f, page.contrast, 0.01f);
        assertEquals(0.25f, page.corners[0], 0.01f);
        assertEquals(0.2f, page.corners[1], 0.01f);
        assertEquals(0.75f, page.corners[4], 0.01f);
        assertEquals(0.8f, page.corners[5], 0.01f);
    }

    /** Paper of one shade, with rows of darker text across it. */
    private static Bitmap paper(int width, int height, int colour) {
        Bitmap paper = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(paper);
        canvas.drawColor(colour);
        Paint ink = new Paint();
        ink.setColor(Color.rgb(Color.red(colour) / 4, Color.green(colour) / 4,
                Color.blue(colour) / 4));
        Random random = new Random(11);
        float line = Math.max(4, height / 30f);
        for (float y = height * 0.15f; y < height * 0.85f; y += line * 1.7f) {
            float x = width * 0.1f;
            while (x < width * 0.9f) {
                float word = line * (1 + random.nextInt(4));
                canvas.drawRect(x, y, Math.min(width * 0.9f, x + word), y + line * 0.6f, ink);
                x += word + line * 0.6f;
            }
        }
        return paper;
    }

    /** A frame of the framing size with paper lying in it at these corners. */
    private static Bitmap photographed(Bitmap paper, float[] corners, int background) {
        return photographed(paper, corners, background, WIDTH, HEIGHT);
    }

    /** A frame with paper lying in it at these corners, clockwise from its top left. */
    private static Bitmap photographed(Bitmap paper, float[] corners, int background,
            int width, int height) {
        Bitmap frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(frame);
        canvas.drawColor(background);
        Matrix matrix = new Matrix();
        float w = paper.getWidth();
        float h = paper.getHeight();
        matrix.setPolyToPoly(new float[] {0, 0, w, 0, w, h, 0, h}, 0, corners, 0, 4);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        canvas.drawBitmap(paper, matrix, paint);
        return frame;
    }

    /** A frame's brightness as a camera's first YUV plane holds it, rows this far apart. */
    private static ByteBuffer luma(Bitmap frame, int rowStride) {
        int width = frame.getWidth();
        int height = frame.getHeight();
        int[] pixels = new int[width * height];
        frame.getPixels(pixels, 0, width, 0, 0, width, height);
        // The last row is no longer than the frame, as a camera's plane ends.
        byte[] plane = new byte[rowStride * (height - 1) + width];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int c = pixels[y * width + x];
                plane[y * rowStride + x] = (byte) ((Color.red(c) * 299 + Color.green(c) * 587
                        + Color.blue(c) * 114) / 1000);
            }
        }
        return ByteBuffer.wrap(plane);
    }
}
