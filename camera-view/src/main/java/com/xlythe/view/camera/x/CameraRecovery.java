package com.xlythe.view.camera.x;

import androidx.annotation.IntDef;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.camera.core.CameraState;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Tells a fatal camera error CameraX is recovering from from one it has given up on.
 *
 * <p>CameraX documents {@link CameraState#ERROR_CAMERA_FATAL_ERROR} as critical, an error it
 * doesn't recover from. But it reports that error for a camera that took too long to open, among
 * other things, and then, with the use cases still bound, closes the camera and opens it again
 * 700 ms later. A camera HAL that is slow at a cold start makes it, and the camera opens a moment
 * after it. So the error starts a recovery, which the camera opening ends. The recovery fails if
 * the camera closes instead, or, as the backend arranges, if the camera hasn't opened within
 * {@link #DEADLINE_MILLIS}.</p>
 *
 * <p>Every other critical error fails at once. CameraX doesn't open the camera again after a
 * stream configuration it can't make, or for a camera that a device policy or Do Not Disturb
 * holds back, or one that was removed.</p>
 */
@MainThread
final class CameraRecovery {
    /**
     * How long a recovery may take before it fails: room for CameraX to open the camera twice
     * more. An attempt waits up to 5 s for the camera service, 3 s for the open and 2 s more for
     * it to give up, and the next starts 700 ms after one fails.
     */
    static final long DEADLINE_MILLIS = 15_000;

    /** What a state does to a recovery. */
    @IntDef({NONE, STARTED, RECOVERED, GAVE_UP})
    @Retention(RetentionPolicy.SOURCE)
    @interface Outcome {}

    /** The state starts, ends and fails no recovery. */
    static final int NONE = 0;
    /** The state is a fatal error that CameraX recovers from, which starts a recovery. */
    static final int STARTED = 1;
    /** The camera opened during a recovery, which ends it. */
    static final int RECOVERED = 2;
    /**
     * The camera closed during a recovery: CameraX has given up on it. The recovery stays under
     * way until {@link #giveUp} fails it.
     */
    static final int GAVE_UP = 3;

    /** The error that started the recovery under way; null while there is none. */
    @Nullable private CameraState.StateError mError;

    /** What the state the camera moved to does to a recovery. */
    @Outcome
    int onStateChanged(@NonNull CameraState state) {
        CameraState.StateError error = state.getError();
        if (mError == null) {
            if (error != null && error.getCode() == CameraState.ERROR_CAMERA_FATAL_ERROR
                    && state.getType() != CameraState.Type.CLOSED) {
                mError = error;
                return STARTED;
            }
            return NONE;
        }
        if (state.getType() == CameraState.Type.OPEN && error == null) {
            mError = null;
            return RECOVERED;
        }
        if (state.getType() == CameraState.Type.CLOSED) {
            return GAVE_UP;
        }
        return NONE;
    }

    /** Whether a recovery is under way: started, and neither ended nor failed. */
    boolean isRecovering() {
        return mError != null;
    }

    /**
     * Fails the recovery under way, as the camera closing or the deadline passing does.
     *
     * @return the error that started it, which is the one to report; null if there was none
     */
    @Nullable
    CameraState.StateError giveUp() {
        CameraState.StateError error = mError;
        mError = null;
        return error;
    }
}
