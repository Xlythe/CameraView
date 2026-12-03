package com.xlythe.view.camera;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Log;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresPermission;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Listens for phrases the app chooses, such as "cheese" for a picture or "record video", and
 * reports each one it hears: the voice commands of Samsung's camera, as a piece an app wires to
 * whatever each phrase should do. It runs no UI of its own and says nothing; the phrases, in the
 * user's language, are the app's.
 *
 * <p>It uses the platform's speech recognizer, the one on the device where there is one, and
 * otherwise the default recognizer asked to work offline. It listens again after each stretch of
 * speech and each silence, until {@link #stop()}. A phrase is heard as a whole word or words
 * anywhere in what was said, whatever the case and punctuation, so "say cheese!" is "cheese" and
 * "cheesecake" is not.</p>
 *
 * <p>The recognizer takes the microphone, which a recording needs too: stop listening before
 * starting a recording, and start again once it ends. It needs
 * {@link Manifest.permission#RECORD_AUDIO}, and an app targeting API 30 or above has to name the
 * recognizer service, {@code android.speech.RecognitionService}, in its manifest's
 * {@code <queries>} for the default recognizer to be found.</p>
 */
@MainThread
public final class VoiceCommands {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    /** How many guesses at what was said the recognizer is asked for, each searched for phrases. */
    private static final int MAX_RESULTS = 5;

    /** The first wait before listening again after the recognizer fails. */
    @VisibleForTesting
    static final long FIRST_RETRY_MILLIS = 500;

    /** The longest wait between attempts, which a recognizer that keeps failing settles at. */
    @VisibleForTesting
    static final long MAX_RETRY_MILLIS = 8_000;

    /** Hears the phrases. */
    public interface Listener {
        /**
         * Called on the main thread as a phrase is heard, with the phrase exactly as it was given
         * to {@link VoiceCommands}. Listening carries on.
         */
        @UiThread
        void onPhraseHeard(@NonNull String phrase);

        /**
         * Called on the main thread when listening stops by itself: the microphone permission was
         * taken away, or no recognizer on the device understands the user's language. Not called
         * for {@link #stop()}.
         */
        @UiThread
        default void onListeningStopped() {}
    }

    /** Makes the recognizers, which a test stands in for. */
    @VisibleForTesting
    interface RecognizerFactory {
        /** Makes a recognizer, on the device where {@code onDevice} and there is one. */
        @NonNull
        SpeechRecognizer create(@NonNull Context context, boolean onDevice);
    }

    /** Where the recognizers come from. */
    private final RecognizerFactory mRecognizers;
    /** Used to make recognizers and check the permission. */
    private final Context mContext;
    /** The phrases as the app gave them, reported back as given. */
    private final List<String> mPhrases;
    /** Each of {@link #mPhrases}, normalized for matching, at the same index. */
    private final List<String> mNormalizedPhrases;
    /** The language the phrases and what is heard are lowercased in. */
    private final Locale mLocale;
    /** Hears the phrases. */
    private final Listener mListener;
    /** Where retries wait, on the main thread. */
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    /** Listens again, after a pause following a failure. */
    private final Runnable mRetry = this::listen;

    /** The recognizer in use, or null while stopped. */
    @Nullable
    private SpeechRecognizer mRecognizer;
    /** Whether {@link #mRecognizer} is the on-device one. */
    private boolean mOnDevice;
    /** Whether the on-device recognizer turned the user's language down, so it is not tried again. */
    private boolean mOnDeviceDeclined;
    /** Whether the app asked to listen and has not asked to stop. */
    private boolean mListening;
    /**
     * Counts listening sessions, so a callback from one that was cancelled or replaced is told
     * apart from one for the session under way.
     */
    private int mSession;
    /** How long the next retry waits after a failure. */
    private long mRetryMillis = FIRST_RETRY_MILLIS;

    /**
     * @param phrases what to listen for, in the user's language; each a word or a few
     * @throws IllegalArgumentException if there are no phrases, or one is blank
     */
    public VoiceCommands(@NonNull Context context, @NonNull Collection<String> phrases,
            @NonNull Listener listener) {
        this(context, phrases, listener, VoiceCommands::createRecognizer);
    }

    @VisibleForTesting
    VoiceCommands(@NonNull Context context, @NonNull Collection<String> phrases,
            @NonNull Listener listener, @NonNull RecognizerFactory recognizers) {
        if (phrases.isEmpty()) {
            throw new IllegalArgumentException("Give at least one phrase to listen for");
        }
        mContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        mLocale = Locale.getDefault();
        mPhrases = Collections.unmodifiableList(new ArrayList<>(phrases));
        List<String> normalized = new ArrayList<>(mPhrases.size());
        for (String phrase : mPhrases) {
            String words = normalize(phrase, mLocale);
            if (words.isEmpty()) {
                throw new IllegalArgumentException("A phrase needs a word in it: '" + phrase + "'");
            }
            normalized.add(words);
        }
        mNormalizedPhrases = Collections.unmodifiableList(normalized);
        mListener = listener;
        mRecognizers = recognizers;
    }

    /** Whether this device has a speech recognizer an app can use. */
    public static boolean isAvailable(@NonNull Context context) {
        if (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            return true;
        }
        return SpeechRecognizer.isRecognitionAvailable(context);
    }

    /**
     * Starts listening, until {@link #stop()}. Does nothing if already listening.
     *
     * @return whether it is listening: false without the microphone permission or a recognizer
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    public boolean start() {
        if (mListening) {
            return true;
        }
        if (!PermissionChecker.hasPermissions(mContext, Manifest.permission.RECORD_AUDIO)) {
            Log.w(TAG, "Voice commands need the RECORD_AUDIO permission");
            return false;
        }
        if (!isAvailable(mContext)) {
            Log.w(TAG, "This device has no speech recognizer for voice commands");
            return false;
        }
        mListening = true;
        mRetryMillis = FIRST_RETRY_MILLIS;
        listen();
        return true;
    }

    /** Stops listening and lets the microphone go. Does nothing if not listening. */
    public void stop() {
        mListening = false;
        mHandler.removeCallbacks(mRetry);
        mSession++;
        releaseRecognizer();
    }

    /** Whether it is listening, between {@link #start()} and {@link #stop()}. */
    public boolean isListening() {
        return mListening;
    }

    /** The phrases listened for, as they were given. */
    @NonNull
    public List<String> getPhrases() {
        return mPhrases;
    }

    /** Starts a listening session, making a recognizer first if there is none. */
    private void listen() {
        if (!mListening) {
            return;
        }
        if (mRecognizer == null) {
            mOnDevice = Build.VERSION.SDK_INT >= 31 && !mOnDeviceDeclined
                    && SpeechRecognizer.isOnDeviceRecognitionAvailable(mContext);
            try {
                mRecognizer = mRecognizers.create(mContext, mOnDevice);
            } catch (RuntimeException error) {
                Log.w(TAG, "A speech recognizer could not be made", error);
                retryLater(true /* recreate */);
                return;
            }
        }
        int session = ++mSession;
        mRecognizer.setRecognitionListener(new SessionListener(session));
        try {
            mRecognizer.startListening(recognizerIntent());
        } catch (RuntimeException error) {
            Log.w(TAG, "The speech recognizer would not start", error);
            retryLater(true /* recreate */);
        }
    }

    /** What a session asks the recognizer for. */
    private Intent recognizerIntent() {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, MAX_RESULTS)
                .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, mContext.getPackageName());
        if (Build.VERSION.SDK_INT >= 23) {
            intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            // Leans the recognizer towards the phrases, which are often not everyday words.
            intent.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS,
                    new ArrayList<>(mPhrases));
        }
        return intent;
    }

    /** Hears one session, ignoring it once another has started or listening has stopped. */
    private final class SessionListener implements RecognitionListener {
        /** Which session this is, from {@link #mSession}. */
        private final int mId;

        SessionListener(int id) {
            mId = id;
        }

        /** Whether this is the session under way. */
        private boolean isCurrent() {
            return mListening && mId == mSession;
        }

        @Override
        public void onReadyForSpeech(Bundle params) {
            if (isCurrent()) {
                // The recognizer is working again, so the next failure starts the waits afresh.
                mRetryMillis = FIRST_RETRY_MILLIS;
            }
        }

        @Override
        public void onBeginningOfSpeech() {}

        @Override
        public void onRmsChanged(float rmsdB) {}

        @Override
        public void onBufferReceived(byte[] buffer) {}

        @Override
        public void onEndOfSpeech() {}

        @Override
        public void onError(int error) {
            if (isCurrent()) {
                onSessionError(error);
            }
        }

        @Override
        public void onResults(Bundle results) {
            if (!isCurrent()) {
                return;
            }
            if (!report(results)) {
                // Nothing worth reporting was said; the next session starts at once.
                mHandler.post(VoiceCommands.this::listen);
            }
        }

        @Override
        public void onPartialResults(Bundle partialResults) {
            if (isCurrent()) {
                report(partialResults);
            }
        }

        @Override
        public void onEvent(int eventType, Bundle params) {}
    }

    /**
     * Reports the first phrase in what was heard, if any, and moves on to a new session so the
     * rest of the same utterance is not reported again.
     *
     * @return whether a phrase was heard
     */
    private boolean report(@Nullable Bundle results) {
        String phrase = findPhrase(heard(results));
        if (phrase == null) {
            return false;
        }
        // The session's later partial and final results repeat what was just heard.
        mSession++;
        SpeechRecognizer recognizer = mRecognizer;
        if (recognizer != null) {
            recognizer.cancel();
        }
        mHandler.post(this::listen);
        mListener.onPhraseHeard(phrase);
        return true;
    }

    /** The recognizer's guesses at what was said. */
    @NonNull
    private static List<String> heard(@Nullable Bundle results) {
        if (results == null) {
            return Collections.emptyList();
        }
        List<String> guesses = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return guesses != null ? guesses : Collections.<String>emptyList();
    }

    /** The first phrase, in the order they were given, that any guess has in it, or null. */
    @Nullable
    private String findPhrase(@NonNull List<String> guesses) {
        for (int i = 0; i < mPhrases.size(); i++) {
            for (String guess : guesses) {
                if (guess != null
                        && containsPhrase(normalize(guess, mLocale), mNormalizedPhrases.get(i))) {
                    return mPhrases.get(i);
                }
            }
        }
        return null;
    }

    /** Decides what a failed session leads to. */
    private void onSessionError(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_NO_MATCH:
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                // Silence, or nothing it could make out: the ordinary end of a session.
                mHandler.post(this::listen);
                return;
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                Log.w(TAG, "The microphone permission was taken away; voice commands stop");
                giveUp();
                return;
            case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED:
            case SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE:
                if (mOnDevice) {
                    // The default recognizer may know the language the one on the device does
                    // not.
                    mOnDeviceDeclined = true;
                    releaseRecognizer();
                    mHandler.post(this::listen);
                } else {
                    Log.w(TAG, "No speech recognizer here understands " + mLocale);
                    giveUp();
                }
                return;
            case SpeechRecognizer.ERROR_CLIENT:
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
            case SpeechRecognizer.ERROR_SERVER_DISCONNECTED:
                // The connection to the recognizer is no longer to be trusted.
                retryLater(true /* recreate */);
                return;
            default:
                // The microphone is busy, the network is out, or the recognizer is overloaded:
                // things that pass, so it waits, longer each time, and tries again.
                retryLater(false /* recreate */);
        }
    }

    /** Listens again after a wait that doubles with each failure in a row. */
    private void retryLater(boolean recreate) {
        if (recreate) {
            releaseRecognizer();
        }
        mHandler.removeCallbacks(mRetry);
        mHandler.postDelayed(mRetry, mRetryMillis);
        mRetryMillis = Math.min(mRetryMillis * 2, MAX_RETRY_MILLIS);
    }

    /** Stops for good, and tells the app. */
    private void giveUp() {
        stop();
        mListener.onListeningStopped();
    }

    private void releaseRecognizer() {
        SpeechRecognizer recognizer = mRecognizer;
        mRecognizer = null;
        if (recognizer != null) {
            try {
                recognizer.cancel();
            } catch (RuntimeException error) {
                // A recognizer whose service has gone is destroyed all the same.
            }
            recognizer.destroy();
        }
    }

    /** Makes the platform's recognizer, the one on the device if asked. */
    @NonNull
    private static SpeechRecognizer createRecognizer(@NonNull Context context, boolean onDevice) {
        if (onDevice && Build.VERSION.SDK_INT >= 31) {
            return SpeechRecognizer.createOnDeviceSpeechRecognizer(context);
        }
        return SpeechRecognizer.createSpeechRecognizer(context);
    }

    /**
     * Lowercases text and reduces it to its words, each separated by one space, so a phrase and
     * what was heard compare whatever their case and punctuation.
     */
    @VisibleForTesting
    @NonNull
    static String normalize(@NonNull String text, @NonNull Locale locale) {
        String lower = text.toLowerCase(locale);
        StringBuilder words = new StringBuilder(lower.length());
        boolean space = false;
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                if (space && words.length() > 0) {
                    words.append(' ');
                }
                space = false;
                words.append(c);
            } else if (Character.getType(c) == Character.NON_SPACING_MARK
                    || Character.getType(c) == Character.COMBINING_SPACING_MARK) {
                // Part of the letter before it, as in Hindi or Thai.
                words.append(c);
            } else {
                space = true;
            }
        }
        return words.toString();
    }

    /**
     * Whether normalized speech has a normalized phrase in it as whole words. In a script written
     * without spaces between words, as Chinese, Japanese and Thai are, any run of the phrase's
     * characters counts, since nothing marks where a word ends.
     */
    @VisibleForTesting
    static boolean containsPhrase(@NonNull String heard, @NonNull String phrase) {
        for (int at = heard.indexOf(phrase); at >= 0; at = heard.indexOf(phrase, at + 1)) {
            int end = at + phrase.length();
            boolean startsWord = at == 0 || heard.charAt(at - 1) == ' '
                    || (isUnspaced(heard.charAt(at - 1)) && isUnspaced(phrase.charAt(0)));
            boolean endsWord = end == heard.length() || heard.charAt(end) == ' '
                    || (isUnspaced(heard.charAt(end))
                            && isUnspaced(phrase.charAt(phrase.length() - 1)));
            if (startsWord && endsWord) {
                return true;
            }
        }
        return false;
    }

    /** Whether a character belongs to a script written without spaces between words. */
    private static boolean isUnspaced(char c) {
        Character.UnicodeBlock block = Character.UnicodeBlock.of(c);
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                || block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
                || block == Character.UnicodeBlock.HIRAGANA
                || block == Character.UnicodeBlock.KATAKANA
                || block == Character.UnicodeBlock.KATAKANA_PHONETIC_EXTENSIONS
                || block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
                || block == Character.UnicodeBlock.THAI
                || block == Character.UnicodeBlock.LAO
                || block == Character.UnicodeBlock.KHMER
                || block == Character.UnicodeBlock.MYANMAR;
    }
}
