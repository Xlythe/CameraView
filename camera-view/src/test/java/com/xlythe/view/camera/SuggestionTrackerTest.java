package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.xlythe.view.camera.text.RecognizedText;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** How each frame's findings become a steady list of suggestions. */
public class SuggestionTrackerTest {
    /** The view's shorter side, so a move of 1% is 10 pixels. */
    private static final int VIEW_SIZE = 1000;

    private final SuggestionTracker tracker = new SuggestionTracker();

    @Test
    public void aCodeReadOnceIsOfferedAtOnce() {
        assertTrue(tracker.update(frame(code("https://example.com", 100)), VIEW_SIZE));

        List<Suggestion> suggestions = tracker.getSuggestions();
        assertEquals(1, suggestions.size());
        Suggestion suggestion = suggestions.get(0);
        assertEquals(Suggestion.BARCODE, suggestion.getKind());
        assertEquals("https://example.com", suggestion.getBarcode().getRawValue());
        assertEquals(Suggestion.DOCUMENT_NONE, suggestion.getDocumentType());
        assertEquals(1f, suggestion.getConfidence(), 1e-6f);
    }

    @Test
    public void aCodeHeldInViewIsOneSuggestionWithOneId() {
        tracker.update(frame(code("a", 100)), VIEW_SIZE);
        long id = tracker.getSuggestions().get(0).getId();
        for (int i = 0; i < 10; i++) {
            tracker.update(frame(code("a", 100 + i * 50)), VIEW_SIZE);
        }
        assertEquals(1, tracker.getSuggestions().size());
        assertEquals(id, tracker.getSuggestions().get(0).getId());
    }

    @Test
    public void twoCodesAreTwoSuggestionsAndTheSameCodeTwiceIsOne() {
        tracker.update(frame(code("a", 100), code("b", 400), code("a", 700)), VIEW_SIZE);

        List<Suggestion> suggestions = tracker.getSuggestions();
        assertEquals(2, suggestions.size());
        assertEquals("a", suggestions.get(0).getBarcode().getRawValue());
        assertEquals("b", suggestions.get(1).getBarcode().getRawValue());
        assertNotEquals(suggestions.get(0).getId(), suggestions.get(1).getId());
    }

    @Test
    public void aDocumentIsOfferedOnceTwoFramesInARowHaveIt() {
        assertFalse(tracker.update(frame(document(Suggestion.DOCUMENT_PAGE, 100, 0.9f)),
                VIEW_SIZE));
        assertTrue(tracker.getSuggestions().isEmpty());

        assertTrue(tracker.update(frame(document(Suggestion.DOCUMENT_PAGE, 100, 0.9f)),
                VIEW_SIZE));
        assertEquals(1, tracker.getSuggestions().size());
        assertEquals(Suggestion.DOCUMENT, tracker.getSuggestions().get(0).getKind());
        assertEquals(Suggestion.DOCUMENT_PAGE, tracker.getSuggestions().get(0).getDocumentType());
    }

    @Test
    public void aGlimpseOfADocumentIsForgotten() {
        tracker.update(frame(document(Suggestion.DOCUMENT_PAGE, 100, 0.9f)), VIEW_SIZE);
        tracker.update(frame(), VIEW_SIZE);
        tracker.update(frame(document(Suggestion.DOCUMENT_PAGE, 100, 0.9f)), VIEW_SIZE);
        assertTrue("one frame each side of a gap is two glimpses, not a document",
                tracker.getSuggestions().isEmpty());
    }

    @Test
    public void somethingOfferedStaysThroughAFewMissesAndGoesAfterMore() {
        tracker.update(frame(code("a", 100)), VIEW_SIZE);
        long id = tracker.getSuggestions().get(0).getId();
        for (int miss = 1; miss < SuggestionTracker.MISSES_TO_FORGET; miss++) {
            tracker.update(frame(), VIEW_SIZE);
            assertEquals("kept after " + miss + " misses", 1, tracker.getSuggestions().size());
        }
        // Seen again before it is forgotten, it keeps its id.
        tracker.update(frame(code("a", 100)), VIEW_SIZE);
        assertEquals(id, tracker.getSuggestions().get(0).getId());

        for (int miss = 1; miss < SuggestionTracker.MISSES_TO_FORGET; miss++) {
            assertFalse(tracker.update(frame(), VIEW_SIZE) && tracker.getSuggestions().isEmpty());
        }
        assertTrue(tracker.update(frame(), VIEW_SIZE));
        assertTrue(tracker.getSuggestions().isEmpty());
    }

    @Test
    public void steadinessIsHowManyRecentFramesHadIt() {
        tracker.update(frame(code("a", 100)), VIEW_SIZE);
        tracker.update(frame(), VIEW_SIZE);
        assertEquals(0.5f, tracker.getSuggestions().get(0).getConfidence(), 1e-6f);
    }

