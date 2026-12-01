package com.xlythe.view.camera.caption;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Captions for a recording, written as a subtitle file beside it.
 *
 * <pre>{@code
 * Captions captions = new Captions.Builder()
 *         .addCue(0, 2400, "Happy birthday!")
 *         .addCue(2400, 5100, "Make a wish.")
 *         .build();
 * captions.write(Captions.sidecarFor(video, CaptionFormat.SUB_RIP), CaptionFormat.SUB_RIP);
 * }</pre>
 *
 * <p>The recording itself is never touched. Android can't mux a subtitle track into an MP4, and
 * a file of the same name beside it is what players look for, so a viewer can turn the captions
 * on and off. Nothing is drawn into the frames.</p>
 */
@AnyThread
public final class Captions {
    /** Milliseconds in an hour, for timestamps. */
    private static final long MILLIS_PER_HOUR = 3_600_000L;
    /** Milliseconds in a minute, for timestamps. */
    private static final long MILLIS_PER_MINUTE = 60_000L;
    /** Milliseconds in a second, for timestamps. */
    private static final long MILLIS_PER_SECOND = 1_000L;

    /** Both formats are UTF-8. StandardCharsets needs API 19. */
    private static final Charset UTF_8 = Charset.forName("UTF-8");

    /** The cues in the order they appear on screen. */
    @NonNull private final List<Cue> mCues;

    private Captions(@NonNull List<Cue> cues) {
        mCues = Collections.unmodifiableList(new ArrayList<>(cues));
    }

    /** The cues, ordered by when they start. */
    @NonNull
    public List<Cue> getCues() {
        return mCues;
    }

    /** One caption, and when it is on screen. */
    public static final class Cue {
        /** When it appears, in milliseconds from the start of the recording. */
        private final long mStartMs;
        /** When it goes, in milliseconds from the start of the recording. */
        private final long mEndMs;
        /** What it says, with no blank lines. */
        @NonNull private final String mText;

        Cue(long startMs, long endMs, @NonNull String text) {
            mStartMs = startMs;
            mEndMs = endMs;
            mText = text;
        }

        /** When it appears, in milliseconds from the start of the recording. */
        public long getStartMs() {
            return mStartMs;
        }

        /** When it goes, in milliseconds from the start of the recording. Always after the start. */
        public long getEndMs() {
            return mEndMs;
        }

        /** What it says. It may span lines, but never holds a blank one. */
        @NonNull
        public String getText() {
            return mText;
        }

        @NonNull
        @Override
        public String toString() {
            return mStartMs + "-" + mEndMs + " " + mText;
        }
    }

    /** Collects cues in any order. */
    public static final class Builder {
        /** The cues so far, in the order they were added. */
        @NonNull private final List<Cue> mCues = new ArrayList<>();

        /**
         * Adds a cue. Cues may overlap, as when two people talk at once, and may be added in any
         * order.
         *
         * @param startMs when it appears, from the start of the recording; not negative
         * @param endMs when it goes; after startMs
         * @param text what it says. Line endings are normalized and blank lines dropped, since a
         *     blank line ends a cue in both formats.
         * @throws IllegalArgumentException if the times are out of order or the text is blank
         */
        @NonNull
        public Builder addCue(long startMs, long endMs, @NonNull String text) {
            if (startMs < 0) {
                throw new IllegalArgumentException("A cue can't start before the recording: "
                        + startMs);
            }
            if (endMs <= startMs) {
                throw new IllegalArgumentException("A cue has to end after it starts: "
                        + startMs + " to " + endMs);
            }
            String cleaned = clean(text);
            if (cleaned.isEmpty()) {
                throw new IllegalArgumentException("A cue needs some text");
            }
            mCues.add(new Cue(startMs, endMs, cleaned));
            return this;
        }

        /** The captions, with the cues ordered by start time and, for a tie, by end time. */
        @NonNull
        public Captions build() {
            List<Cue> ordered = new ArrayList<>(mCues);
            // A stable sort, so cues that start and end together keep the order they were added.
            Collections.sort(ordered, (left, right) -> {
                if (left.mStartMs != right.mStartMs) {
                    return left.mStartMs < right.mStartMs ? -1 : 1;
                }
                if (left.mEndMs != right.mEndMs) {
                    return left.mEndMs < right.mEndMs ? -1 : 1;
                }
                return 0;
            });
            return new Captions(ordered);
        }
    }

