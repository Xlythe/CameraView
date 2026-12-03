package com.xlythe.view.camera.caption;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** What a recognizer heard becoming lines a viewer can read, with nothing but arithmetic. */
public class TranscriptTest {
    private static List<Transcript.Word> words(Object... pairs) {
        List<Transcript.Word> words = new ArrayList<>();
        for (int i = 0; i < pairs.length; i += 2) {
            words.add(new Transcript.Word((String) pairs[i], ((Number) pairs[i + 1]).longValue()));
        }
        return words;
    }

    @Test
    public void nothingHeardIsNoCaptions() {
        Transcript transcript = new Transcript();
        transcript.add(0, 6_000, "   ", null);
        transcript.add(6_000, 6_000, "an empty window", null);

        assertTrue(transcript.isEmpty());
        assertTrue(transcript.toCaptions(Long.MAX_VALUE).getCues().isEmpty());
    }

    @Test
    public void anUntimedWindowIsOneLineForItsWholeSpan() {
        Transcript transcript = new Transcript();
        transcript.add(6_000, 12_000, "  hello there  ", null);

        List<Captions.Cue> cues = transcript.toCaptions(Long.MAX_VALUE).getCues();
        assertFalse(transcript.isEmpty());
        assertEquals(1, cues.size());
        assertEquals(6_000, cues.get(0).getStartMs());
        assertEquals(12_000, cues.get(0).getEndMs());
        assertEquals("hello there", cues.get(0).getText());
    }

    @Test
    public void longUntimedTextIsSplitIntoLinesThatShareTheWindowByLength() {
        String first = "The quick brown fox jumps over the lazy";
        String second = "dog";
        Transcript transcript = new Transcript();
        transcript.add(0, 4_200, first + " " + second, null);

        List<Captions.Cue> cues = transcript.toCaptions(4_200).getCues();
        assertEquals(2, cues.size());
        assertEquals(first, cues.get(0).getText());
        assertEquals(second, cues.get(1).getText());
        long split = 4_200L * first.length() / (first.length() + second.length());
        assertEquals(0, cues.get(0).getStartMs());
        assertEquals(split, cues.get(0).getEndMs());
        assertEquals(split, cues.get(1).getStartMs());
        assertEquals(4_200, cues.get(1).getEndMs());
    }

    @Test
    public void everyLineFitsTheLimitUnlessOneWordIsLonger() {
        List<String> lines = Transcript.split(Arrays.asList(
                "Pneumonoultramicroscopicsilicovolcanoconiosis", "is", "a", "long", "word",
                "and", "this", "sentence", "keeps", "going", "for", "a", "while", "longer"));

        assertEquals("Pneumonoultramicroscopicsilicovolcanoconiosis", lines.get(0));
        for (int i = 1; i < lines.size(); i++) {
            assertTrue(lines.get(i), lines.get(i).length() <= Transcript.MAX_LINE_CHARACTERS);
        }
        assertEquals("is a long word and this sentence keeps going for a while longer",
                String.join(" ", lines.subList(1, lines.size())));
    }

    @Test
    public void wordTimesStartEachLineWithItsFirstWord() {
        Transcript transcript = new Transcript();
        transcript.add(10_000, 18_000, "ignored when words are timed", words(
                "The", 200, "quick", 450, "brown", 700, "fox", 950, "jumps", 1_300,
                "over", 1_600, "the", 1_800, "lazy", 2_000, "dog.", 2_400,
                "Then", 5_000, "it", 5_200, "naps.", 5_400));

        List<Captions.Cue> cues = transcript.toCaptions(Long.MAX_VALUE).getCues();
        assertEquals(2, cues.size());
        assertEquals("The quick brown fox jumps over the lazy", cues.get(0).getText());
        assertEquals(10_200, cues.get(0).getStartMs());
        assertEquals("dog. Then it naps.", cues.get(1).getText());
        assertEquals(12_400, cues.get(1).getStartMs());
        // The first line runs until the second starts, and the last ends with the window.
        assertEquals(12_400, cues.get(0).getEndMs());
        assertEquals(18_000, cues.get(1).getEndMs());
    }