    @Test
    public void aDocumentsConfidenceIsHowCleanlyItStandsOutTimesHowSteadily() {
        tracker.update(frame(document(Suggestion.DOCUMENT_CARD, 100, 0.8f)), VIEW_SIZE);
        tracker.update(frame(document(Suggestion.DOCUMENT_CARD, 100, 0.8f)), VIEW_SIZE);
        assertEquals(0.8f, tracker.getSuggestions().get(0).getConfidence(), 1e-6f);
    }

    @Test
    public void jitterIsNotReportedButAMoveIs() {
        tracker.update(frame(code("a", 100)), VIEW_SIZE);
        List<Suggestion> before = tracker.getSuggestions();

        assertFalse("a pixel or two is jitter", tracker.update(frame(code("a", 103)), VIEW_SIZE));
        assertSame(before, tracker.getSuggestions());

        assertTrue(tracker.update(frame(code("a", 160)), VIEW_SIZE));
        float left = tracker.getSuggestions().get(0).corners()[0];
        assertTrue("corners are smoothed between frames: " + left, left > 100 && left < 160);
    }

    @Test
    public void aFlickerCannotRenameADocument() {
        for (int i = 0; i < 4; i++) {
            tracker.update(frame(document(Suggestion.DOCUMENT_RECEIPT, 100, 0.9f)), VIEW_SIZE);
        }
        tracker.update(frame(document(Suggestion.DOCUMENT_PAGE, 100, 0.9f)), VIEW_SIZE);
        assertEquals(Suggestion.DOCUMENT_RECEIPT,
                tracker.getSuggestions().get(0).getDocumentType());
    }

    @Test
    public void turningFromAPageToACardNamesTheCardWithinThreeFrames() {
        // Long enough on the page that a vote over the document's whole life would keep calling
        // the card a page for thirty frames more.
        for (int i = 0; i < 30; i++) {
            tracker.update(frame(document(Suggestion.DOCUMENT_PAGE, 100, 0.9f)), VIEW_SIZE);
        }
        long id = tracker.getSuggestions().get(0).getId();
        assertEquals(Suggestion.DOCUMENT_PAGE, tracker.getSuggestions().get(0).getDocumentType());

        tracker.update(frame(document(Suggestion.DOCUMENT_CARD, 400, 0.9f)), VIEW_SIZE);
        tracker.update(frame(document(Suggestion.DOCUMENT_CARD, 400, 0.9f)), VIEW_SIZE);
        assertEquals("two frames of a card could be a misread page", Suggestion.DOCUMENT_PAGE,
                tracker.getSuggestions().get(0).getDocumentType());

        assertTrue("the card is told of",
                tracker.update(frame(document(Suggestion.DOCUMENT_CARD, 400, 0.9f)), VIEW_SIZE));
        Suggestion card = tracker.getSuggestions().get(0);
        assertEquals(Suggestion.DOCUMENT_CARD, card.getDocumentType());
        assertEquals("the document in view keeps its id", id, card.getId());

        // And back again, as quickly.
        for (int i = 0; i < 3; i++) {
            tracker.update(frame(document(Suggestion.DOCUMENT_PAGE, 100, 0.9f)), VIEW_SIZE);
        }
        assertEquals(Suggestion.DOCUMENT_PAGE, tracker.getSuggestions().get(0).getDocumentType());
    }

    @Test
    public void aTieBetweenShapesGoesToTheLatest() {
        tracker.update(frame(document(Suggestion.DOCUMENT_PAGE, 100, 0.9f)), VIEW_SIZE);
        tracker.update(frame(document(Suggestion.DOCUMENT_RECEIPT, 100, 0.9f)), VIEW_SIZE);
        assertEquals(Suggestion.DOCUMENT_RECEIPT,
                tracker.getSuggestions().get(0).getDocumentType());
    }

    @Test
    public void framesThatMissADocumentDontVoteOnItsShape() {
        for (int i = 0; i < 3; i++) {
            tracker.update(frame(document(Suggestion.DOCUMENT_CARD, 100, 0.9f)), VIEW_SIZE);
        }
        tracker.update(frame(), VIEW_SIZE);
        tracker.update(frame(), VIEW_SIZE);
        tracker.update(frame(document(Suggestion.DOCUMENT_PAGE, 100, 0.9f)), VIEW_SIZE);
        assertEquals("three cards outvote one page, misses or not", Suggestion.DOCUMENT_CARD,
                tracker.getSuggestions().get(0).getDocumentType());
    }