    /**
     * Writes the captions to a file, replacing it. A file left half written by an error is
     * deleted.
     */
    @WorkerThread
    public void write(@NonNull File file, @NonNull CaptionFormat format) throws IOException {
        boolean written = false;
        try (OutputStream out = new FileOutputStream(file)) {
            write(out, format);
            written = true;
        } finally {
            if (!written && !file.delete()) {
                file.deleteOnExit();
            }
        }
    }

    /** Writes the captions to a stream, which is flushed but left open. */
    @WorkerThread
    public void write(@NonNull OutputStream out, @NonNull CaptionFormat format)
            throws IOException {
        Writer writer = new OutputStreamWriter(out, UTF_8);
        if (format == CaptionFormat.WEB_VTT) {
            writeWebVtt(writer);
        } else {
            writeSubRip(writer);
        }
        writer.flush();
    }

    private void writeSubRip(@NonNull Writer writer) throws IOException {
        int index = 1;
        for (Cue cue : mCues) {
            writer.write(Integer.toString(index++));
            writer.write('\n');
            writer.write(timestamp(cue.mStartMs, ','));
            writer.write(" --> ");
            writer.write(timestamp(cue.mEndMs, ','));
            writer.write('\n');
            writer.write(cue.mText);
            // A blank line ends a cue, so every cue is followed by one, the last included.
            writer.write("\n\n");
        }
    }

    private void writeWebVtt(@NonNull Writer writer) throws IOException {
        // Without the signature a WebVTT parser rejects the whole file.
        writer.write("WEBVTT\n\n");
        for (Cue cue : mCues) {
            writer.write(timestamp(cue.mStartMs, '.'));
            writer.write(" --> ");
            writer.write(timestamp(cue.mEndMs, '.'));
            writer.write('\n');
            writer.write(escapeWebVtt(cue.mText));
            writer.write("\n\n");
        }
    }

    /**
     * Normalizes a cue's text: CRLF and CR become LF, each line is trimmed and blank lines are
     * dropped. A blank line inside a cue would end it there and turn the rest into a malformed
     * cue of its own.
     */
    @NonNull
    static String clean(@NonNull String text) {
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        StringBuilder cleaned = new StringBuilder();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (cleaned.length() > 0) {
                cleaned.append('\n');
            }
            cleaned.append(trimmed);
        }
        return cleaned.toString();
    }

    /**
     * Escapes the characters WebVTT reads as markup. An unescaped {@code <} starts a tag, which
     * swallows the words after it, and {@code -->} inside a cue ends it.
     */
    @NonNull
    static String escapeWebVtt(@NonNull String text) {
        StringBuilder escaped = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '&':
                    escaped.append("&amp;");
                    break;
                case '<':
                    escaped.append("&lt;");
                    break;
                case '>':
                    escaped.append("&gt;");
                    break;
                default:
                    escaped.append(c);
                    break;
            }
        }
        return escaped.toString();
    }

    /**
     * A timestamp as both formats write it, {@code HH:MM:SS} then the milliseconds. SubRip puts a
     * comma before the milliseconds and WebVTT a full stop; a player shows nothing from a file
     * with the wrong one.
     */
    @NonNull
    static String timestamp(long millis, char millisSeparator) {
        long remaining = millis;
        long hours = remaining / MILLIS_PER_HOUR;
        remaining -= hours * MILLIS_PER_HOUR;
        long minutes = remaining / MILLIS_PER_MINUTE;
        remaining -= minutes * MILLIS_PER_MINUTE;
        long seconds = remaining / MILLIS_PER_SECOND;
        remaining -= seconds * MILLIS_PER_SECOND;
        return String.format(Locale.US, "%02d:%02d:%02d%c%03d",
                hours, minutes, seconds, millisSeparator, remaining);
    }

    /**
     * The subtitle file a player looks for beside a recording: the same name with the format's
     * extension in place of the recording's, so {@code holiday.mp4} gets {@code holiday.srt}.
     */
    @NonNull
    public static File sidecarFor(@NonNull File recording, @NonNull CaptionFormat format) {
        String name = recording.getName();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        return new File(recording.getParentFile(), stem + "." + format.getExtension());
    }

    @NonNull
    @Override
    public String toString() {
        return "Captions" + mCues;
    }
}
