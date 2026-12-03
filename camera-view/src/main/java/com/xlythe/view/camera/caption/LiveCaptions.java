package com.xlythe.view.camera.caption;

import android.Manifest;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.AudioFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.IntDef;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RequiresPermission;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Captions a conversation as it happens, and translates it, for two people who don't share a
 * language.
 *
 * <pre>{@code
 * LiveCaptions captions = new LiveCaptions(context);
 * captions.setTranslationLanguage(Locale.JAPANESE);
 * captions.setOnLiveCaptionListener(new LiveCaptions.OnLiveCaptionListener() {
 *     public void onLiveCaption(LiveCaption caption) {
 *         show(caption.getIndex(), caption.getText(), caption.getTranslation());
 *     }
 *     public void onFailed(int error) {}
 * });
 * captions.start();
 * }</pre>
 *
 * <p>Words arrive while the sentence is still being spoken, and the same line is reported again
 * as more is heard, so a caller replaces the line with the same {@link LiveCaption#getIndex}
 * rather than appending. Captioning carries on through silences until {@link #stop}.</p>
 *
 * <p>{@link #start()} listens to the microphone: the near side of a call.
 * {@link #start(AudioFormat)} listens to audio the app writes in, such as the far side of a call.
 * Nothing here needs a camera, so each side of a call gets its own LiveCaptions.
 * The on-device recognizer is used where there is one, and the default recognizer when the
 * on-device one lacks the language. Both are asked to stay offline, but the default one may use
 * the network for a language it hasn't downloaded.</p>
 *
 * <p>Translation runs on the device, and needs no library. The device's translation service
 * holds the languages; {@link #isTranslationSupported} says whether it has a pair and
 * {@link #getTranslationSettingsIntent} is where the user downloads one. Without one, lines
 * arrive untranslated and {@link OnLiveCaptionListener#onTranslationAvailable} says so.</p>
 */
public final class LiveCaptions {
    /** Tag for logging. */
    private static final String TAG = "LiveCaptions";

    /** Why captioning stopped. */
    @IntDef({ERROR_UNSUPPORTED, ERROR_PERMISSION, ERROR_LANGUAGE_UNAVAILABLE, ERROR_RECOGNIZER})
    @Retention(RetentionPolicy.SOURCE)
    public @interface Error {}

    /** The device has no speech recognizer. */
    public static final int ERROR_UNSUPPORTED = 1;
    /** The recognizer wasn't allowed the microphone. */
    public static final int ERROR_PERMISSION = 2;
    /** The recognizer doesn't have the spoken language, or hasn't downloaded it. */
    public static final int ERROR_LANGUAGE_UNAVAILABLE = 3;
    /** The recognizer failed, or kept failing without hearing anything. */
    public static final int ERROR_RECOGNIZER = 4;

    /**
     * The pause before listening again after a phrase ends. Short, since it is the gap between
     * sentences, but not zero, so a recognizer that fails at once doesn't spin the main thread.
     */
    @VisibleForTesting static final long RESTART_DELAY_MS = 150L;

    /** Failures in a row, with nothing heard between them, after which the recognizer is broken. */
    @VisibleForTesting static final int MAX_CONSECUTIVE_FAILURES = 20;

    /** Asks the translation service which languages it holds, which blocks, off the main thread. */
    private static final Executor TRANSLATION_CHECKS = Executors.newSingleThreadExecutor(
            runnable -> {
                Thread thread = new Thread(runnable, "CameraView-Translation");
                thread.setDaemon(true);
                return thread;
            });

    /** Hears what is said as it is said, on the main thread. */
    public interface OnLiveCaptionListener {
        /**
         * A line, new or a later report of one already shown. Show it in place of whatever was
         * shown for the same {@link LiveCaption#getIndex}.
         */
        @UiThread
        void onLiveCaption(@NonNull LiveCaption caption);

        /**
         * Whether lines will be translated, heard once after captioning starts when a
         * translation language is set. Lines arrive either way.
         */
        @UiThread
        default void onTranslationAvailable(boolean available) {}

        /**
         * Captioning stopped, and won't start again by itself. Not heard for silences or words
         * the recognizer couldn't make out, which captioning carries on through.
         */
        @UiThread
        void onFailed(@Error int error);
    }

    /** A translator from the spoken language into the translation language. */
    interface Translation {
        /**
         * Translates a line, reporting nothing if it can't.
         *
         * @param replacesPending true for a line still being spoken, whose newer words make the
         *     translation in flight for its older words out of date
         */
        @MainThread
        void translate(@NonNull String text, boolean replacesPending,
                @NonNull OnTranslated callback);

        /** Releases the translator. Nothing is reported afterwards. */
        @MainThread
        void close();
    }

    /** Hears a translation, on the main thread. */
    interface OnTranslated {
        void onTranslated(@NonNull String translation);
    }

    /** Hears whether a translator could be made, on the main thread. */
    interface TranslationCallback {
        void onTranslation(@Nullable Translation translation);
    }

    /** Makes translators. */
    interface Translations {
        @MainThread
        void create(@NonNull Context context, @NonNull Locale from, @NonNull Locale to,
                @NonNull Executor executor, @NonNull TranslationCallback callback);
    }

    /** Says whether the device's translation service holds a pair of languages. */
    interface TranslationReadiness {
        @WorkerThread
        boolean isReady(@NonNull Context context, @NonNull Locale from, @NonNull Locale to);
    }

    /** The application context, for the recognizer and translator. */
    @NonNull private final Context mContext;
    /** Makes the translator. */
    @NonNull private final Translations mTranslations;
    /** Where callbacks are posted. */
    @NonNull private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    /** The language being spoken. */
    @NonNull private Locale mLanguage = Locale.getDefault();
    /** The language to translate into, or null for none. */
    @Nullable private Locale mTranslationLanguage;
    /** Hears the captions. */
    @Nullable private OnLiveCaptionListener mListener;

    /** Whether captioning is running. */
    private boolean mRunning;
    /** The recognizer, while captioning runs. */
    @Nullable private SpeechRecognizer mRecognizer;
    /** What the recognizer is started with, again after every phrase. */
    @Nullable private Intent mRequest;
    /** The read end of the pipe the app's audio arrives through, or null for the microphone. */
    @Nullable private ParcelFileDescriptor mAudio;
    /** The stream handed to the app, closed by it when its audio ends. */
    @Nullable private CaptionAudio mAudioStream;
    /** The translator, once one is ready. */
    @Nullable private Translation mTranslation;
    /** Starts the recognizer again after a phrase. */
    @NonNull private final Runnable mListen = this::listen;
    /** When captioning started, on the elapsed realtime clock. */
    private long mStartedAt;
    /** When the line being heard began, in milliseconds since captioning started. */
    private long mLineStartMs;
    /** The index of the line being heard. */
    private int mLineIndex;
    /** Whether anything has been reported for the line being heard. */
    private boolean mLineReported;
    /** The words last reported for the line being heard, so a repeat isn't reported again. */
    @Nullable private String mLastText;
    /** The words of the line settled last, so a late partial of them isn't a new line. */
    @Nullable private String mLastSettled;
    /** How many times in a row the recognizer has failed without hearing anything. */
    private int mConsecutiveFailures;
    /** Lines whose translation of their final text is still to come. */
    @NonNull private final Set<Integer> mAwaitingFinalTranslation = new HashSet<>();
    /** Counts reports of the line being heard, so an old translation of it can be dropped. */
    private int mLineVersion;
    /** Counts starts, so a translator made for an earlier one is let go. */
    private int mSession;

    public LiveCaptions(@NonNull Context context) {
        this(context, whenReady((ctx, from, to) -> Build.VERSION.SDK_INT >= 31
                        && LiveTranslation.isReady(ctx, from, to),
                (ctx, from, to, executor, callback) -> {
                    if (Build.VERSION.SDK_INT >= 31) {
                        LiveTranslation.create(ctx, from, to, executor, callback);
                    } else {
                        executor.execute(() -> callback.onTranslation(null));
                    }
                }, TRANSLATION_CHECKS));
    }

    @VisibleForTesting
    LiveCaptions(@NonNull Context context, @NonNull Translations translations) {
        mContext = context.getApplicationContext();
        mTranslations = translations;
    }

    /**
     * Makes translators only for a pair the translation service lists as on the device, so
     * {@link OnLiveCaptionListener#onTranslationAvailable} agrees with
     * {@link #isTranslationSupported}. A service can hand out a translator for a pair it can't
     * translate: Samsung's lists no pairs, yet makes a translator for any, and answers every
     * request with an error.
     *
     * @param checks where the service is asked, since asking blocks
     */
    @VisibleForTesting
    @NonNull
    static Translations whenReady(@NonNull TranslationReadiness readiness,
            @NonNull Translations translations, @NonNull Executor checks) {
        return (context, from, to, executor, callback) -> checks.execute(() -> {
            if (readiness.isReady(context, from, to)) {
                executor.execute(() -> translations.create(context, from, to, executor, callback));
            } else {
                Log.i(TAG, "The translation service doesn't hold " + from + " to " + to);
                executor.execute(() -> callback.onTranslation(null));
            }
        });
    }

    /** Whether this device has a speech recognizer to caption with. */
    @AnyThread
    public static boolean isSupported(@NonNull Context context) {
        return (Build.VERSION.SDK_INT >= 31
                && SpeechRecognizer.isOnDeviceRecognitionAvailable(context))
                || SpeechRecognizer.isRecognitionAvailable(context);
    }

    /**
     * Whether this device can translate from one language to another now, without downloading
     * either. Blocks while the device's translation service answers, which can take seconds.
     */
    @WorkerThread
    @RequiresApi(31)
    public static boolean isTranslationSupported(@NonNull Context context, @NonNull Locale from,
            @NonNull Locale to) {
        return LiveTranslation.isReady(context, from, to);
    }

    /**
     * Where the user downloads translation languages, for when {@link #isTranslationSupported}
     * says no, or null if the device has nowhere.
     */
    @AnyThread
    @Nullable
    @RequiresApi(31)
    public static PendingIntent getTranslationSettingsIntent(@NonNull Context context) {
        return LiveTranslation.settingsIntent(context);
    }

    /** The language being spoken. The device's language unless set. Set before starting. */
    @MainThread
    public void setLanguage(@NonNull Locale language) {
        mLanguage = language;
    }

    /** The language to translate each line into, or null for none. Set before starting. */
    @MainThread
    @RequiresApi(31)
    public void setTranslationLanguage(@Nullable Locale language) {
        mTranslationLanguage = language;
    }

    /** Sets what hears the captions. */
    @MainThread
    public void setOnLiveCaptionListener(@Nullable OnLiveCaptionListener listener) {
        mListener = listener;
    }

    /** Whether captioning is running. */
    @MainThread
    public boolean isRunning() {
        return mRunning;
    }

    /** Starts captioning what the microphone hears, stopping any captioning already running. */
    @MainThread
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    public void start() {
        stop();
        begin(request());
    }

    /**
     * Starts captioning audio the app writes in, such as the far side of a call, stopping any
     * captioning already running. Write the audio to the stream this returns as it arrives, as
     * little-endian samples, interleaved if stereo, and close it when the audio ends;
     * captioning stops once the last of it has been heard. A write after captioning stops fails
     * rather than waits.
     *
     * @param format the audio's sample rate and channels, and
     *     {@link AudioFormat#ENCODING_PCM_16BIT}
     * @return where to write the audio, or null if the device can't caption it, in which case
     *     the listener hears why
     * @throws IllegalArgumentException if the format isn't 16-bit PCM, has no sample rate, or
     *     isn't mono or stereo
     */
    @MainThread
    @Nullable
    @RequiresApi(33)
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    public OutputStream start(@NonNull AudioFormat format) {
        if (format.getEncoding() != AudioFormat.ENCODING_PCM_16BIT) {
            throw new IllegalArgumentException("The audio must be ENCODING_PCM_16BIT");
        }
        if (format.getSampleRate() <= 0) {
            throw new IllegalArgumentException("The audio needs a sample rate");
        }
        int channels = format.getChannelCount();
        if (channels != 1 && channels != 2) {
            throw new IllegalArgumentException("The audio must be mono or stereo");
        }
        stop();
        ParcelFileDescriptor[] pipe;
        try {
            pipe = ParcelFileDescriptor.createPipe();
        } catch (IOException e) {
            Log.w(TAG, "Unable to open a pipe to the recognizer", e);
            report(ERROR_RECOGNIZER);
            return null;
        }
        Intent request = request()
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING,
                        AudioFormat.ENCODING_PCM_16BIT)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE,
                        format.getSampleRate())
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, channels)
                // A recognizer reading audio from an app doesn't end a phrase on a pause, as it
                // does on the microphone, so without segments a line would grow until the audio
                // ends. A segmented session settles each phrase as a segment, and runs until the
                // audio does.
                .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION,
                        RecognizerIntent.EXTRA_AUDIO_SOURCE);
        mAudio = pipe[0];
        CaptionAudio stream = new CaptionAudio(pipe[1]);
        mAudioStream = stream;
        if (!begin(request)) {
            try {
                stream.close();
            } catch (IOException e) {
                Log.d(TAG, "The audio pipe was already closed");
            }
            return null;
        }
        return stream;
    }

    /** Stops captioning and releases the recognizer and translator. Nothing is heard after. */
    @MainThread
    public void stop() {
        mRunning = false;
        mRequest = null;
        mMainHandler.removeCallbacks(mListen);
        releaseRecognizer();
        Translation translation = mTranslation;
        mTranslation = null;
        if (translation != null) {
            translation.close();
        }
        mAwaitingFinalTranslation.clear();
        closeAudio();
    }

    /** Cancels and releases the recognizer, if there is one. */
    @MainThread
    private void releaseRecognizer() {
        SpeechRecognizer recognizer = mRecognizer;
        mRecognizer = null;
        if (recognizer == null) {
            return;
        }
        try {
            recognizer.cancel();
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to cancel the recognizer", e);
        }
        try {
            recognizer.destroy();
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to release the recognizer", e);
        }
    }

    /** The request for one phrase, from the microphone unless the caller adds a source. */
    @NonNull
    private Intent request() {
        return new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag(mLanguage))
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
    }

    /** Creates the recognizer and starts listening. Returns false, having reported, if it can't. */
    @MainThread
    private boolean begin(@NonNull Intent request) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("LiveCaptions runs on the main thread");
        }
        if (!isSupported(mContext)) {
            Log.w(TAG, "This device has no speech recognizer");
            closeAudio();
            report(ERROR_UNSUPPORTED);
            return false;
        }
        boolean onDevice = Build.VERSION.SDK_INT >= 31
                && SpeechRecognizer.isOnDeviceRecognitionAvailable(mContext);
        if (!createRecognizer(onDevice)) {
            closeAudio();
            report(ERROR_RECOGNIZER);
            return false;
        }
        mRequest = request;
        mRunning = true;
        int session = ++mSession;
        mLastSettled = null;
        mStartedAt = SystemClock.elapsedRealtime();
        mLineIndex = 0;
        mLineReported = false;
        mLastText = null;
        mConsecutiveFailures = 0;
        Locale translateTo = mTranslationLanguage;
        if (translateTo != null) {
            mTranslations.create(mContext, mLanguage, translateTo, mMainHandler::post,
                    translation -> onTranslationReady(session, translation));
        }
        listen();
        return true;
    }

    /**
     * Creates a recognizer, on-device or the device's default, and listens to it. Returns false
     * if the device wouldn't create one.
     */
    @MainThread
    private boolean createRecognizer(boolean onDevice) {
        SpeechRecognizer recognizer;
        try {
            recognizer = onDevice && Build.VERSION.SDK_INT >= 31
                    ? SpeechRecognizer.createOnDeviceSpeechRecognizer(mContext)
                    : SpeechRecognizer.createSpeechRecognizer(mContext);
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to create a speech recognizer", e);
            return false;
        }
        recognizer.setRecognitionListener(new Listener(recognizer, onDevice));
        mRecognizer = recognizer;
        return true;
    }

    /** Keeps the translator if captioning is still running, and says whether there is one. */
    @MainThread
    private void onTranslationReady(int session, @Nullable Translation translation) {
        if (!mRunning || mSession != session) {
            // Stopped, or started again, while the translator was being made.
            if (translation != null) {
                translation.close();
            }
            return;
        }
        mTranslation = translation;
        OnLiveCaptionListener listener = mListener;
        if (listener != null) {
            listener.onTranslationAvailable(translation != null);
        }
    }

    /** Starts the recognizer on the next phrase. */
    @MainThread
    private void listen() {
        SpeechRecognizer recognizer = mRecognizer;
        Intent request = mRequest;
        if (!mRunning || recognizer == null || request == null) {
            return;
        }
        mLineStartMs = now();
        try {
            recognizer.startListening(request);
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to start listening", e);
            fail(ERROR_RECOGNIZER);
        }
    }

    /** What the recognizer hears, turned into lines. */
    private final class Listener implements RecognitionListener {
        /** The recognizer this listens to, so one already let go is ignored. */
        @NonNull private final SpeechRecognizer mListenerRecognizer;

        /** Whether it is the on-device recognizer, which may lack a language the default has. */
        private final boolean mListenerOnDevice;

        Listener(@NonNull SpeechRecognizer recognizer, boolean onDevice) {
            mListenerRecognizer = recognizer;
            mListenerOnDevice = onDevice;
        }

        @Override
        public void onBeginningOfSpeech() {
            if (current() && !mLineReported) {
                // Timed from the first sound rather than from when listening began, so a line
                // isn't stamped with the silence before it.
                mLineStartMs = now();
            }
        }

        @Override
        public void onPartialResults(Bundle partialResults) {
            String text = firstResult(partialResults);
            if (!current() || text == null || text.equals(mLastText)
                    || (!mLineReported && text.equalsIgnoreCase(mLastSettled))) {
                // The same words again, or a late partial of the phrase just settled, which the
                // API 37 emulator's recognizer sends after the segment that settles it.
                return;
            }
            mLastText = text;
            mConsecutiveFailures = 0;
            emit(text, false);
        }

        @Override
        public void onSegmentResults(@NonNull Bundle segmentResults) {
            if (!current()) {
                return;
            }
            // A segment is a settled phrase; the session carries on with the next.
            String text = firstResult(segmentResults);
            if (text == null && mLastText != null) {
                text = mLastText;
            }
            if (text != null) {
                mConsecutiveFailures = 0;
                emit(text, true);
            }
            nextLine();
        }

        @Override
        public void onEndOfSegmentedSession() {
            if (!current()) {
                return;
            }
            if (mLastText != null) {
                emit(mLastText, true);
                nextLine();
            }
            listenAgain();
        }

        @Override
        public void onResults(Bundle results) {
            if (!current()) {
                return;
            }
            String text = firstResult(results);
            if (text == null && mLastText != null) {
                // Some recognizers settle on nothing after reporting words; keep the words.
                text = mLastText;
            }
            if (text != null) {
                mConsecutiveFailures = 0;
                emit(text, true);
            }
            nextLine();
            listenAgain();
        }

        @Override
        public void onError(int error) {
            if (!current()) {
                return;
            }
            if (mLastText != null) {
                // The phrase ended without settling, but its words were shown; settle on them.
                emit(mLastText, true);
                nextLine();
            }
            int fatal = fatalError(error);
            if (fatal == ERROR_LANGUAGE_UNAVAILABLE && mListenerOnDevice
                    && SpeechRecognizer.isRecognitionAvailable(mContext)) {
                // The on-device recognizer and the default one keep their own languages, and a
                // device can have one without the other. The default one carries on, asked to
                // stay offline; audio from the app is still in the pipe for it.
                Log.i(TAG, "The on-device recognizer lacks " + mLanguage
                        + "; trying the default recognizer");
                releaseRecognizer();
                if (!createRecognizer(false)) {
                    fail(ERROR_RECOGNIZER);
                    return;
                }
                listen();
                return;
            }
            if (fatal != 0) {
                Log.w(TAG, "The recognizer stopped: error " + error);
                fail(fatal);
                return;
            }
            if (++mConsecutiveFailures > MAX_CONSECUTIVE_FAILURES) {
                Log.w(TAG, "The recognizer failed " + mConsecutiveFailures + " times in a row");
                fail(ERROR_RECOGNIZER);
                return;
            }
            listenAgain();
        }

        @Override public void onReadyForSpeech(Bundle params) {}
        @Override public void onRmsChanged(float rmsdB) {}
        @Override public void onBufferReceived(byte[] buffer) {}
        @Override public void onEndOfSpeech() {}
        @Override public void onEvent(int eventType, Bundle params) {}

        private boolean current() {
            return mRunning && mRecognizer == mListenerRecognizer;
        }
    }

    /** Moves on to the next line. */
    @MainThread
    private void nextLine() {
        if (mLineReported) {
            mLineIndex++;
        }
        mLineReported = false;
        mLastText = null;
        mLineVersion = 0;
    }

    /**
     * Listens for the next phrase, after a moment, unless the app has closed its audio, in which
     * case captioning has heard all there is.
     */
    @MainThread
    private void listenAgain() {
        CaptionAudio stream = mAudioStream;
        if (stream != null && stream.isClosed()) {
            stop();
            return;
        }
        mMainHandler.removeCallbacks(mListen);
        mMainHandler.postDelayed(mListen, RESTART_DELAY_MS);
    }

    /**
     * Reports a line, then asks for its translation. The words go out first, since translating
     * takes longer than hearing, and the translation follows as another report of the line.
     */
    @MainThread
    private void emit(@NonNull String text, boolean settled) {
        int index = mLineIndex;
        int version = ++mLineVersion;
        mLineReported = true;
        if (settled) {
            mLastSettled = text;
        }
        LiveCaption caption = new LiveCaption(index, text, null, settled, mLineStartMs, now());
        OnLiveCaptionListener listener = mListener;
        if (listener != null) {
            listener.onLiveCaption(caption);
        }
        Translation translation = mTranslation;
        if (translation == null) {
            return;
        }
        if (settled) {
            mAwaitingFinalTranslation.add(index);
        }
        translation.translate(text, !settled, translated -> {
            boolean latest = settled
                    ? mAwaitingFinalTranslation.remove(index)
                    : index == mLineIndex && version == mLineVersion;
            OnLiveCaptionListener current = mListener;
            // A translation of words that have since changed, or of a line since stopped, is
            // out of date before it arrives.
            if (latest && mRunning && current != null) {
                current.onLiveCaption(caption.withTranslation(translated));
            }
        });
    }

    /** What a recognizer error means for captioning, or 0 to carry on through it. */
    private static int fatalError(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                return ERROR_PERMISSION;
            case 12: // SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, from API 31.
            case 13: // SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, from API 31.
                return ERROR_LANGUAGE_UNAVAILABLE;
            default:
                // A silence, words it couldn't place, a busy or disconnected recognizer: what a
                // conversation is full of, and what captioning carries on through.
                return 0;
        }
    }

    @Nullable
    private static String firstResult(@Nullable Bundle results) {
        if (results == null) {
            return null;
        }
        List<String> texts = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (texts == null || texts.isEmpty() || texts.get(0) == null) {
            return null;
        }
        String text = texts.get(0).trim();
        return text.isEmpty() ? null : text;
    }

    /** A BCP 47 tag, which is what a recognizer reads. Locale#toLanguageTag needs API 21. */
    @NonNull
    static String languageTag(@NonNull Locale locale) {
        if (Build.VERSION.SDK_INT >= 21) {
            return locale.toLanguageTag();
        }
        return locale.getCountry().isEmpty()
                ? locale.getLanguage() : locale.getLanguage() + "-" + locale.getCountry();
    }

    /** Milliseconds since captioning started. */
    private long now() {
        return SystemClock.elapsedRealtime() - mStartedAt;
    }

    /** Stops, and tells the listener why. */
    @MainThread
    private void fail(@Error int error) {
        OnLiveCaptionListener listener = mListener;
        stop();
        if (listener != null) {
            listener.onFailed(error);
        }
    }

    /** Tells the listener captioning couldn't start, after the caller's call returns. */
    @MainThread
    private void report(@Error int error) {
        OnLiveCaptionListener listener = mListener;
        if (listener != null) {
            mMainHandler.post(() -> listener.onFailed(error));
        }
    }

    /** Stops taking the app's audio, and closes the read end of its pipe. */
    private void closeAudio() {
        ParcelFileDescriptor audio = mAudio;
        CaptionAudio stream = mAudioStream;
        mAudio = null;
        mAudioStream = null;
        if (stream != null) {
            stream.stop();
        }
        if (audio != null) {
            try {
                audio.close();
            } catch (IOException e) {
                Log.d(TAG, "The audio pipe was already closed");
            }
        }
    }

    /**
     * The stream the app writes its audio into, which knows when the app has closed it.
     *
     * <p>Writes go to a queue that a thread of its own drains into the pipe, rather than into the
     * pipe directly. A recognizer that stops can keep its end of the pipe open without reading,
     * as the API 37 emulator's do, and a write into a full pipe then never returns; this way the
     * app's thread is never the one left waiting, and a write after captioning stops fails at
     * once.</p>
     */
    private static final class CaptionAudio extends OutputStream {
        /** How long a write waits for room in the queue before checking for a stop. */
        private static final long OFFER_MS = 100;
        /** How many writes can wait for the recognizer to read. */
        private static final int CAPACITY = 256;
        /** Marks the end of the audio in the queue. */
        private static final byte[] END = new byte[0];

        /** The write end of the pipe to the recognizer. */
        @NonNull private final ParcelFileDescriptor mPipe;
        /** Writes waiting to go into the pipe. */
        @NonNull private final BlockingQueue<byte[]> mQueue = new ArrayBlockingQueue<>(CAPACITY);
        /** Whether the app has closed the stream. */
        private volatile boolean mClosed;
        /** Whether captioning has stopped, after which nothing more is written. */
        private volatile boolean mStopped;

        CaptionAudio(@NonNull ParcelFileDescriptor pipe) {
            mPipe = pipe;
            Thread pump = new Thread(this::pump, "CameraView-CaptionAudio");
            pump.setDaemon(true);
            pump.start();
        }

        boolean isClosed() {
            return mClosed;
        }

        /** Stops accepting audio, and lets the pump end once it can. */
        void stop() {
            mStopped = true;
            mQueue.clear();
            mQueue.offer(END);
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(@NonNull byte[] b, int off, int len) throws IOException {
            if (mClosed) {
                throw new IOException("The audio stream is closed");
            }
            if (len > 0) {
                enqueue(Arrays.copyOfRange(b, off, off + len));
            }
        }

        @Override
        public void close() throws IOException {
            if (mClosed) {
                return;
            }
            mClosed = true;
            if (!mStopped) {
                enqueue(END);
            }
        }

        private void enqueue(@NonNull byte[] chunk) throws IOException {
            try {
                while (!mQueue.offer(chunk, OFFER_MS, TimeUnit.MILLISECONDS)) {
                    if (mStopped) {
                        break;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted while writing audio");
            }
            if (mStopped && chunk != END) {
                throw new IOException("Captioning has stopped");
            }
        }

        /** Drains the queue into the pipe, then closes it, which the recognizer reads as the end. */
        private void pump() {
            // Not closed itself: the pipe owns the descriptor, and closing both would close it
            // twice.
            FileOutputStream out = new FileOutputStream(mPipe.getFileDescriptor());
            try {
                for (byte[] chunk = mQueue.take(); chunk != END; chunk = mQueue.take()) {
                    out.write(chunk);
                }
            } catch (IOException e) {
                Log.d(TAG, "The recognizer stopped reading the app's audio");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                try {
                    mPipe.close();
                } catch (IOException e) {
                    Log.d(TAG, "The audio pipe was already closed");
                }
            }
        }
    }
}