    @Test
    public void clearingForgetsEverythingAndSaysWhetherAnythingWasOffered() {
        assertFalse(tracker.clear());
        tracker.update(frame(code("a", 100)), VIEW_SIZE);
        assertTrue(tracker.clear());
        assertTrue(tracker.getSuggestions().isEmpty());
        tracker.update(frame(code("a", 100)), VIEW_SIZE);
        assertEquals("a thing seen after a clear is new", 1, tracker.getSuggestions().size());
    }

    @Test
    public void textIsOfferedOnItsFirstReadAndIsOneSuggestionAPage() {
        assertTrue(tracker.update(frame(text(Suggestion.DOCUMENT_PAGE, 100, true, null,
                "Minutes of the meeting")), VIEW_SIZE));
        Suggestion suggestion = tracker.getSuggestions().get(0);
        assertEquals(Suggestion.TEXT, suggestion.getKind());
        assertEquals("Minutes of the meeting", suggestion.getText().getText());
        assertEquals(Suggestion.DOCUMENT_PAGE, suggestion.getDocumentType());

        for (int i = 0; i < 5; i++) {
            tracker.update(frame(text(Suggestion.DOCUMENT_PAGE, 100, i % 2 == 0, null,
                    "Minutes of the meeting, read " + i)), VIEW_SIZE);
        }
        assertEquals(1, tracker.getSuggestions().size());
        assertEquals(suggestion.getId(), tracker.getSuggestions().get(0).getId());
    }

    @Test
    public void textIsToldOfAgainWhenItsWordsChangeAndNotForASpaceOrAStop() {
        tracker.update(frame(text(Suggestion.DOCUMENT_NONE, 100, true, null, "Open 9 to 5.")),
                VIEW_SIZE);
        List<Suggestion> before = tracker.getSuggestions();

        assertFalse(tracker.update(frame(text(Suggestion.DOCUMENT_NONE, 100, true, null,
                "Open 9 to 5")), VIEW_SIZE));
        assertFalse(tracker.update(frame(text(Suggestion.DOCUMENT_NONE, 100, true, null,
                "OPEN  9 TO 5")), VIEW_SIZE));
        assertSame(before, tracker.getSuggestions());

        assertTrue(tracker.update(frame(text(Suggestion.DOCUMENT_NONE, 100, true, null,
                "Open 9 to 6")), VIEW_SIZE));
        assertEquals("Open 9 to 6", tracker.getSuggestions().get(0).getText().getText());
        assertEquals(before.get(0).getId(), tracker.getSuggestions().get(0).getId());
    }

    @Test
    public void theNetworkOfferedIsTheOneMostReadsNamed() {
        WifiNetwork right = new WifiNetwork("CameraView-Lab", "framing-2026");
        WifiNetwork misread = new WifiNetwork("CameraView-Lab", "fram1ng-2026");
        tracker.update(frame(text(Suggestion.DOCUMENT_CARD, 100, true, right, sticker("a"))),
                VIEW_SIZE);
        tracker.update(frame(text(Suggestion.DOCUMENT_CARD, 100, true, right, sticker("b"))),
                VIEW_SIZE);
        tracker.update(frame(text(Suggestion.DOCUMENT_CARD, 100, true, misread, sticker("c"))),
                VIEW_SIZE);
        // Frames that carry the misread one between reads don't count it again.
        for (int i = 0; i < 4; i++) {
            tracker.update(frame(text(Suggestion.DOCUMENT_CARD, 100, false, misread,
                    sticker("c"))), VIEW_SIZE);
        }

        assertEquals(right, tracker.getSuggestions().get(0).getWifiNetwork());
        assertEquals(Suggestion.DOCUMENT_CARD, tracker.getSuggestions().get(0).getDocumentType());

        tracker.update(frame(text(Suggestion.DOCUMENT_CARD, 100, true, misread, sticker("d"))),
                VIEW_SIZE);
        assertEquals("a tie goes to the latest read", misread,
                tracker.getSuggestions().get(0).getWifiNetwork());
    }

    @Test
    public void textThatSaysSomethingElseIsANewSuggestionWithoutTheLastOnesNetwork() {
        WifiNetwork network = new WifiNetwork("CameraView-Lab", "framing-2026");
        tracker.update(frame(text(Suggestion.DOCUMENT_PAGE, 100, true, network, sticker("a"))),
                VIEW_SIZE);
        long sticker = tracker.getSuggestions().get(0).getId();

        // The camera turns straight from the sticker to a card, with no frame between.
        assertTrue(tracker.update(frame(text(Suggestion.DOCUMENT_CARD, 120, true, null,
                "Ada Example Camera Engineer +1 650 555 0100")), VIEW_SIZE));

        Suggestion card = tracker.getSuggestions().get(0);
        assertEquals(1, tracker.getSuggestions().size());
        assertNotEquals(sticker, card.getId());
        assertEquals(null, card.getWifiNetwork());
        assertEquals(Suggestion.DOCUMENT_CARD, card.getDocumentType());
    }

