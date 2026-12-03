package com.xlythe.view.camera.caption;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns what a recognizer heard, a window of the recording at a time, into captions a viewer can
 * read: lines of at most {@link #MAX_LINE_CHARACTERS}, each up for long enough to read and none
 * overlapping the next.
 *
 * <p>Every window has a known place in the recording, so even a recognizer that reports no word
 * times places its text within that window. Word times, where the recognizer reports them,
 * place each line where its first word was said.</p>
 */
@AnyThread
final class Transcript {
    /** Subtitle guidelines settle on about forty characters for a line. */
    static final int MAX_LINE_CHARACTERS = 42;

    /** The longest a line stays up, so one left over a long silence doesn't look stuck. */
    static final long MAX_CUE_MILLIS = 6_000L;

    /** The shortest a line is up, where the next line leaves room, so a quick word is read. */
    static final long MIN_CUE_MILLIS = 900L;

    /** The windows that had speech in them, in the order they were added. */
    @NonNull private final List<Window> mWindows = new ArrayList<>();

    /** One stretch of the recording, and what was heard in it. */
    private static final class Window {
        /** Where the window starts in the recording. */
        private final long mStartMs;
        /** Where the window ends in the recording. */
        private final long mEndMs;
        /** Everything heard in it, trimmed. */
        @NonNull private final String mText;
        /** Each word and its time, or null if the recognizer gave none worth believing. */
        @Nullable private final List<Word> mWords;

        private Window(long startMs, long endMs, @NonNull String text,
                @Nullable List<Word> words) {
            mStartMs = startMs;
            mEndMs = endMs;
            mText = text;
            mWords = words;
        }
    }

    /** One word, and when it began relative to the start of its window. */
    static final class Word {
        /** The word as the recognizer formatted it. */
        @NonNull final String mText;
        /** When it began, in milliseconds from the start of its window. */
        final long mOffsetMs;

        Word(@NonNull String text, long offsetMs) {
            mText = text;
            mOffsetMs = offsetMs;
        }
    }

    /** One line, before its end is settled against the line after it. */
    private static final class Line {
        /** When it appears in the recording. */
        private final long mStartMs;
        /** When it goes, until {@link #settle} adjusts it. */
        private long mEndMs;
        /** What it says. */
        @NonNull private final String mText;

        private Line(long startMs, long endMs, @NonNull String text) {
            mStartMs = startMs;
            mEndMs = endMs;
            mText = text;
        }
    }

    /**
     * Adds what was heard in one window of the recording. Windows are added in order.
     *
     * @param words each word and when it began from the window's start, or null if the
     *     recognizer reported none
     */
    void add(long startMs, long endMs, @NonNull String text, @Nullable List<Word> words) {
        String trimmed = text.trim();
        if (trimmed.isEmpty() || endMs <= startMs) {
            // Silence leaves a gap in the captions rather than an empty line.
            return;
        }
        mWindows.add(new Window(startMs, endMs, trimmed, usableWords(words, endMs - startMs)));
    }

    /** Whether anything was heard. */
    boolean isEmpty() {
        return mWindows.isEmpty();
    }

    /**
     * The words, or null if their times can't be believed.
     *
     * <p>A recognizer that wasn't asked for times, or can't give them, reports zero for every
     * word, which looks the same as speech that began at the very start of the window. Only one
     * word can really begin at zero, so two or more at zero means there are no times. Times past
     * the end of the window, or going backwards, are clamped into order.</p>
     */
    @Nullable
    private static List<Word> usableWords(@Nullable List<Word> words, long windowMs) {
        if (words == null || words.isEmpty()) {
            return null;
        }
        int atZero = 0;
        for (Word word : words) {
            if (word.mOffsetMs <= 0) {
                atZero++;
            }
        }
        if (atZero > 1) {
            return null;
        }
        List<Word> ordered = new ArrayList<>(words.size());
        long previous = 0;
        for (Word word : words) {
            long offset = Math.max(previous, Math.min(windowMs - 1, word.mOffsetMs));
            ordered.add(new Word(word.mText, offset));
            previous = offset;
        }
        return ordered;
    }

    /**
     * The captions, a line at a time.
     *
     * @param audioEndMs where the recording ends, which no line is stretched past
     */
    @NonNull
    Captions toCaptions(long audioEndMs) {
        List<Line> lines = new ArrayList<>();
        for (Window window : mWindows) {
            if (window.mWords == null || !addTimed(lines, window)) {
                addUntimed(lines, window);
            }
        }
        settle(lines, audioEndMs);
        Captions.Builder captions = new Captions.Builder();
        for (Line line : lines) {
            captions.addCue(line.mStartMs, line.mEndMs, line.mText);
        }
        return captions.build();
    }

    /**
     * Settles when each line goes. A line should be up long enough to read, and two lines
     * should never be up at once, since a player shows an overlap as both lines stacked. The
     * second wins: a line is stretched towards {@link #MIN_CUE_MILLIS} only as far as the next
     * line's start, and one the next line starts with is dropped.
     */
    private static void settle(@NonNull List<Line> lines, long audioEndMs) {
        for (int i = 0; i < lines.size(); i++) {
            Line line = lines.get(i);
            long limit = i + 1 < lines.size() ? lines.get(i + 1).mStartMs
                    : Math.max(line.mEndMs, audioEndMs);
            line.mEndMs = Math.min(line.mEndMs, limit);
            line.mEndMs = Math.max(line.mEndMs, Math.min(line.mStartMs + MIN_CUE_MILLIS, limit));
            if (line.mEndMs <= line.mStartMs) {
                lines.remove(i--);
            }
        }
    }

    /**
     * Splits a window with no word times by length alone, sharing the window's time between the
     * lines by how much text each holds. The last line ends with the window.
     */
    private static void addUntimed(@NonNull List<Line> lines, @NonNull Window window) {
        List<String> split = split(words(window.mText));
        long span = window.mEndMs - window.mStartMs;
        int characters = 0;
        for (String line : split) {
            characters += line.length();
        }
        long at = window.mStartMs;
        int before = 0;
        for (int i = 0; i < split.size(); i++) {
            String text = split.get(i);
            before += text.length();
            long end = i == split.size() - 1
                    ? window.mEndMs
                    : window.mStartMs + span * before / characters;
            lines.add(new Line(at, end, text));
            at = end;
        }
    }

    /**
     * Splits a window with word times into lines that start when their first word was said. A
     * line ends when the next starts, or with the window, but never stays up past
     * {@link #MAX_CUE_MILLIS}.
     *
     * @return false if the words held nothing to show, leaving the window's text to go on
     */
    private static boolean addTimed(@NonNull List<Line> lines, @NonNull Window window) {
        List<String> texts = new ArrayList<>();
        List<Long> offsets = new ArrayList<>();
        for (Word word : window.mWords) {
            String text = word.mText.trim();
            if (!text.isEmpty()) {
                texts.add(text);
                offsets.add(word.mOffsetMs);
            }
        }
        if (texts.isEmpty()) {
            return false;
        }
        List<Long> starts = new ArrayList<>();
        List<String> split = split(texts, offsets, starts);
        for (int i = 0; i < split.size(); i++) {
            long start = window.mStartMs + starts.get(i);
            long end = i + 1 < split.size() ? window.mStartMs + starts.get(i + 1) : window.mEndMs;
            lines.add(new Line(start, Math.min(end, start + MAX_CUE_MILLIS), split.get(i)));
        }
        return true;
    }

    /** The words of some text. */
    @NonNull
    private static List<String> words(@NonNull String text) {
        List<String> words = new ArrayList<>();
        for (String word : text.split("\\s+")) {
            if (!word.isEmpty()) {
                words.add(word);
            }
        }
        return words;
    }

    /** Words joined into lines of at most {@link #MAX_LINE_CHARACTERS}, where a word allows. */
    @NonNull
    static List<String> split(@NonNull List<String> words) {
        return split(words, null, null);
    }

    /**
     * Words joined into lines, noting the offset of each line's first word when offsets are
     * given. A single word longer than a line gets a line of its own.
     */
    @NonNull
    private static List<String> split(@NonNull List<String> words, @Nullable List<Long> offsets,
            @Nullable List<Long> starts) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < words.size(); i++) {
            String word = words.get(i);
            if (line.length() > 0 && line.length() + 1 + word.length() > MAX_LINE_CHARACTERS) {
                lines.add(line.toString());
                line.setLength(0);
            }
            if (line.length() > 0) {
                line.append(' ');
            } else if (starts != null) {
                starts.add(offsets.get(i));
            }
            line.append(word);
        }
        if (line.length() > 0) {
            lines.add(line.toString());
        }
        return lines;
    }
}
