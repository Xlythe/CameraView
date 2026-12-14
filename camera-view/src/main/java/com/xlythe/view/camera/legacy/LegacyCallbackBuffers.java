package com.xlythe.view.camera.legacy;

import android.hardware.Camera;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

/**
 * The buffers the old camera API writes its preview frames into, each given back to the camera
 * once every reader of its frame is done with it.
 *
 * <p>Given no buffers, the camera makes a new array for every frame, megabytes at a time many
 * times a second, which the garbage collector then has to take back, and it re-arms its callback
 * over binder after each frame. Given a few buffers in turn, it does neither.</p>
 *
 * <p>A frame starts with one hold, the callback's own. A reader that reads the frame after the
 * callback returns takes a hold of its own with {@link Frame#hold} and runs what that returns once
 * it is done. The buffer goes back to the camera when the last hold goes, on the camera's thread,
 * unless these buffers were retired meanwhile or the camera is no longer the module's; then the
 * collector has it.</p>
 *
 * <p>The camera is never left without a buffer to write into: one is added for each frame that
 * would leave it with fewer than {@link #MIN_QUEUED}. A reader that never lets go costs one
 * array, as every frame did before, and never holds the camera up.</p>
 */
final class LegacyCallbackBuffers {
    /** How many buffers the camera starts with: one being written, one waiting, one spare. */
    @VisibleForTesting
    static final int INITIAL_BUFFERS = 3;

    /** The fewest buffers the camera is left with as each frame is handed out. */
    @VisibleForTesting
    static final int MIN_QUEUED = 2;

    /** Says whether a camera is still the one the module uses, and so may take buffers back. */
    interface Owner {
        @MainThread
        boolean ownsCamera(@NonNull Camera camera);
    }

    /** The camera the buffers are for. */
    private final Camera mCamera;

    /** How many bytes each buffer has: one whole frame's, at the camera's size and format. */
    private final int mBytes;

    /** Runs on the thread the camera calls back on, which is the only one that hands it buffers. */
    private final Handler mHandler;

    /** Whether the camera is still the module's when a buffer comes back. */
    private final Owner mOwner;

    /** How many buffers the camera has to write frames into. Camera thread. */
    private int mQueued;

    /**
     * Whether the camera no longer takes these buffers back: its queue was emptied for a new set,
     * or the callback taken off. Camera thread.
     */
    private boolean mRetired;

    /**
     * @param bytes the size of one frame, as {@link Camera#addCallbackBuffer} says to work it out
     * @param handler runs on the thread the camera calls back on
     */
    @MainThread
    LegacyCallbackBuffers(@NonNull Camera camera, int bytes, @NonNull Handler handler,
            @NonNull Owner owner) {
        mCamera = camera;
        mBytes = bytes;
        mHandler = handler;
        mOwner = owner;
    }

    /** Gives the camera its first buffers, once its callback is set to take them. */
    @MainThread
    void start() {
        while (mQueued < INITIAL_BUFFERS) {
            give(new byte[mBytes]);
        }
    }

    /** Takes no buffer back from now on. */
    @MainThread
    void retire() {
        mRetired = true;
    }

    /**
     * Takes a frame the camera wrote into one of the buffers, held once for the callback, which
     * lets go with {@link Frame#release} once the readers have it. The camera is first given a
     * buffer where it would otherwise be left with too few.
     *
     * @param data the frame, or null where the camera found a buffer too small for it
     */
    @MainThread
    @NonNull
    Frame onFrame(@Nullable byte[] data) {
        if (mQueued > 0) {
            mQueued--;
        }
        while (!mRetired && mQueued < MIN_QUEUED) {
            give(new byte[mBytes]);
        }
        return new Frame(data);
    }

    /** How many buffers the camera has to write into, for tests. */
    @VisibleForTesting
    @MainThread
    int queued() {
        return mQueued;
    }

    @MainThread
    private void give(@NonNull byte[] buffer) {
        mCamera.addCallbackBuffer(buffer);
        mQueued++;
    }

    /** Gives a buffer back to the camera on its own thread, if it still takes buffers back. */
    @AnyThread
    private void giveBack(@NonNull byte[] buffer) {
        Runnable giveBack = () -> giveBackNow(buffer);
        if (Looper.myLooper() == mHandler.getLooper()) {
            giveBack.run();
        } else {
            mHandler.post(giveBack);
        }
    }

    @MainThread
    private void giveBackNow(@NonNull byte[] buffer) {
        // A camera the module let go of may be being released on another thread already.
        if (!mRetired && buffer.length == mBytes && mOwner.ownsCamera(mCamera)) {
            give(buffer);
        }
    }

    /** One frame's buffer, and the holds left on it. */
    final class Frame {
        /** The frame, or null where the camera dropped it. */
        @Nullable
        private final byte[] mData;

        /** How many holds are left on the buffer; at none, it goes back to the camera. */
        private final AtomicInteger mHolds = new AtomicInteger(1);

        Frame(@Nullable byte[] data) {
            mData = data;
        }

        /**
         * Takes a hold on the buffer for a reader that reads it after the callback returns.
         *
         * @return what the reader runs, once, on any thread, when it no longer reads the buffer.
         *     Running it again does nothing.
         */
        @MainThread
        @NonNull
        Runnable hold() {
            mHolds.incrementAndGet();
            AtomicBoolean released = new AtomicBoolean();
            return () -> {
                if (released.compareAndSet(false, true)) {
                    release();
                }
            };
        }

        /** Lets go of one hold: the callback's own, which it lets go of once. */
        @AnyThread
        void release() {
            if (mHolds.decrementAndGet() == 0 && mData != null) {
                giveBack(mData);
            }
        }
    }
}