    @Test
    public void aReadWithAWordMisreadOrALineOutOfViewIsTheSameText() {
        tracker.update(frame(text(Suggestion.DOCUMENT_PAGE, 100, true, null,
                "Minutes of the meeting held on Tuesday")), VIEW_SIZE);
        long id = tracker.getSuggestions().get(0).getId();

        tracker.update(frame(text(Suggestion.DOCUMENT_PAGE, 100, true, null,
                "Minutes of the meetlng held on Tuesday")), VIEW_SIZE);
        assertEquals(id, tracker.getSuggestions().get(0).getId());
        tracker.update(frame(text(Suggestion.DOCUMENT_PAGE, 100, true, null,
                "Minutes of the meeting")), VIEW_SIZE);
        assertEquals(id, tracker.getSuggestions().get(0).getId());
    }

    @Test
    public void textThatGoesIsForgottenLikeAnythingElse() {
        tracker.update(frame(text(Suggestion.DOCUMENT_NONE, 100, true, null, "Exit")),
                VIEW_SIZE);
        for (int i = 0; i < SuggestionTracker.MISSES_TO_FORGET; i++) {
            tracker.update(frame(), VIEW_SIZE);
        }
        assertTrue(tracker.getSuggestions().isEmpty());
    }

    @Test
    public void textBesideACodeAndItsPageIsOneSuggestionOfEach() {
        tracker.update(frame(document(Suggestion.DOCUMENT_PAGE, 100, 0.9f), code("a", 150),
                text(Suggestion.DOCUMENT_PAGE, 100, true, null, "Page")), VIEW_SIZE);
        tracker.update(frame(document(Suggestion.DOCUMENT_PAGE, 100, 0.9f), code("a", 150),
                text(Suggestion.DOCUMENT_PAGE, 100, false, null, "Page")), VIEW_SIZE);

        List<Integer> kinds = new ArrayList<>();
        for (Suggestion suggestion : tracker.getSuggestions()) {
            kinds.add(suggestion.getKind());
        }
        assertEquals(3, kinds.size());
        assertTrue(kinds.containsAll(Arrays.asList(
                Suggestion.DOCUMENT, Suggestion.BARCODE, Suggestion.TEXT)));
    }

    @Test
    public void theListHandedOutCannotBeChanged() {
        tracker.update(frame(code("a", 100)), VIEW_SIZE);
        try {
            tracker.getSuggestions().clear();
        } catch (UnsupportedOperationException expected) {
            return;
        }
        throw new AssertionError("the list could be changed");
    }

    private static List<FramingAnalysis.Finding> frame(FramingAnalysis.Finding... findings) {
        return findings.length == 0 ? Collections.<FramingAnalysis.Finding>emptyList()
                : Arrays.asList(findings);
    }

    private static FramingAnalysis.Finding code(String value, float left) {
        com.google.mlkit.vision.barcode.common.Barcode mlKit =
                mock(com.google.mlkit.vision.barcode.common.Barcode.class);
        when(mlKit.getRawValue()).thenReturn(value);
        when(mlKit.getFormat()).thenReturn(Barcode.Format.QR_CODE);
        return new FramingAnalysis.Finding(Suggestion.BARCODE, "qr:" + value, square(left), 1f,
                new Barcode(mlKit), Suggestion.DOCUMENT_NONE);
    }

    private static FramingAnalysis.Finding document(int type, float left, float confidence) {
        return new FramingAnalysis.Finding(Suggestion.DOCUMENT, "document", square(left),
                confidence, null, type);
    }

    /**
     * Text in a square, read off a document of this shape or none.
     *
     * @param fresh whether it was read in its frame, rather than carried
     */
    private static FramingAnalysis.Finding text(int documentType, float left, boolean fresh,
            WifiNetwork wifi, String said) {
        float[] corners = square(left);
        RecognizedText.Line line = new RecognizedText.Line(said, corners, 0.9f, "en",
                Collections.<RecognizedText.Word>emptyList());
        RecognizedText text = new RecognizedText(Collections.singletonList(
                new RecognizedText.Block(said, corners, 0.9f, "en",
                        Collections.singletonList(line))));
        return new FramingAnalysis.Finding(Suggestion.TEXT, "text", corners, 0.9f, null,
                documentType, text, wifi, fresh);
    }

    /** A Wi-Fi sticker's text, read with this one word different from read to read. */
    private static String sticker(String read) {
        return "SSID: CameraView-Lab Password: framing-2026 " + read;
    }

    /** A square 200 pixels a side with its left edge here. */
    private static float[] square(float left) {
        return new float[] {left, 100, left + 200, 100, left + 200, 300, left, 300};
    }
}
