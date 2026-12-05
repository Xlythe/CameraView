package com.xlythe.view.camera;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.xlythe.view.camera.text.RecognizedText;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Turns what each frame looked at holds into a steady list of suggestions: one for each code
 * or document in view, and one for the text, which neither flickers nor repeats.
 *
 * <p>A code read once is offered at once, since a code reads exactly or not at all, and so is
 * text, which is read less often. A document, which the detector can glimpse in a passing
 * shadow, is offered once two frames in a row have it. Either is kept through a few frames that
 * miss it, and dropped after {@link #MISSES_TO_FORGET} in a row. Frames are what count, not time,
 * so while analysis is held off for a capture, what was in view stays offered.</p>
 *
 * <p>A thing keeps one id while it stays, and its corners are smoothed from frame to frame. The
 * list changes only when something comes or goes, or moves or changes enough to matter, so a
 * listener isn't told of every frame's jitter. A document is the shape most of the last
 * {@link #SHAPE_FRAMES} frames to hold it saw, so a frame or two misread can't rename it, and the
 * camera turned straight from a page to a card names the card for what it is within three
 * frames; text is on the document most of its last frames saw it on. Text is told of again when
 * what it says changes, not for a space or a stop read differently, and a read that shares under
 * half of the shorter text's words with the last is other text, with an id of its own, as when
 * the camera turns from one page to the next. The Wi-Fi network text names is the one most of
 * its reads named, so a password misread once doesn't replace the one read right.</p>
 */
@MainThread
final class SuggestionTracker {
    /** How many frames in a row must hold a document before it is offered. */
    @VisibleForTesting
    static final int DOCUMENT_FRAMES_TO_OFFER = 2;

    /** How many frames in a row must miss a thing before it is dropped. */
    @VisibleForTesting
    static final int MISSES_TO_FORGET = 3;

    /** How many of the last frames looked at count towards how steadily a thing is seen. */
    @VisibleForTesting
    static final int RECENT_FRAMES = 5;

    /**
     * How many of the latest frames to hold a document say what shape it is. Odd, so two shapes
     * can't tie once it is full.
     */
    @VisibleForTesting
    static final int SHAPE_FRAMES = 5;

    /** How much of a new frame's corners go into the smoothed ones. */
    private static final float SMOOTHING = 0.5f;

    /** How far a corner moves, as a share of the view's shorter side, before it is reported. */
    private static final float MIN_MOVE = 0.01f;

    /** How far the confidence changes before it is reported. */
    private static final float MIN_CONFIDENCE_CHANGE = 0.1f;

    /**
     * The least share of the shorter text's words that a read must share with the last to be the
     * same text: a misread word or a line out of view leaves it well over, a new page well under.
     */
    @VisibleForTesting
    static final float SAME_TEXT_WORDS = 0.5f;

    /** What is being followed, offered or not yet, in the order first seen. */
    private final List<Track> mTracks = new ArrayList<>();

    /** The list last reported. */
    @NonNull
    private List<Suggestion> mSuggestions = Collections.emptyList();

    /** The id the next new thing gets. */
    private long mNextId = 1;

    /**
     * Takes one frame's findings.
     *
     * @param viewSize the view's shorter side, in pixels, which says how far is far enough to
     *     report a move
     * @return whether the list of suggestions changed
     */
    boolean update(@NonNull List<FramingAnalysis.Finding> findings, int viewSize) {
        for (Track track : mTracks) {
            track.seenThisFrame = false;
        }
        for (FramingAnalysis.Finding finding : findings) {
            Track track = find(finding.key);
            if (track != null && !track.seenThisFrame && track.isOtherText(finding)) {
                // Text that says something else is another page's, however quickly it came.
                mTracks.remove(track);
                track = null;
            }
            if (track == null) {
                track = new Track(mNextId++, finding);
                mTracks.add(track);
            } else if (!track.seenThisFrame) {
                track.see(finding);
            }
            track.seenThisFrame = true;
        }
        Iterator<Track> tracks = mTracks.iterator();
        while (tracks.hasNext()) {
            Track track = tracks.next();
            track.recordFrame();
            if (!track.seenThisFrame && track.misses >= MISSES_TO_FORGET) {
                tracks.remove();
            } else if (!track.offered && !track.seenThisFrame) {
                // A glimpse that didn't hold is forgotten at once.
                tracks.remove();
            }
        }
        return publish(viewSize);
    }

    /** Forgets everything, as when analysis stops. @return whether anything was offered. */
    boolean clear() {
        mTracks.clear();
        boolean changed = !mSuggestions.isEmpty();
        mSuggestions = Collections.emptyList();
        return changed;
    }

    /** The suggestions offered now, in the order first seen. */
    @NonNull
    List<Suggestion> getSuggestions() {
        return mSuggestions;
    }

    /** Builds the list offered now, keeping the last one unless something changed enough. */
    private boolean publish(int viewSize) {
        List<Suggestion> next = new ArrayList<>();
        for (Track track : mTracks) {
            if (track.shouldOffer()) {
                track.offered = true;
                next.add(track.toSuggestion());
            }
        }
        if (!changedEnough(mSuggestions, next, viewSize * MIN_MOVE)) {
            return false;
        }
        mSuggestions = Collections.unmodifiableList(next);
        return true;
    }

    /** The track following a thing, or null if nothing follows it yet. */
    private Track find(@NonNull String key) {
        for (Track track : mTracks) {
            if (track.key.equals(key)) {
                return track;
            }
        }
        return null;
    }

    /** Whether a new list differs from the last enough to report. */
    @VisibleForTesting
    static boolean changedEnough(@NonNull List<Suggestion> last, @NonNull List<Suggestion> next,
            float minMove) {
        if (last.size() != next.size()) {
            return true;
        }
        for (int i = 0; i < last.size(); i++) {
            Suggestion a = last.get(i);
            Suggestion b = next.get(i);
            if (a.getId() != b.getId() || a.getDocumentType() != b.getDocumentType()
                    || Math.abs(a.getConfidence() - b.getConfidence()) >= MIN_CONFIDENCE_CHANGE
                    || !sameWords(a.getText(), b.getText())
                    || !equal(a.getWifiNetwork(), b.getWifiNetwork())) {
                return true;
            }
            float[] from = a.corners();
            float[] to = b.corners();
            for (int j = 0; j < 8; j += 2) {
                if (Math.hypot(to[j] - from[j], to[j + 1] - from[j + 1]) > minMove) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether two texts, either of which may be absent, say the same words. */
    private static boolean sameWords(@Nullable RecognizedText a, @Nullable RecognizedText b) {
        if (a == null || b == null) {
            return a == b;
        }
        return words(a).equals(words(b));
    }

    /** What text says, in lower case, with nothing but its letters and digits. */
    @NonNull
    private static String words(@NonNull RecognizedText text) {
        String said = text.getText().toLowerCase(Locale.ROOT);
        StringBuilder words = new StringBuilder(said.length());
        for (int i = 0; i < said.length(); i++) {
            char c = said.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                words.append(c);
            }
        }
        return words.toString();
    }

    /** What text says, word by word, in lower case. */
    @NonNull
    private static Set<String> wordSet(@NonNull RecognizedText text) {
        Set<String> words = new HashSet<>();
        for (String word : text.getText().toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (!word.isEmpty()) {
                words.add(word);
            }
        }
        return words;
    }

    private static boolean equal(@Nullable Object a, @Nullable Object b) {
        return a == null ? b == null : a.equals(b);
    }

    /** One code, document or text followed from frame to frame. */
    private static final class Track {
        /** The id its suggestions carry. */
        final long id;

        /** What tells it apart from other things. */
        @NonNull
        final String key;

        /** The latest frame's finding, for what it says and what kind it is. */
        @NonNull
        FramingAnalysis.Finding latest;

        /** Its corners, smoothed from frame to frame. */
        @NonNull
        final float[] corners;

        /** How cleanly it stands out, smoothed from frame to frame. */
        float confidence;

        /** How many frames in a row have held it. */
        int hits;

        /** How many frames in a row have missed it. */
        int misses;

        /** Which of the last {@link #RECENT_FRAMES} frames held it, newest in the lowest bit. */
        int recent;

        /** How many frames have been looked at since it was first seen, up to the window. */
        int framesSinceFirstSeen;

        /**
         * The shape each of the latest {@link #SHAPE_FRAMES} frames to hold it saw, in a ring
         * where the newest takes the oldest's place.
         */
        final int[] recentShapes = new int[SHAPE_FRAMES];

        /** How many of {@link #recentShapes} hold a shape, up to {@link #SHAPE_FRAMES}. */
        int shapesHeld;

        /** Where in {@link #recentShapes} the next frame's shape goes. */
        int nextShape;

        /** How many reads of text have named each Wi-Fi network. */
        final Map<WifiNetwork, Integer> wifiVotes = new HashMap<>();

        /** The Wi-Fi network the latest read named, which wins a tie, or null. */
        @Nullable
        WifiNetwork latestWifi;

        /** The words text's latest read said, or null for anything but text. */
        @Nullable
        Set<String> lastWords;

        /** Whether it has been offered, after which it is kept through misses. */
        boolean offered;

        /** Whether the frame being taken holds it. */
        boolean seenThisFrame;

        Track(long id, @NonNull FramingAnalysis.Finding finding) {
            this.id = id;
            this.key = finding.key;
            this.latest = finding;
            this.corners = finding.corners.clone();
            this.confidence = finding.confidence;
            noteShape(finding.documentType);
            vote(finding);
        }

        /** Takes a later frame's finding of it. */
        void see(@NonNull FramingAnalysis.Finding finding) {
            latest = finding;
            for (int i = 0; i < 8; i++) {
                corners[i] += (finding.corners[i] - corners[i]) * SMOOTHING;
            }
            confidence += (finding.confidence - confidence) * SMOOTHING;
            noteShape(finding.documentType);
            vote(finding);
        }

        /**
         * Whether a fresh read of text says something else: it shares under
         * {@link #SAME_TEXT_WORDS} of the shorter one's words with the last read.
         */
        boolean isOtherText(@NonNull FramingAnalysis.Finding finding) {
            if (finding.kind != Suggestion.TEXT || !finding.fresh || finding.text == null
                    || lastWords == null) {
                return false;
            }
            Set<String> words = wordSet(finding.text);
            int fewer = Math.min(words.size(), lastWords.size());
            if (fewer == 0) {
                return words.size() != lastWords.size();
            }
            int shared = 0;
            for (String word : words) {
                if (lastWords.contains(word)) {
                    shared++;
                }
            }
            return shared < fewer * SAME_TEXT_WORDS;
        }

        /** Counts the Wi-Fi network a fresh read of text named; a carried one was counted. */
        private void vote(@NonNull FramingAnalysis.Finding finding) {
            if (finding.fresh && finding.text != null) {
                lastWords = wordSet(finding.text);
            }
            if (!finding.fresh || finding.wifi == null) {
                return;
            }
            Integer votes = wifiVotes.get(finding.wifi);
            wifiVotes.put(finding.wifi, votes == null ? 1 : votes + 1);
            latestWifi = finding.wifi;
        }

        /** Notes the shape a frame that held it saw, over the oldest once the ring is full. */
        private void noteShape(@Suggestion.DocumentType int type) {
            recentShapes[nextShape] = type;
            nextShape = (nextShape + 1) % SHAPE_FRAMES;
            shapesHeld = Math.min(SHAPE_FRAMES, shapesHeld + 1);
        }

        /** Notes whether the frame just taken held it. */
        void recordFrame() {
            framesSinceFirstSeen = Math.min(RECENT_FRAMES, framesSinceFirstSeen + 1);
            recent = ((recent << 1) | (seenThisFrame ? 1 : 0)) & ((1 << RECENT_FRAMES) - 1);
            if (seenThisFrame) {
                hits++;
                misses = 0;
            } else {
                hits = 0;
                misses++;
            }
        }

        /** Whether it's seen steadily enough to offer, or was offered and isn't yet forgotten. */
        boolean shouldOffer() {
            if (offered) {
                return true;
            }
            int needed = latest.kind == Suggestion.DOCUMENT ? DOCUMENT_FRAMES_TO_OFFER : 1;
            return hits >= needed;
        }

        /** What is offered for it now. */
        @NonNull
        Suggestion toSuggestion() {
            float steadiness = Integer.bitCount(recent) / (float) framesSinceFirstSeen;
            return new Suggestion(id, latest.kind, latest.barcode, documentType(), latest.text,
                    wifi(), corners, Math.max(0f, Math.min(1f, confidence * steadiness)));
        }

        /** The Wi-Fi network most reads of text have named, or null if none has. */
        @Nullable
        private WifiNetwork wifi() {
            WifiNetwork best = latestWifi;
            int most = best == null ? 0 : wifiVotes.get(best);
            for (Map.Entry<WifiNetwork, Integer> entry : wifiVotes.entrySet()) {
                if (entry.getValue() > most) {
                    best = entry.getKey();
                    most = entry.getValue();
                }
            }
            return best;
        }

        /**
         * The shape most of the latest frames to hold it saw, for a document, or for text the
         * shape of what it was read off, which may be none. A tie, before the ring is full, goes
         * to the shape seen last.
         */
        @Suggestion.DocumentType
        private int documentType() {
            if (latest.kind == Suggestion.BARCODE) {
                return Suggestion.DOCUMENT_NONE;
            }
            int[] votes = new int[Suggestion.DOCUMENT_CARD + 1];
            int most = 0;
            for (int i = 0; i < shapesHeld; i++) {
                most = Math.max(most, ++votes[recentShapes[i]]);
            }
            // Newest first, so of the shapes tied for the most, the latest wins.
            for (int back = 1; back <= shapesHeld; back++) {
                int type = recentShapes[(nextShape - back + SHAPE_FRAMES) % SHAPE_FRAMES];
                if (votes[type] == most) {
                    return type;
                }
            }
            return latest.documentType;
        }
    }
}
