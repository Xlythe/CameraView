package com.xlythe.view.camera;

import android.media.AudioDeviceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * What the app asks of a recording's and a stream's sound beyond what the camera does on its own:
 * an input, a direction, a gain, mute, wind reduction, a level meter and a processor of its own,
 * and the processors that
 * do them on a path that reads the microphone itself.
 *
 * <p>The settings are read as each buffer is processed, so a change reaches a recording at
 * once on such a path. Whether a recording takes such a path at all is settled as it starts, by
 * {@link #needsProcessing()}: with nothing asked for, every recorder records its sound as it
 * always has.</p>
 */
final class ProAudio {
    /** The quietest gain {@link #setGainDb} takes, in dB. */
    static final float MIN_GAIN_DB = -60f;

    /** The loudest gain {@link #setGainDb} takes, in dB. */
    static final float MAX_GAIN_DB = 30f;

    /**
     * How much sound each level reading covers, in milliseconds: twenty readings a second, as
     * quick as a meter's needle follows the ear.
     */
    @VisibleForTesting
    static final int LEVEL_WINDOW_MILLIS = 50;

    /**
     * Where wind reduction cuts, in Hz: wind's rumble sits below it, and voices and music almost
     * entirely above it, as a camera's low-cut filter does.
     */
    @VisibleForTesting
    static final float WIND_CUTOFF_HZ = 100f;

    /** Full scale for 16-bit samples, which dBFS is counted from. */
    private static final float FULL_SCALE = 32768f;

    /** The input asked for, an AudioDeviceInfo, or null for the camera's own choice. */
    @Nullable
    private volatile Object mInput;

    /** The gain asked for, in dB; 0 leaves the sound as the microphone gives it. */
    private volatile float mGainDb;

    /** Whether the sound is silenced, its track kept. */
    private volatile boolean mMuted;

    /** Whether wind's rumble is cut. */
    private volatile boolean mWindReduction;

    /** Which way the microphone listens, one of CameraView's {@code MICROPHONE_DIRECTION_}s. */
    @CameraView.MicrophoneDirection
    private volatile int mDirection = CameraView.MICROPHONE_DIRECTION_CAMERA;

    /** Hears the levels while a processed recording or a stream runs, or null for none. */
    @Nullable
    private volatile CameraView.OnAudioLevelListener mLevelListener;

    /**
     * Processors put ahead of this class's own, for the library's other uses of the path, such
     * as a voice effect. Copied on write.
     */
    @NonNull
    private volatile List<AudioProcessor> mExtraProcessors = Collections.emptyList();

    /** The app's own processor, which runs after the library's, or null for none. */
    @Nullable
    private volatile AudioProcessor mAppProcessor;

    /** The input asked for, or null for the camera's own choice. */
    @RequiresApi(23)
    @AnyThread
    @Nullable
    AudioDeviceInfo getInput() {
        return (AudioDeviceInfo) mInput;
    }

    @RequiresApi(23)
    @AnyThread
    void setInput(@Nullable AudioDeviceInfo input) {
        mInput = input;
    }

    /** Whether an input was asked for. */
    @AnyThread
    boolean hasInput() {
        return mInput != null;
    }

    @AnyThread
    float getGainDb() {
        return mGainDb;
    }

    /** Sets the gain, held to {@link #MIN_GAIN_DB} to {@link #MAX_GAIN_DB}. */
    @AnyThread
    void setGainDb(float gainDb) {
        mGainDb = Float.isNaN(gainDb) ? 0f
                : Math.max(MIN_GAIN_DB, Math.min(MAX_GAIN_DB, gainDb));
    }

    @AnyThread
    boolean isMuted() {
        return mMuted;
    }

    @AnyThread
    void setMuted(boolean muted) {
        mMuted = muted;
    }

    @AnyThread
    boolean isWindReductionEnabled() {
        return mWindReduction;
    }

    @AnyThread
    void setWindReductionEnabled(boolean enabled) {
        mWindReduction = enabled;
    }

    @AnyThread
    @CameraView.MicrophoneDirection
    int getDirection() {
        return mDirection;
    }

    @AnyThread
    void setDirection(@CameraView.MicrophoneDirection int direction) {
        mDirection = direction;
    }

    /**
     * Whether a direction other than the camera's was asked for, where the platform can choose
     * one: from Android 10. Elsewhere the microphone listens the way the camera faces, as it
     * would have.
     */
    @AnyThread
    boolean hasDirection() {
        return mDirection != CameraView.MICROPHONE_DIRECTION_CAMERA && Build.VERSION.SDK_INT >= 29;
    }

    @AnyThread
    @Nullable
    CameraView.OnAudioLevelListener getLevelListener() {
        return mLevelListener;
    }

    @AnyThread
    void setLevelListener(@Nullable CameraView.OnAudioLevelListener listener) {
        mLevelListener = listener;
    }

    /** Puts a processor ahead of this class's own, for recordings that start from now. */
    @AnyThread
    synchronized void addProcessor(@NonNull AudioProcessor processor) {
        List<AudioProcessor> processors = new ArrayList<>(mExtraProcessors);
        processors.add(processor);
        mExtraProcessors = Collections.unmodifiableList(processors);
    }

    /** Takes a processor {@link #addProcessor} put in back out. */
    @AnyThread
    synchronized void removeProcessor(@NonNull AudioProcessor processor) {
        List<AudioProcessor> processors = new ArrayList<>(mExtraProcessors);
        processors.remove(processor);
        mExtraProcessors = Collections.unmodifiableList(processors);
    }

    /** The app's own processor, or null for none. */
    @AnyThread
    @Nullable
    AudioProcessor getAppProcessor() {
        return mAppProcessor;
    }

    /** Sets the app's own processor, for recordings that start from now, or none with null. */
    @AnyThread
    void setAppProcessor(@Nullable AudioProcessor processor) {
        mAppProcessor = processor;
    }

    /**
     * Whether a recording starting now needs a path that reads the microphone itself: one the
     * platform's recorders cannot give, with a gain, mute, wind reduction, a level meter, a
     * processor of the library's own or the app's.
     */
    @AnyThread
    boolean needsProcessing() {
        return mGainDb != 0f || mMuted || mWindReduction || mLevelListener != null
                || !mExtraProcessors.isEmpty() || mAppProcessor != null;
    }

    /**
     * The processors for one recording, in order: the library's own, such as the voice, then the
     * app's, wind reduction, gain, mute and the level meter, which so measures what is recorded.
     * The app's processor is the one set now; the others read these settings as they go. Levels
     * are posted to the main thread.
     */
    @AnyThread
    @NonNull
    AudioProcessor newChain() {
        return newChain(new Handler(Looper.getMainLooper()));
    }

    @VisibleForTesting
    @NonNull
    Chain newChain(@NonNull Handler main) {
        AudioProcessor app = mAppProcessor;
        return new Chain(this, mExtraProcessors, app == null ? null : new AppAudioProcessor(app),
                main);
    }

    /**
     * The processors for one stream: wind reduction, gain, mute and the level meter, as a
     * recording's, but neither the library's own nor the app's, which a stream runs itself ahead
     * of these as it is read. Each reads these settings as it goes, so a change reaches a
     * running stream at once.
     */
    @AnyThread
    @NonNull
    AudioProcessor newStreamChain() {
        return newStreamChain(new Handler(Looper.getMainLooper()));
    }

    @VisibleForTesting
    @NonNull
    Chain newStreamChain(@NonNull Handler main) {
        return new Chain(this, Collections.<AudioProcessor>emptyList(), null, main);
    }

    /** A gain in dB as the factor each sample is multiplied by. */
    @AnyThread
    static float linearGain(float gainDb) {
        return (float) Math.pow(10, gainDb / 20f);
    }

    /** A sample level, 0 to full scale, in dBFS; negative infinity for silence. */
    @AnyThread
    static float dbfs(double level) {
        return level <= 0 ? Float.NEGATIVE_INFINITY
                : (float) (20 * Math.log10(level / FULL_SCALE));
    }

    /**
     * The processors one recording runs, started on the thread that reads the microphone before
     * its first buffer and stopped after its last.
     */
    static final class Chain implements AudioProcessor {
        /** The settings, read as each buffer is processed. */
        @NonNull
        private final ProAudio mSettings;

        /** The library's own processors, which run first. */
        @NonNull
        private final List<AudioProcessor> mExtra;

        /** The app's processor, which runs after the library's, or null for none. */
        @Nullable
        private final AppAudioProcessor mApp;

        /** Posts each level reading to the main thread. */
        @NonNull
        private final Handler mMain;

        /** Cuts wind's rumble while wind reduction is on. */
        @NonNull
        private final WindFilter mWind = new WindFilter();

        /** How many samples each level reading covers, all channels counted. */
        private int mLevelWindow;

        /** The loudest sample's size in the level reading under way. */
        private int mPeak;

        /** The sum of the squares of the samples in the level reading under way. */
        private double mSquares;

        /** How many samples the level reading under way has counted. */
        private int mCounted;

        /** Whether wind reduction was on for the last buffer, so turning it on starts afresh. */
        private boolean mWindWasOn;

        Chain(@NonNull ProAudio settings, @NonNull List<AudioProcessor> extra,
                @Nullable AppAudioProcessor app, @NonNull Handler main) {
            mSettings = settings;
            mExtra = extra;
            mApp = app;
            mMain = main;
        }

        /** The app's processor this chain runs, or null for none. */
        @VisibleForTesting
        @Nullable
        AudioProcessor getAppProcessor() {
            return mApp == null ? null : mApp.getProcessor();
        }

        @WorkerThread
        @Override
        public void onAudioStarted(int sampleRate, int channelCount) {
            for (AudioProcessor processor : mExtra) {
                processor.onAudioStarted(sampleRate, channelCount);
            }
            if (mApp != null) {
                mApp.onAudioStarted(sampleRate, channelCount);
            }
            mWind.configure(sampleRate, channelCount);
            mWindWasOn = false;
            mLevelWindow = Math.max(channelCount,
                    sampleRate * LEVEL_WINDOW_MILLIS / 1000 * channelCount);
            mPeak = 0;
            mSquares = 0;
            mCounted = 0;
        }

        @WorkerThread
        @Override
        public void onProcessAudio(@NonNull short[] samples, int offset, int count) {
            for (AudioProcessor processor : mExtra) {
                processor.onProcessAudio(samples, offset, count);
            }
            if (mApp != null) {
                mApp.onProcessAudio(samples, offset, count);
            }
            boolean wind = mSettings.mWindReduction;
            if (wind) {
                if (!mWindWasOn) {
                    mWind.reset();
                }
                mWind.process(samples, offset, count);
            }
            mWindWasOn = wind;
            if (mSettings.mMuted) {
                for (int i = offset; i < offset + count; i++) {
                    samples[i] = 0;
                }
            } else {
                float gainDb = mSettings.mGainDb;
                if (gainDb != 0f) {
                    applyGain(samples, offset, count, linearGain(gainDb));
                }
            }
            if (mSettings.mLevelListener != null) {
                measure(samples, offset, count);
            } else {
                mCounted = 0;
                mPeak = 0;
                mSquares = 0;
            }
        }

        @WorkerThread
        @Override
        public void onAudioStopped() {
            try {
                for (AudioProcessor processor : mExtra) {
                    processor.onAudioStopped();
                }
            } finally {
                if (mApp != null) {
                    mApp.onAudioStopped();
                }
            }
        }

        /** Adds samples to the level reading, posting each reading as its window fills. */
        private void measure(@NonNull short[] samples, int offset, int count) {
            for (int i = offset; i < offset + count; i++) {
                int sample = samples[i];
                int size = sample < 0 ? -sample : sample;
                if (size > mPeak) {
                    mPeak = size;
                }
                mSquares += (double) sample * sample;
                if (++mCounted >= mLevelWindow) {
                    float peak = dbfs(mPeak);
                    float rms = dbfs(Math.sqrt(mSquares / mCounted));
                    mMain.post(() -> {
                        CameraView.OnAudioLevelListener listener = mSettings.mLevelListener;
                        if (listener != null) {
                            listener.onAudioLevel(peak, rms);
                        }
                    });
                    mPeak = 0;
                    mSquares = 0;
                    mCounted = 0;
                }
            }
        }
    }

    /** Multiplies samples by a factor, clipping what it pushes past full scale. */
    @AnyThread
    @VisibleForTesting
    static void applyGain(@NonNull short[] samples, int offset, int count, float factor) {
        for (int i = offset; i < offset + count; i++) {
            int scaled = Math.round(samples[i] * factor);
            samples[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, scaled));
        }
    }

    /**
     * A fourth-order Butterworth high-pass at {@link #WIND_CUTOFF_HZ}: two biquads, each with its
     * own state for every channel. Wind's rumble falls 24 dB an octave below the cut.
     */
    @VisibleForTesting
    static final class WindFilter {
        /** The two sections' Q, which together make a Butterworth response. */
        private static final double[] SECTION_Q = {0.54119610, 1.30656296};

        /** Each section's feed-forward and feedback coefficients: b0, b1, b2, a1, a2. */
        private final double[][] mCoefficients = new double[SECTION_Q.length][5];

        /** Each section's state for each channel: x1, x2, y1, y2. */
        private double[][][] mState = new double[SECTION_Q.length][1][4];

        /** How many channels the samples are interleaved by. */
        private int mChannels = 1;

        @AnyThread
        void configure(int sampleRate, int channelCount) {
            mChannels = Math.max(1, channelCount);
            double w0 = 2 * Math.PI * WIND_CUTOFF_HZ / Math.max(1, sampleRate);
            double cos = Math.cos(w0);
            for (int s = 0; s < SECTION_Q.length; s++) {
                double alpha = Math.sin(w0) / (2 * SECTION_Q[s]);
                double a0 = 1 + alpha;
                mCoefficients[s][0] = (1 + cos) / 2 / a0;
                mCoefficients[s][1] = -(1 + cos) / a0;
                mCoefficients[s][2] = (1 + cos) / 2 / a0;
                mCoefficients[s][3] = -2 * cos / a0;
                mCoefficients[s][4] = (1 - alpha) / a0;
            }
            mState = new double[SECTION_Q.length][mChannels][4];
        }

        /** Forgets the sound before, as when the filter is turned on again. */
        @WorkerThread
        void reset() {
            for (double[][] section : mState) {
                for (double[] channel : section) {
                    Arrays.fill(channel, 0);
                }
            }
        }

        @WorkerThread
        void process(@NonNull short[] samples, int offset, int count) {
            for (int i = 0; i < count; i++) {
                int channel = i % mChannels;
                double value = samples[offset + i];
                for (int s = 0; s < SECTION_Q.length; s++) {
                    double[] c = mCoefficients[s];
                    double[] state = mState[s][channel];
                    double out = c[0] * value + c[1] * state[0] + c[2] * state[1]
                            - c[3] * state[2] - c[4] * state[3];
                    state[1] = state[0];
                    state[0] = value;
                    state[3] = state[2];
                    state[2] = out;
                    value = out;
                }
                samples[offset + i] = (short) Math.max(Short.MIN_VALUE,
                        Math.min(Short.MAX_VALUE, Math.round(value)));
            }
        }
    }
}
