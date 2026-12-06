package com.xlythe.view.camera;

import android.util.Log;

import androidx.annotation.GuardedBy;
import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Runs the app's {@link AudioProcessor} for one recording, stream or export: started before its
 * first buffer, stopped after its last, and held by it alone in between.
 *
 * <p>An app sets one processor, which recordings, streams and exports all take, so two of them
 * running at once would hand it two sounds interleaved, perhaps at different rates. The one that
 * starts while another holds it waits briefly, as a stream restarted at once has to while the old
 * one finishes, and otherwise goes without it.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class AppAudioProcessor implements AudioProcessor {
    private static final String TAG = CameraView.class.getSimpleName();

    /**
     * How long a start waits for another to let the processor go, in milliseconds: long enough
     * for a recording or a stream to finish its last buffer.
     */
    @VisibleForTesting
    static final long CLAIM_TIMEOUT_MILLIS = 500;

    /** Guards {@link #sHeld}, and is waited on for a processor to be let go. */
    private static final Object sLock = new Object();

    /** The processors some recording, stream or export holds, by identity. */
    @GuardedBy("sLock")
    private static final Set<AudioProcessor> sHeld =
            Collections.newSetFromMap(new IdentityHashMap<>());

    /** The app's processor. */
    @NonNull private final AudioProcessor mProcessor;

    /** Whether this run holds the processor and has started it. Only the reading thread. */
    private boolean mHeld;

    public AppAudioProcessor(@NonNull AudioProcessor processor) {
        mProcessor = processor;
    }

    /** The app's processor this runs. */
    @NonNull
    public AudioProcessor getProcessor() {
        return mProcessor;
    }

    /**
     * Takes the processor and starts it. A second start, as an export's next clip makes, stops
     * it first, so it starts afresh.
     */
    @WorkerThread
    @Override
    public void onAudioStarted(int sampleRate, int channelCount) {
        if (mHeld) {
            mProcessor.onAudioStopped();
        } else if (claim(mProcessor, CLAIM_TIMEOUT_MILLIS)) {
            mHeld = true;
        } else {
            Log.w(TAG, "The audio processor is busy with another recording or stream, so this"
                    + " one goes without it");
            return;
        }
        mProcessor.onAudioStarted(sampleRate, channelCount);
    }

    @WorkerThread
    @Override
    public void onProcessAudio(@NonNull short[] samples, int offset, int count) {
        if (mHeld) {
            mProcessor.onProcessAudio(samples, offset, count);
        }
    }

    /** Stops the processor and lets it go. Stopping one never started does nothing. */
    @WorkerThread
    @Override
    public void onAudioStopped() {
        if (!mHeld) {
            return;
        }
        mHeld = false;
        try {
            mProcessor.onAudioStopped();
        } finally {
            release(mProcessor);
        }
    }

    /** Takes a processor, waiting up to a time for another to let it go. */
    @VisibleForTesting
    static boolean claim(@NonNull AudioProcessor processor, long timeoutMillis) {
        long deadline = System.nanoTime() / 1_000_000 + timeoutMillis;
        synchronized (sLock) {
            while (sHeld.contains(processor)) {
                long left = deadline - System.nanoTime() / 1_000_000;
                if (left <= 0) {
                    return false;
                }
                try {
                    sLock.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            sHeld.add(processor);
            return true;
        }
    }

    /** Lets a processor go, for whoever waits for it. */
    private static void release(@NonNull AudioProcessor processor) {
        synchronized (sLock) {
            sHeld.remove(processor);
            sLock.notifyAll();
        }
    }
}
