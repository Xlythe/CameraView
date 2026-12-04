package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;

import java.io.File;
import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * The pictures, or the recordings, asked for and not yet reported, so that each result reaches
 * the request it answers.
 *
 * <p>A backend reports a capture that worked by its file, which finds its request exactly. One
 * that failed is reported without a file, so a failure is matched by when it arrives: one
 * reported while its request is still being made belongs to that request, which is how a camera
 * refuses a capture it cannot take, and any other belongs to the oldest request still under way,
 * since a camera finishes its captures in the order they were asked for.</p>
 */
@UiThread
final class CaptureRequests {
    /** One capture asked for: the file it writes, and who hears what came of it. */
    static final class Request {
        /** The file the backend was handed, which a success is reported by. */
        @NonNull final File mFile;

        /** Hears the result, or null for a capture asked for without a listener. */
        @Nullable final CameraView.OnCaptureResultListener mListener;

        /**
         * Whether the capture is written and showing for confirmation. A failure arriving
         * meanwhile is not this capture's, since the camera is done with it.
         */
        boolean mAwaitingConfirmation;

        Request(@NonNull File file, @Nullable CameraView.OnCaptureResultListener listener) {
            mFile = file;
            mListener = listener;
        }
    }

    /** Requests not yet reported, oldest first. */
    private final ArrayDeque<Request> mPending = new ArrayDeque<>();

    /** The request whose call into the backend is under way, or null between calls. */
    @Nullable private Request mRequesting;

    /** Records a request about to be handed to the backend, and marks it as the one under way. */
    @NonNull
    Request begin(@NonNull File file, @Nullable CameraView.OnCaptureResultListener listener) {
        Request request = new Request(file, listener);
        mPending.add(request);
        mRequesting = request;
        return request;
    }

    /** Marks the call into the backend for {@code request} as returned. */
    void end(@NonNull Request request) {
        if (mRequesting == request) {
            mRequesting = null;
        }
    }

    /** The request reported by {@code file}, still pending, without removing it. */
    @Nullable
    Request find(@NonNull File file) {
        for (Request request : mPending) {
            if (request.mFile.equals(file)) {
                return request;
            }
        }
        return null;
    }

    /** Removes and returns the request reported by {@code file}, if one is pending. */
    @Nullable
    Request remove(@NonNull File file) {
        Iterator<Request> iterator = mPending.iterator();
        while (iterator.hasNext()) {
            Request request = iterator.next();
            if (request.mFile.equals(file)) {
                iterator.remove();
                return request;
            }
        }
        return null;
    }

    /**
     * Removes and returns the request a failure reported now belongs to: the one being made, if
     * the failure arrived during its call, and otherwise the oldest the camera is still working
     * on. Null if no request is waiting, as for a failure of a capture asked for elsewhere.
     */
    @Nullable
    Request removeFailed() {
        Request requesting = mRequesting;
        if (requesting != null && mPending.remove(requesting)) {
            return requesting;
        }
        Iterator<Request> iterator = mPending.iterator();
        while (iterator.hasNext()) {
            Request request = iterator.next();
            if (!request.mAwaitingConfirmation) {
                iterator.remove();
                return request;
            }
        }
        return null;
    }

    /** Whether any request is waiting for its result. */
    boolean isEmpty() {
        return mPending.isEmpty();
    }
}
