package com.xlythe.view.camera.caption;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.speech.RecognitionListener;
import android.speech.RecognitionPart;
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
import androidx.core.content.ContextCompat;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Captions a recording from what was said in it, using the device's own speech recognizer.
 *
 * <pre>{@code
 * SpeechTranscriber transcriber = new SpeechTranscriber(context, video);
 * transcriber.setOnTranscribedListener(new SpeechTranscriber.OnTranscribedListener() {
 *     public void onTranscribed(Captions captions) {
 *         // Write them on a worker thread, beside the recording.
 *         captions.write(Captions.sidecarFor(video, CaptionFormat.SUB_RIP),
 *                 CaptionFormat.SUB_RIP);
 *     }
 *     public void onFailed(int error) {}
 * });
 * transcriber.start();
 * }</pre>
 *
 * <p>A fire-once class, like the library's VideoEditor: construct one per
 * recording and {@link #start} it. The recording is only read. Results arrive on the main thread,
 * and {@link #cancel} abandons a transcription and reports nothing. Start and cancel on the main
 * thread.</p>
 *
 * <p>Needs Android 13, where the recognizer first takes audio from a file, and a recognizer on
 * the device: {@link #isSupported} says whether both are there. From Android 14 each caption
 * starts with the word it begins with; before that, captions are placed within the few seconds
 * of the recording each was heard in.</p>
 *
 * <p>The on-device recognizer is used where there is one. A device can have it without the
 * language, while its default recognizer has it, so then the default recognizer is used. Both
 * are asked to stay offline, but the default one may use the network for a language it hasn't
 * downloaded.</p>
 */
public final class SpeechTranscriber {
    /** Tag for logging. */
    private static final String TAG = "SpeechTranscriber";

    /** Why a transcription produced no captions. */
    @IntDef({ERROR_UNSUPPORTED, ERROR_NO_AUDIO, ERROR_NO_SPEECH, ERROR_LANGUAGE_UNAVAILABLE,
            ERROR_RECOGNIZER, ERROR_PERMISSION})
    @Retention(RetentionPolicy.SOURCE)
    public @interface Error {}

    /** The device can't transcribe a file: it is older than Android 13 or has no recognizer. */
    public static final int ERROR_UNSUPPORTED = 1;
    /** The recording has no audio track that can be decoded. */
    public static final int ERROR_NO_AUDIO = 2;
    /** Nothing was said that the recognizer could make out. */
    public static final int ERROR_NO_SPEECH = 3;
    /** The recognizer doesn't have the language, or hasn't downloaded it. */
    public static final int ERROR_LANGUAGE_UNAVAILABLE = 4;
    /** The recognizer failed, or refused, for another reason. */
    public static final int ERROR_RECOGNIZER = 5;
    /** The app doesn't hold RECORD_AUDIO, which the recognizers check even for a file. */
    public static final int ERROR_PERMISSION = 6;

    /** How long one window may take to recognize before it is given up on. */
    @VisibleForTesting static final long WINDOW_TIMEOUT_MS = 30_000L;

    /** Hears how a transcription went, on the main thread. */
    public interface OnTranscribedListener {
        /** How much of the recording has been heard, from 0 to 1. */
        @UiThread
        default void onProgress(float progress) {}

        /** The recording was transcribed. The captions hold at least one cue. */
        @UiThread
        void onTranscribed(@NonNull Captions captions);

        /** Nothing could be transcribed, and this is why. */
        @UiThread
        void onFailed(@Error int error);
    }

    /** Decoded audio, as 16 kHz mono samples. */
    interface Audio extends Closeable {
        /** The next samples, which may be empty, or null at the end. */
        @WorkerThread
        @Nullable
        short[] read();

        /** How long the audio is, or 0 if unknown. */
        long getDurationMs();

        @Override
        void close();
    }

    /** Opens the audio, or returns null if there is none. */
    interface AudioOpener {
        @WorkerThread
        @Nullable
        Audio open();
    }

    /** The application context, for the recognizer. */
    @NonNull private final Context mContext;
    /** Opens the recording's audio on the worker. */
    @NonNull private final AudioOpener mOpener;
    /** Calls back on the main thread. */
    @NonNull private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    /** Decodes and feeds the recognizer, one window at a time. Created by {@link #start}. */
    @Nullable private ExecutorService mWorker;
    /** Hears the result. */
    @Nullable private OnTranscribedListener mListener;
    /** The language spoken in the recording. */
    @NonNull private Locale mLanguage = Locale.getDefault();
    /** Whether {@link #start} has been called. */
    private boolean mStarted;
    /** Whether a transcription is under way and has yet to report. */
    private boolean mRunning;
    /** Whether {@link #cancel} was called, which the worker checks between buffers. */
    private volatile boolean mCancelled;

    /** What has been heard so far. Main thread. */
    @NonNull private final Transcript mTranscript = new Transcript();
    /** How many windows the recognizer failed on, other than for hearing nothing. Main thread. */
    private int mWindowsFailed;
    /** The recognizer hearing the current window, if one is. Main thread. */
    @Nullable private SpeechRecognizer mRecognizer;
    /** Gives up on the current window. Main thread. */
    @Nullable private Runnable mTimeout;
    /** The current window's audio, open for the recognizer. Closed when the window ends. */
    @Nullable private ParcelFileDescriptor mWindowAudio;
    /** The file the current window's audio is in, deleted when the window ends. */
    @Nullable private File mWindowFile;
    /**
     * Whether to use the on-device recognizer where there is one. Cleared when it lacks the
     * language, for the default recognizer. Main thread.
     */
    private boolean mOnDevice = true;
    /** Where the last window handed to the recognizer ends. Main thread. */
    private long mHeardUntilMs;

    /** The decoded audio, once opened. Worker thread. */
    @Nullable private Audio mAudio;
    /** How long the audio is, or 0 if unknown. Written by the worker before the first window. */
    private volatile long mDurationMs;
    /** Cuts the audio into windows. Worker thread. */
    @NonNull private final SpeechWindows mWindows = new SpeechWindows();
    /** Whether all the audio has been decoded. Worker thread. */
    private boolean mAudioEnded;

    /** Transcribes a recording in a file. */
    public SpeechTranscriber(@NonNull Context context, @NonNull File recording) {
        this(context, recordingOpener(context, recording, null));
    }

    /** Transcribes a recording at a content Uri, such as one filed in MediaStore. */
    public SpeechTranscriber(@NonNull Context context, @NonNull Uri recording) {
        this(context, recordingOpener(context, null, recording));
    }

    @VisibleForTesting
    SpeechTranscriber(@NonNull Context context, @NonNull AudioOpener opener) {
        mContext = context.getApplicationContext();
        mOpener = opener;
    }

    @NonNull
    private static AudioOpener recordingOpener(@NonNull Context context, @Nullable File file,
            @Nullable Uri uri) {
        Context application = context.getApplicationContext();
        return () -> Build.VERSION.SDK_INT >= 24
                ? AudioDecoder.open(application, file, uri) : null;
    }

    /**
     * Whether this device can transcribe a recording: Android 13 or later, with a speech
     * recognizer installed.
     */
    @AnyThread
    public static boolean isSupported(@NonNull Context context) {
        if (Build.VERSION.SDK_INT < 33) {
            return false;
        }
        return SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
                || SpeechRecognizer.isRecognitionAvailable(context);
    }

    /** The language spoken in the recording. The device's language unless set. */
    @MainThread
    public void setLanguage(@NonNull Locale language) {
        mLanguage = language;
    }

    /** Sets what hears the result. Set it before {@link #start}. */
    @MainThread
    public void setOnTranscribedListener(@Nullable OnTranscribedListener listener) {
        mListener = listener;
    }

    /** Whether a transcription has started and not yet reported or been cancelled. */
    @MainThread
    public boolean isRunning() {
        return mRunning;
    }

    /**
     * Starts transcribing. The listener hears how it went. The recognizers check for the
     * microphone permission even when they read a file, so without it the listener hears
     * {@link #ERROR_PERMISSION}. On a device that can't transcribe,
     * it hears {@link #ERROR_UNSUPPORTED}.
     *
     * @throws IllegalStateException if this transcriber has already been started
     */
    @MainThread
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    public void start() {
        if (mStarted) {
            throw new IllegalStateException("A SpeechTranscriber can only be started once");
        }
        mStarted = true;
        mRunning = true;
        if (!isSupported(mContext)) {
            Log.w(TAG, "This device can't transcribe a recording");
            mMainHandler.post(() -> fail(ERROR_UNSUPPORTED));
            return;
        }
        if (ContextCompat.checkSelfPermission(mContext, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "The recognizers need the microphone permission, even for a file");
            mMainHandler.post(() -> fail(ERROR_PERMISSION));
            return;
        }
        mWorker = Executors.newSingleThreadExecutor(
                runnable -> new Thread(runnable, "CameraView-Transcriber"));
        mWorker.execute(this::nextWindow);
    }

    /** Stops a transcription under way. Nothing is reported afterwards. */
    @MainThread
    public void cancel() {
        if (!mRunning) {
            return;
        }
        mCancelled = true;
        mRunning = false;
        endWindow();
        stopWorker();
    }

    /** Decodes the next window and hands it to the recognizer. */
    @WorkerThread
    private void nextWindow() {
        if (mCancelled) {
            return;
        }
        SpeechWindows.Window window;
        try {
            if (mAudio == null) {
                mAudio = mOpener.open();
                if (mAudio == null) {
                    mMainHandler.post(() -> fail(ERROR_NO_AUDIO));
                    return;
                }
                mDurationMs = mAudio.getDurationMs();
            }
            while ((window = mWindows.take(mAudioEnded)) == null) {
                if (mAudioEnded || mCancelled) {
                    closeAudio();
                    mMainHandler.post(this::finish);
                    return;
                }
                short[] samples = mAudio.read();
                if (samples == null) {
                    mAudioEnded = true;
                } else {
                    mWindows.add(samples);
                }
            }
        } catch (RuntimeException e) {
            // A decoder that fails part way leaves what was heard before it worth keeping.
            Log.w(TAG, "Unable to decode the rest of the recording", e);
            closeAudio();
            mMainHandler.post(this::finish);
            return;
        }
        send(window);
    }

    /**
     * Writes a window to a file of its own and hands it to the recognizer.
     *
     * <p>A file rather than a pipe, because a recognizer that refuses a window can keep its end
     * of a pipe open without reading, and the write into it then never returns: on the API 37
     * emulator that held this thread, and every window after, for good. A file is read at the
     * recognizer's pace, and ends where it ends.</p>
     */
    @WorkerThread
    private void send(@NonNull SpeechWindows.Window window) {
        if (mCancelled) {
            return;
        }
        File file = null;
        ParcelFileDescriptor audio;
        try {
            file = File.createTempFile("transcribe", ".pcm", mContext.getCacheDir());
            ByteBuffer bytes = ByteBuffer.allocate(window.mSamples.length * 2)
                    .order(ByteOrder.LITTLE_ENDIAN);
            bytes.asShortBuffer().put(window.mSamples);
            try (OutputStream out = new FileOutputStream(file)) {
                out.write(bytes.array());
            }
            audio = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        } catch (IOException e) {
            Log.w(TAG, "Unable to write a window of audio for the recognizer", e);
            if (file != null && !file.delete()) {
                file.deleteOnExit();
            }
            closeAudio();
            mMainHandler.post(() -> fail(ERROR_RECOGNIZER));
            return;
        }
        File written = file;
        mMainHandler.post(() -> recognize(window, audio, written));
    }

    /** Starts the recognizer on one window. */
    @MainThread
    private void recognize(@NonNull SpeechWindows.Window window,
            @NonNull ParcelFileDescriptor audio, @NonNull File file) {
        mWindowAudio = audio;
        mWindowFile = file;
        if (Build.VERSION.SDK_INT < 33) {
            endWindow();
            return;
        }
        if (!mRunning) {
            endWindow();
            return;
        }
        SpeechRecognizer recognizer;
        boolean onDevice = mOnDevice && SpeechRecognizer.isOnDeviceRecognitionAvailable(mContext);
        try {
            recognizer = onDevice
                    ? SpeechRecognizer.createOnDeviceSpeechRecognizer(mContext)
                    : SpeechRecognizer.createSpeechRecognizer(mContext);
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to create a speech recognizer", e);
            fail(ERROR_RECOGNIZER);
            return;
        }
        WindowListener listener = new WindowListener(recognizer, window, onDevice);
        mRecognizer = recognizer;
        mHeardUntilMs = window.getEndMs();
        mTimeout = () -> listener.end(SpeechRecognizer.ERROR_SPEECH_TIMEOUT);
        recognizer.setRecognitionListener(listener);
        try {
            recognizer.startListening(request(audio));
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to start recognizing", e);
            listener.end(SpeechRecognizer.ERROR_CLIENT);
            return;
        }
        mMainHandler.postDelayed(mTimeout, WINDOW_TIMEOUT_MS);
    }

    /** What the recognizer is asked for: the window's audio, as text, with word times. */
    @RequiresApi(33)
    @NonNull
    private Intent request(@NonNull ParcelFileDescriptor audio) {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, mLanguage.toLanguageTag())
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, audio)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING,
                        AudioFormat.ENCODING_PCM_16BIT)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE,
                        MonoResampler.OUTPUT_RATE)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                // A pause inside the window would otherwise end recognition there and lose the
                // rest of it. A segmented session hears the whole window, a segment at a time.
                .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION,
                        RecognizerIntent.EXTRA_AUDIO_SOURCE);
        if (Build.VERSION.SDK_INT >= 34) {
            intent.putExtra(RecognizerIntent.EXTRA_REQUEST_WORD_TIMING, true);
        }
        return intent;
    }

    /** Hears one window, which ends with results, the end of a segmented session, or an error. */
    @RequiresApi(33)
    private final class WindowListener implements RecognitionListener {
        /** The recognizer this listens to. */
        @NonNull private final SpeechRecognizer mWindowRecognizer;
        /** The window being heard. */
        @NonNull private final SpeechWindows.Window mWindow;
        /** Whether the recognizer is the on-device one, which may lack a language. */
        private final boolean mOnDeviceRecognizer;
        /** The text of each segment heard so far. */
        @NonNull private final StringBuilder mText = new StringBuilder();
        /** The words of each segment heard so far, or null once a segment came without them. */
        @Nullable private List<Transcript.Word> mWords = new ArrayList<>();

        WindowListener(@NonNull SpeechRecognizer recognizer,
                @NonNull SpeechWindows.Window window, boolean onDevice) {
            mWindowRecognizer = recognizer;
            mWindow = window;
            mOnDeviceRecognizer = onDevice;
        }

        @Override
        public void onSegmentResults(@NonNull Bundle segmentResults) {
            append(segmentResults);
        }

        @Override
        public void onEndOfSegmentedSession() {
            end(0);
        }

        @Override
        public void onResults(Bundle results) {
            append(results);
            end(0);
        }

        @Override
        public void onError(int error) {
            end(error);
        }

        @Override public void onReadyForSpeech(Bundle params) {}
        @Override public void onBeginningOfSpeech() {}
        @Override public void onRmsChanged(float rmsdB) {}
        @Override public void onBufferReceived(byte[] buffer) {}
        @Override public void onEndOfSpeech() {}
        @Override public void onPartialResults(Bundle partialResults) {}
        @Override public void onEvent(int eventType, Bundle params) {}

        /** Adds what one result heard. */
        private void append(@Nullable Bundle results) {
            if (results == null) {
                return;
            }
            List<String> texts = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            String text = texts == null || texts.isEmpty() ? null : texts.get(0);
            if (text == null || text.trim().isEmpty()) {
                return;
            }
            if (mText.length() > 0) {
                mText.append(' ');
            }
            mText.append(text.trim());
            List<Transcript.Word> words = Build.VERSION.SDK_INT >= 34 ? words(results) : null;
            if (words == null || mWords == null) {
                mWords = null;
            } else {
                mWords.addAll(words);
            }
        }

        /** Ends the window, with 0 for success or the recognizer's error. */
        void end(int error) {
            if (mRecognizer != mWindowRecognizer) {
                // Already ended, by a timeout or by cancel.
                return;
            }
            endWindow();
            if (mText.length() > 0) {
                mTranscript.add(mWindow.mStartMs, mWindow.getEndMs(), mText.toString(), mWords);
            } else if (error != 0) {
                int fatal = fatalError(error);
                if (fatal == ERROR_LANGUAGE_UNAVAILABLE && mOnDeviceRecognizer
                        && SpeechRecognizer.isRecognitionAvailable(mContext)) {
                    // The on-device recognizer and the default one keep their own languages, and
                    // a device can have one without the other. The window is heard again, by the
                    // default recognizer, which is asked to stay offline.
                    Log.i(TAG, "The on-device recognizer lacks " + mLanguage
                            + "; trying the default recognizer");
                    mOnDevice = false;
                    ExecutorService worker = mWorker;
                    if (worker != null) {
                        worker.execute(() -> send(mWindow));
                    }
                    return;
                }
                if (fatal != 0) {
                    Log.w(TAG, "The recognizer refused: error " + error);
                    fail(fatal);
                    return;
                }
                if (error != SpeechRecognizer.ERROR_NO_MATCH
                        && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    Log.d(TAG, "A window wasn't recognized: error " + error);
                    mWindowsFailed++;
                }
            }
            OnTranscribedListener listener = mListener;
            long duration = mDurationMs;
            if (listener != null && duration > 0) {
                listener.onProgress(Math.min(1f, (float) mWindow.getEndMs() / duration));
            }
            ExecutorService worker = mWorker;
            if (worker != null) {
                worker.execute(SpeechTranscriber.this::nextWindow);
            }
        }
    }

    /** Each word of a result and when it began, or null if the result has none. */
    @RequiresApi(34)
    @Nullable
    private static List<Transcript.Word> words(@NonNull Bundle results) {
        List<RecognitionPart> parts = results.getParcelableArrayList(
                SpeechRecognizer.RECOGNITION_PARTS, RecognitionPart.class);
        if (parts == null || parts.isEmpty()) {
            return null;
        }
        List<Transcript.Word> words = new ArrayList<>(parts.size());
        for (RecognitionPart part : parts) {
            String text = part.getFormattedText() != null
                    ? part.getFormattedText() : part.getRawText();
            words.add(new Transcript.Word(text, part.getTimestampMillis()));
        }
        return words;
    }

    /** The error a recognizer's error means for the whole transcription, or 0 if only a window. */
    @RequiresApi(31)
    private static int fatalError(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED:
            case SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE:
                return ERROR_LANGUAGE_UNAVAILABLE;
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                return ERROR_PERMISSION;
            case SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT:
                return ERROR_RECOGNIZER;
            default:
                return 0;
        }
    }

    /** Stops the current window's recognizer and its timeout. */
    @MainThread
    private void endWindow() {
        if (mTimeout != null) {
            mMainHandler.removeCallbacks(mTimeout);
            mTimeout = null;
        }
        SpeechRecognizer recognizer = mRecognizer;
        mRecognizer = null;
        if (recognizer != null) {
            try {
                recognizer.destroy();
            } catch (RuntimeException e) {
                Log.w(TAG, "Unable to release the speech recognizer", e);
            }
        }
        ParcelFileDescriptor audio = mWindowAudio;
        mWindowAudio = null;
        if (audio != null) {
            closeQuietly(audio);
        }
        File file = mWindowFile;
        mWindowFile = null;
        if (file != null && !file.delete()) {
            file.deleteOnExit();
        }
    }

    /** Reports the captions, once the last window has been heard. */
    @MainThread
    private void finish() {
        if (!mRunning) {
            return;
        }
        if (mTranscript.isEmpty()) {
            fail(mWindowsFailed > 0 ? ERROR_RECOGNIZER : ERROR_NO_SPEECH);
            return;
        }
        mRunning = false;
        stopWorker();
        OnTranscribedListener listener = mListener;
        if (listener != null) {
            listener.onTranscribed(mTranscript.toCaptions(mHeardUntilMs));
        }
    }

    /** Reports a failure, once, and stops. */
    @MainThread
    private void fail(@Error int error) {
        if (!mRunning) {
            return;
        }
        mRunning = false;
        mCancelled = true;
        endWindow();
        stopWorker();
        OnTranscribedListener listener = mListener;
        if (listener != null) {
            listener.onFailed(error);
        }
    }

    /** Closes the audio on the worker and lets the worker's thread end. */
    @MainThread
    private void stopWorker() {
        ExecutorService worker = mWorker;
        mWorker = null;
        if (worker != null) {
            worker.execute(this::closeAudio);
            worker.shutdown();
        }
    }

    @WorkerThread
    private void closeAudio() {
        Audio audio = mAudio;
        mAudio = null;
        if (audio != null) {
            audio.close();
        }
    }

    private static void closeQuietly(@NonNull ParcelFileDescriptor descriptor) {
        try {
            descriptor.close();
        } catch (IOException e) {
            Log.d(TAG, "A window's audio was already closed");
        }
    }
}