    @Test
    public void aLineIsNotLeftUpThroughALongSilence() {
        Transcript transcript = new Transcript();
        transcript.add(0, 20_000, "hi", words("hi", 100));

        Captions.Cue cue = transcript.toCaptions(Long.MAX_VALUE).getCues().get(0);
        assertEquals(100, cue.getStartMs());
        assertEquals(100 + Transcript.MAX_CUE_MILLIS, cue.getEndMs());
    }

    @Test
    public void everyWordAtZeroMeansTheRecognizerGaveNoTimes() {
        Transcript transcript = new Transcript();
        transcript.add(8_000, 16_000, "no times here", words("no", 0, "times", 0, "here", 0));

        List<Captions.Cue> cues = transcript.toCaptions(Long.MAX_VALUE).getCues();
        assertEquals(1, cues.size());
        assertEquals(8_000, cues.get(0).getStartMs());
        assertEquals(16_000, cues.get(0).getEndMs());
        assertEquals("no times here", cues.get(0).getText());
    }

    @Test
    public void oneWordAtZeroIsBelieved() {
        Transcript transcript = new Transcript();
        transcript.add(8_000, 16_000, "x", words("Go", 0, "now", 400));

        Captions.Cue cue = transcript.toCaptions(Long.MAX_VALUE).getCues().get(0);
        assertEquals(8_000, cue.getStartMs());
        assertEquals("Go now", cue.getText());
    }

    @Test
    public void timesOutOfOrderOrPastTheWindowAreClamped() {
        Transcript transcript = new Transcript();
        transcript.add(0, 8_000, "x", words(
                "one", 3_000, "two", 1_000, "three", 9_999, "four", 9_000));

        List<Captions.Cue> cues = transcript.toCaptions(Long.MAX_VALUE).getCues();
        assertEquals(1, cues.size());
        assertEquals(3_000, cues.get(0).getStartMs());
        assertEquals(8_000, cues.get(0).getEndMs());
        assertEquals("one two three four", cues.get(0).getText());
    }

    @Test
    public void wordsWithNothingInThemFallBackToTheText() {
        Transcript transcript = new Transcript();
        transcript.add(0, 4_000, "what was said", words(" ", 200, "", 400));

        Captions.Cue cue = transcript.toCaptions(Long.MAX_VALUE).getCues().get(0);
        assertEquals(0, cue.getStartMs());
        assertEquals("what was said", cue.getText());
    }

    @Test
    public void aShortLineIsStretchedToBeReadableButNeverOverTheNext() {
        Transcript transcript = new Transcript();
        // A lone word, then a second line 500ms later: there is no room for the minimum.
        transcript.add(0, 300, "Yes", null);
        transcript.add(500, 3_000, "and then some more", null);
        // A lone word with room after it is stretched to the minimum.
        transcript.add(10_000, 10_200, "Bye", null);

        List<Captions.Cue> cues = transcript.toCaptions(Long.MAX_VALUE).getCues();
        assertEquals(3, cues.size());
        assertEquals(500, cues.get(0).getEndMs());
        assertEquals(10_000 + Transcript.MIN_CUE_MILLIS, cues.get(2).getEndMs());
        for (int i = 0; i + 1 < cues.size(); i++) {
            assertTrue("cues overlap: " + cues,
                    cues.get(i).getEndMs() <= cues.get(i + 1).getStartMs());
        }
    }

    @Test
    public void theLastLineIsNotStretchedPastTheRecording() {
        Transcript transcript = new Transcript();
        transcript.add(8_000, 8_500, "End", null);

        Captions.Cue cue = transcript.toCaptions(8_600).getCues().get(0);

        assertEquals(8_000, cue.getStartMs());
        assertEquals(8_600, cue.getEndMs());
    }

    @Test
    public void aLineTheNextStartsWithIsDropped() {
        Transcript transcript = new Transcript();
        transcript.add(0, 8_000, "x", words("first", 1_000, "second", 2_000));
        // Words placed at the same instant as the next window's start leave no room at all.
        transcript.add(1_000, 9_000, "later", null);

        List<Captions.Cue> cues = transcript.toCaptions(Long.MAX_VALUE).getCues();
        assertEquals(1, cues.size());
        assertEquals("later", cues.get(0).getText());
        assertEquals(1_000, cues.get(0).getStartMs());
    }
}
