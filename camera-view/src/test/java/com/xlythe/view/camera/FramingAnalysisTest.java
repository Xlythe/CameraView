package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.graphics.Matrix;

import com.xlythe.view.camera.text.RecognizedText;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Where framing analysis puts what a frame holds on the view, and when it reads text. */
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
        FramingAnalysis.Code found = new FramingAnalysis.Code(barcode("hello"), upright);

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
        FramingAnalysis.Code found = new FramingAnalysis.Code(barcode("front"), upright);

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

    @Test
    public void textOnAPageLandsOnTheViewWhereThePreviewShowsIt() {
        FramingAnalysis analysis = analysis(Suggestion.DOCUMENT | Suggestion.TEXT, 0);
        float[] corners = {200, 120, 440, 120, 440, 360, 200, 360};
        // A line on the page in the sensor's frame, and where ML Kit reports it upright.
        float[] inFrame = {300, 180, 340, 180, 340, 300, 300, 300};
        RecognizedText upright = text(toUpright(inFrame, 90), "Hello page");

        List<FramingAnalysis.Finding> findings = analysis.analyze(page(corners), FRAME_WIDTH,
                FRAME_HEIGHT, FRAME_WIDTH, 90, false, null, () -> upright);

        assertEquals(2, findings.size());
        assertEquals(Suggestion.DOCUMENT, findings.get(0).kind);
        FramingAnalysis.Finding text = findings.get(1);
        assertEquals(Suggestion.TEXT, text.kind);
        assertEquals(Suggestion.DOCUMENT_PAGE, text.documentType);
        assertTrue(text.fresh);
        assertEquals("Hello page", text.text.getText());
        // The block's corners as the view shows them, in the order the text reads.
        assertArrayEquals(onView(inFrame, 90, false),
                text.text.getBlocks().get(0).getCornerPoints(), 0.01f);
        assertArrayEquals(FramingAnalysis.clockwiseFromTopLeft(onView(inFrame, 90, false)),
                text.corners, 0.01f);
        assertEquals(0.9f, text.confidence, 1e-6f);
    }

    @Test
    public void besideOtherDetectionsTextIsReadOnlyOffAPage() {
        FramingAnalysis analysis = analysis(Suggestion.BARCODE | Suggestion.TEXT, 0);
        int[] reads = {0};
        FramingAnalysis.Texts texts = () -> {
            reads[0]++;
            return text(new float[] {250, 250, 300, 250, 300, 270, 250, 270}, "on the page");
        };

        assertTrue(analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 0, false,
                Collections::emptyList, texts).isEmpty());
        assertEquals("no page, no read", 0, reads[0]);

        List<FramingAnalysis.Finding> findings = analysis.analyze(
                page(new float[] {200, 120, 440, 120, 440, 360, 200, 360}), FRAME_WIDTH,
                FRAME_HEIGHT, FRAME_WIDTH, 0, false, Collections::emptyList, texts);
        assertEquals(1, reads[0]);
        assertEquals("documents weren't asked for, so only the text is found", 1,
                findings.size());
        assertEquals(Suggestion.TEXT, findings.get(0).kind);
    }

    @Test
    public void textAloneIsReadWherePagesAreNot() {
        FramingAnalysis analysis = analysis(Suggestion.TEXT, 0);

        List<FramingAnalysis.Finding> findings = analysis.analyze(blank(), FRAME_WIDTH,
                FRAME_HEIGHT, FRAME_WIDTH, 0, false, null,
                () -> text(new float[] {10, 10, 200, 10, 200, 40, 10, 40}, "A sign"));

        assertEquals(1, findings.size());
        assertEquals(Suggestion.TEXT, findings.get(0).kind);
        assertEquals(Suggestion.DOCUMENT_NONE, findings.get(0).documentType);
    }

    @Test
    public void textIsReadAtMostOnceASecondAndCarriedBetweenReads() {
        FramingAnalysis analysis = analysis(Suggestion.TEXT, 0);
        int[] reads = {0};
        FramingAnalysis.Texts texts = () -> {
            reads[0]++;
            return text(new float[] {10, 10, 200, 10, 200, 40, 10, 40}, "Read " + reads[0]);
        };
        long half = FramingAnalysis.MIN_TEXT_INTERVAL_MILLIS / 2;

        FramingAnalysis.Finding first = analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT,
                FRAME_WIDTH, 0, false, null, texts).get(0);
        ShadowSystemClock.advanceBy(Duration.ofMillis(half));
        FramingAnalysis.Finding carried = analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT,
                FRAME_WIDTH, 0, false, null, texts).get(0);
        ShadowSystemClock.advanceBy(Duration.ofMillis(half));
        FramingAnalysis.Finding next = analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT,
                FRAME_WIDTH, 0, false, null, texts).get(0);

        assertEquals(2, reads[0]);
        assertTrue(first.fresh);
        assertFalse("half a second later, the last read is carried", carried.fresh);
        assertEquals("Read 1", carried.text.getText());
        assertTrue(next.fresh);
        assertEquals("Read 2", next.text.getText());
    }

    @Test
    public void aCaptureBegunWhileAFrameIsLookedAtHoldsItsTextReadOff() {
        FramingAnalysis analysis = analysis(Suggestion.TEXT, 0);
        int[] reads = {0};
        FramingAnalysis.Texts texts = () -> {
            reads[0]++;
            return text(new float[] {10, 10, 200, 10, 200, 40, 10, 40}, "A sign");
        };

        analysis.hold(AnalysisPacer.MAX_HOLD_MILLIS);
        analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 0, false, null, texts);
        assertEquals("held off while the picture is taken", 0, reads[0]);

        analysis.release();
        analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 0, false, null, texts);
        assertEquals("read once the picture is saved", 1, reads[0]);
    }

    @Test
    public void aSlowReadWaitsTenTimesItsLengthBeforeTheNext() {
        FramingAnalysis analysis = analysis(Suggestion.TEXT, 0);
        int[] reads = {0};
        FramingAnalysis.Texts slow = () -> {
            reads[0]++;
            ShadowSystemClock.advanceBy(Duration.ofMillis(300));
            return text(new float[] {10, 10, 200, 10, 200, 40, 10, 40}, "slow");
        };

        analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 0, false, null, slow);
        ShadowSystemClock.advanceBy(Duration.ofMillis(2500));
        analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 0, false, null, slow);
        assertEquals("300 ms waits 3 s from its start", 1, reads[0]);
        ShadowSystemClock.advanceBy(Duration.ofMillis(300));
        analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 0, false, null, slow);
        assertEquals(2, reads[0]);
    }

    @Test
    public void textBesideThePageIsLeftOut() {
        FramingAnalysis analysis = analysis(Suggestion.DOCUMENT | Suggestion.TEXT, 0);
        float[] corners = {200, 120, 440, 120, 440, 360, 200, 360};
        RecognizedText read = new RecognizedText(Arrays.asList(
                block(new float[] {250, 200, 400, 200, 400, 230, 250, 230}, "On the page"),
                block(new float[] {20, 20, 150, 20, 150, 50, 20, 50}, "A poster behind")));

        List<FramingAnalysis.Finding> findings = analysis.analyze(page(corners), FRAME_WIDTH,
                FRAME_HEIGHT, FRAME_WIDTH, 0, false, null, () -> read);

        assertEquals("On the page", findings.get(1).text.getText());

        ShadowSystemClock.advanceBy(Duration.ofMillis(FramingAnalysis.MIN_TEXT_INTERVAL_MILLIS));
        List<FramingAnalysis.Finding> offThePage = analysis.analyze(page(corners), FRAME_WIDTH,
                FRAME_HEIGHT, FRAME_WIDTH, 0, false, null, () -> text(
                        new float[] {20, 20, 150, 20, 150, 50, 20, 50}, "Behind"));
        assertEquals("only the page", 1, offThePage.size());
        assertEquals(Suggestion.DOCUMENT, offThePage.get(0).kind);
    }

    @Test
    public void textReadOffAPageMovesWithItBetweenReads() {
        FramingAnalysis analysis = analysis(Suggestion.DOCUMENT | Suggestion.TEXT, 0);
        float[] corners = {200, 120, 440, 120, 440, 360, 200, 360};
        float[] line = {250, 200, 400, 200, 400, 230, 250, 230};
        analysis.analyze(page(corners), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 0, false, null,
                () -> text(line, "Moving"));

        float[] moved = corners.clone();
        float[] expected = line.clone();
        for (int i = 0; i < 8; i += 2) {
            moved[i] += 60;
            expected[i] += 60;
        }
        List<FramingAnalysis.Finding> findings = analysis.analyze(page(moved), FRAME_WIDTH,
                FRAME_HEIGHT, FRAME_WIDTH, 0, false, null, () -> {
                    throw new AssertionError("not due yet");
                });

        FramingAnalysis.Finding text = findings.get(1);
        assertFalse(text.fresh);
        // The detector finds the page to within a few of its 256-pixel-wide frame's pixels.
        assertArrayEquals(onView(expected, 0, false),
                text.text.getBlocks().get(0).getCornerPoints(), VIEW_HEIGHT / 256f * 4);
    }

    @Test
    public void textGoesAFewFramesAfterItsPageAndDoesNotComeBackWithIt() {
        FramingAnalysis analysis = analysis(Suggestion.DOCUMENT | Suggestion.TEXT, 0);
        float[] corners = {200, 120, 440, 120, 440, 360, 200, 360};
        analysis.analyze(page(corners), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 0, false, null,
                () -> text(new float[] {250, 200, 400, 200, 400, 230, 250, 230}, "Gone"));
        FramingAnalysis.Texts notDue = () -> {
            throw new AssertionError("not due yet");
        };

        for (int i = 0; i < SuggestionTracker.MISSES_TO_FORGET - 1; i++) {
            assertTrue(analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 0,
                    false, null, notDue).isEmpty());
        }
        assertEquals("back within a frame or two, the text comes with it", 2,
                analysis.analyze(page(corners), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 0,
                        false, null, notDue).size());

        for (int i = 0; i < SuggestionTracker.MISSES_TO_FORGET; i++) {
            analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 0, false, null,
                    notDue);
        }
        List<FramingAnalysis.Finding> back = analysis.analyze(page(corners), FRAME_WIDTH,
                FRAME_HEIGHT, FRAME_WIDTH, 0, false, null, notDue);
        assertEquals("gone longer, it waits for the next read", 1, back.size());
        assertEquals(Suggestion.DOCUMENT, back.get(0).kind);
    }

    @Test
    public void aStickersNetworkComesWithItsText() {
        FramingAnalysis analysis = analysis(Suggestion.TEXT, 0);
        RecognizedText sticker = new RecognizedText(Collections.singletonList(
                block(new float[] {10, 10, 300, 10, 300, 80, 10, 80},
                        "SSID: CameraView-Lab", "Password: framing-2026")));

        FramingAnalysis.Finding text = analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT,
                FRAME_WIDTH, 0, false, null, () -> sticker).get(0);

        assertEquals(new WifiNetwork("CameraView-Lab", "framing-2026"), text.wifi);
    }

    @Test
    public void forgottenTextIsNotCarried() {
        FramingAnalysis analysis = analysis(Suggestion.TEXT, 0);
        analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 0, false, null,
                () -> text(new float[] {10, 10, 200, 10, 200, 40, 10, 40}, "Back lens"));

        analysis.forgetText();

        assertTrue(analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 0, false,
                null, () -> {
                    throw new AssertionError("not due yet");
                }).isEmpty());
    }

    @Test
    public void unreadableTextLeavesTheLastReadInPlace() {
        FramingAnalysis analysis = analysis(Suggestion.TEXT, 0);
        analysis.analyze(blank(), FRAME_WIDTH, FRAME_HEIGHT, FRAME_WIDTH, 0, false, null,
                () -> text(new float[] {10, 10, 200, 10, 200, 40, 10, 40}, "Kept"));
        ShadowSystemClock.advanceBy(Duration.ofMillis(FramingAnalysis.MIN_TEXT_INTERVAL_MILLIS));

        List<FramingAnalysis.Finding> findings = analysis.analyze(blank(), FRAME_WIDTH,
                FRAME_HEIGHT, FRAME_WIDTH, 0, false, null, () -> null);

        assertEquals("Kept", findings.get(0).text.getText());
        assertFalse(findings.get(0).fresh);
    }

    @Test
    public void theBoxRoundTextTurnsWithIt() {
        // A line a twelfth of a turn round, 100 long and 20 high.
        double angle = Math.toRadians(30);
        float cos = (float) Math.cos(angle);
        float sin = (float) Math.sin(angle);
        float[] line = {0, 0, 100 * cos, 100 * sin, 100 * cos - 20 * sin, 100 * sin + 20 * cos,
                -20 * sin, 20 * cos};
        for (int i = 0; i < 8; i++) {
            line[i] += 500;
        }

        float[] box = FramingAnalysis.textBounds(text(line, "Turned"));

        assertArrayEquals(line, box, 0.01f);
    }

    @Test
    public void followingAPageMatchesItsCornersByTheTurnThatMovesThemLeast() {
        float[] from = {100, 100, 300, 100, 300, 300, 100, 300};
        // The same page moved, its corners counted from another one, as after a turn past an
        // eighth.
        float[] to = {310, 110, 310, 310, 110, 310, 110, 110};
        Matrix follow = FramingAnalysis.follow(from, to);
        float[] point = {100, 100, 200, 150};

        follow.mapPoints(point);

        assertArrayEquals(new float[] {110, 110, 210, 160}, point, 0.01f);
    }

    @Test
    public void insideAQuadrilateralWhicheverWayItGoesRound() {
        float[] clockwise = {0, 0, 10, 0, 10, 10, 0, 10};
        float[] counter = {0, 0, 0, 10, 10, 10, 10, 0};
        assertTrue(FramingAnalysis.inside(clockwise, 5, 5));
        assertTrue(FramingAnalysis.inside(counter, 5, 5));
        assertFalse(FramingAnalysis.inside(clockwise, 15, 5));
        assertFalse(FramingAnalysis.inside(counter, 5, -1));
    }

    @Test
    public void uprightTextGoesBackToTheFrameAtEveryTurn() {
        float[] inFrame = {10, 20, 600, 40, 590, 470, 30, 400};
        for (int rotation : new int[] {0, 90, 180, 270}) {
            float[] points = toUpright(inFrame, rotation);
            FramingAnalysis.uprightToFrame(FRAME_WIDTH, FRAME_HEIGHT, rotation)
                    .mapPoints(points);
            assertArrayEquals("at " + rotation, inFrame, points, 1e-3f);
        }
    }

    /** Text of one block and line, its corners these in the upright frame. */
    private static RecognizedText text(float[] corners, String said) {
        return new RecognizedText(Collections.singletonList(block(corners, said)));
    }

    /** A block of lines, each at the block's corners, read with confidence 0.9. */
    private static RecognizedText.Block block(float[] corners, String... lines) {
        List<RecognizedText.Line> read = new ArrayList<>();
        for (String line : lines) {
            read.add(new RecognizedText.Line(line, corners, 0.9f, "en",
                    Collections.<RecognizedText.Word>emptyList()));
        }
        return new RecognizedText.Block(String.join("\n", lines), corners, 0.9f, "en", read);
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
