package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.graphics.Matrix;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Where framing analysis puts what a frame holds on the view. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class FramingAnalysisTest {
    private static final int FRAME_WIDTH = 640;
    private static final int FRAME_HEIGHT = 480;
    private static final int VIEW_WIDTH = 1080;
    private static final int VIEW_HEIGHT = 1920;

    @Test
    public void aDocumentInAFrameLandsOnTheViewWhereThePreviewShowsIt() {
        FramingAnalysis analysis = analysis(Suggestion.DOCUMENT, 0);
        // A page in the sensor's frame, which a phone held upright shows turned a quarter.
        float[] corners = {200, 120, 440, 120, 440, 360, 200, 360};

        List<FramingAnalysis.Finding> findings = analysis.analyze(page(corners), FRAME_WIDTH,
                FRAME_HEIGHT, FRAME_WIDTH, 90, false /* mirrored */, null);

        assertEquals(1, findings.size());
        FramingAnalysis.Finding finding = findings.get(0);
        assertEquals(Suggestion.DOCUMENT, finding.kind);
        assertEquals(Suggestion.DOCUMENT_PAGE, finding.documentType);
        assertNull(finding.barcode);
        float[] expected = FramingAnalysis.clockwiseFromTopLeft(onView(corners, 90, false));
        for (int i = 0; i < 8; i++) {
            assertEquals("corner value " + i, expected[i], finding.corners[i], 12f);
        }
    }

    @Test
    public void codesAreLookedForOnlyWhenAskedFor() {
        FramingAnalysis analysis = analysis(Suggestion.DOCUMENT, 0);
        float[] corners = {200, 120, 440, 120, 440, 360, 200, 360};
        boolean[] read = {false};

        analysis.analyze(page(corners), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 90, false, () -> {
            read[0] = true;
            return Collections.emptyList();
        });

        assertTrue("documents only were asked for", !read[0]);
    }

    @Test
    public void aCodesUprightCornersLandOnTheView() {
        FramingAnalysis analysis = analysis(Suggestion.BARCODE, 0);
        // A code in the sensor's frame, and where ML Kit reports it once the frame is upright.
        float[] inFrame = {300, 200, 380, 200, 380, 280, 300, 280};
        float[] upright = {FRAME_HEIGHT - 200, 300, FRAME_HEIGHT - 200, 380,
                FRAME_HEIGHT - 280, 380, FRAME_HEIGHT - 280, 300};
        FramingBarcodes.Found found = new FramingBarcodes.Found(barcode("hello"), upright);

        List<FramingAnalysis.Finding> findings = analysis.analyze(blank(), FRAME_WIDTH,
                FRAME_HEIGHT, FRAME_WIDTH, 90, false, () -> Collections.singletonList(found));

        assertEquals(1, findings.size());
        assertEquals(Suggestion.BARCODE, findings.get(0).kind);
        assertEquals("hello", findings.get(0).barcode.getRawValue());
        assertArrayEquals(FramingAnalysis.clockwiseFromTopLeft(onView(inFrame, 90, false)),
                findings.get(0).corners, 0.01f);
    }

    @Test
    public void aMirroredFramesCodeIsMirroredOnTheViewAndStillGoesClockwise() {
        FramingAnalysis analysis = analysis(Suggestion.BARCODE, 0);
        float[] inFrame = {100, 100, 200, 100, 200, 160, 100, 160};
        float[] upright = toUpright(inFrame, 270);
        FramingBarcodes.Found found = new FramingBarcodes.Found(barcode("front"), upright);

        List<FramingAnalysis.Finding> findings = analysis.analyze(blank(), FRAME_WIDTH,
                FRAME_HEIGHT, FRAME_WIDTH, 270, true /* mirrored */,
                () -> Collections.singletonList(found));

        float[] corners = findings.get(0).corners;
        assertArrayEquals(FramingAnalysis.clockwiseFromTopLeft(onView(inFrame, 270, true)),
                corners, 0.01f);
        assertClockwiseFromTopLeft(corners);
    }

    @Test
    public void uprightPointsGoBackToTheFrameAtEveryTurn() {
        float[] inFrame = {10, 20, 600, 40, 590, 470, 30, 400};
        for (int rotation : new int[] {0, 90, 180, 270}) {
            float[] back = FramingAnalysis.uprightToFrame(toUpright(inFrame, rotation),
                    FRAME_WIDTH, FRAME_HEIGHT, rotation);
            assertArrayEquals("at " + rotation, inFrame, back, 1e-3f);
        }
    }

    @Test
    public void cornersArePutClockwiseFromTheTopLeft() {
        // Counter-clockwise, as a mirror leaves them, starting anywhere.
        float[] mirrored = {300, 300, 300, 100, 100, 100, 100, 300};
        assertArrayEquals(new float[] {100, 100, 300, 100, 300, 300, 100, 300},
                FramingAnalysis.clockwiseFromTopLeft(mirrored), 0f);
    }

    @Test
    public void aFrameWithNothingInItHasNoFindings() {
        FramingAnalysis analysis = analysis(Suggestion.BARCODE | Suggestion.DOCUMENT, 0);
        assertTrue(analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 90, false,
                Collections::emptyList).isEmpty());
    }

    private static FramingAnalysis analysis(int kinds, int displayRotation) {
        CameraView view = mock(CameraView.class);
        when(view.getWidth()).thenReturn(VIEW_WIDTH);
        when(view.getHeight()).thenReturn(VIEW_HEIGHT);
        when(view.getDisplayRotation()).thenReturn(displayRotation);
        FramingAnalysis analysis = new FramingAnalysis(view, mock(ICameraModule.class), kinds,
                null, findings -> {});
        analysis.refreshGeometry();
        return analysis;
    }

    private static float[] onView(float[] inFrame, int rotation, boolean mirrored) {
        float[] points = inFrame.clone();
        Matrix matrix = SubjectTracking.frameToView(
                new SubjectTracking.FrameShape(FRAME_WIDTH, FRAME_HEIGHT, rotation, mirrored),
                new SubjectTracking.Geometry(VIEW_WIDTH, VIEW_HEIGHT, 0));
        matrix.mapPoints(points);
        return points;
    }

    /** Points in the frame as they are once it is turned upright, as ML Kit reports them. */
    private static float[] toUpright(float[] inFrame, int rotation) {
        float[] upright = new float[inFrame.length];
        for (int i = 0; i < inFrame.length; i += 2) {
            float x = inFrame[i];
            float y = inFrame[i + 1];
            switch (rotation) {
                case 90:
                    upright[i] = FRAME_HEIGHT - y;
                    upright[i + 1] = x;
                    break;
                case 180:
                    upright[i] = FRAME_WIDTH - x;
                    upright[i + 1] = FRAME_HEIGHT - y;
                    break;
                case 270:
                    upright[i] = y;
                    upright[i + 1] = FRAME_WIDTH - x;
                    break;
                default:
                    upright[i] = x;
                    upright[i + 1] = y;
            }
        }
        return upright;
    }

    private static void assertClockwiseFromTopLeft(float[] corners) {
        double area = 0;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            area += corners[i * 2] * corners[j * 2 + 1] - corners[j * 2] * corners[i * 2 + 1];
        }
        // With y running down, a clockwise turn on screen has a positive signed area.
        assertTrue("clockwise: " + area, area > 0);
        for (int i = 1; i < 4; i++) {
            assertTrue(corners[0] + corners[1] <= corners[i * 2] + corners[i * 2 + 1]);
        }
    }

    private static Barcode barcode(String value) {
        com.google.mlkit.vision.barcode.common.Barcode mlKit =
                mock(com.google.mlkit.vision.barcode.common.Barcode.class);
        when(mlKit.getRawValue()).thenReturn(value);
        when(mlKit.getFormat()).thenReturn(Barcode.Format.QR_CODE);
        return new Barcode(mlKit);
    }

    /** A grey frame. */
    private static ByteBuffer blank() {
        byte[] luma = new byte[FRAME_WIDTH * FRAME_HEIGHT];
        Arrays.fill(luma, (byte) 100);
        return ByteBuffer.wrap(luma);
    }

    /** A dark frame with a bright axis-aligned page at these corners, which must be a box. */
    private static ByteBuffer page(float[] corners) {
        byte[] luma = new byte[FRAME_WIDTH * FRAME_HEIGHT];
        for (int y = 0; y < FRAME_HEIGHT; y++) {
            for (int x = 0; x < FRAME_WIDTH; x++) {
                boolean inside = x >= corners[0] && x < corners[2] && y >= corners[1]
                        && y < corners[5];
                luma[y * FRAME_WIDTH + x] = (byte) (inside ? 230 : 40);
            }
        }
        return ByteBuffer.wrap(luma);
    }
}
