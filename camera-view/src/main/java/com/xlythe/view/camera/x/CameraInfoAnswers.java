package com.xlythe.view.camera.x;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.annotation.VisibleForTesting;
import androidx.camera.camera2.interop.Camera2CameraInfo;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.Preview;
import androidx.camera.core.PreviewCapabilities;
import androidx.camera.core.ZoomState;
import androidx.camera.video.Recorder;
import androidx.camera.video.VideoCapabilities;
import androidx.lifecycle.LiveData;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * What CameraX says of a camera that cannot change for as long as it describes it, asked once
 * for each CameraInfo.
 *
 * <p>CameraX answers each question about a camera running its own photo mode by reading the
 * extension's characteristics afresh, a key at a time over binder: some 60 ms a question on a
 * Galaxy S25, where a lens switch asked dozens of them on the main thread. A CameraInfo describes
 * one camera, through one mode, for as long as it exists, so its answers are kept with it, until
 * CameraX lets it go.</p>
 */
final class CameraInfoAnswers {
    /** What CameraX was asked. */
    @VisibleForTesting
    enum Question { CAMERA2, ZOOM_STATE, PREVIEW_CAPABILITIES, VIDEO_CAPABILITIES }

    /** Asks CameraX one question of a camera. */
    @VisibleForTesting
    interface Asker {
        /** The answer, or null where there is none yet. May throw, as CameraX does. */
        @Nullable
        Object ask(@NonNull CameraInfo cameraInfo, @NonNull Question question);
    }

    /** One CameraInfo's answers so far. */
    private static final class Answers {
        /**
         * The CameraInfo, held weakly so that one CameraX lets go is let go here too. Compared
         * by identity: two describe the same camera in different modes.
         */
        @NonNull final WeakReference<CameraInfo> mCameraInfo;
        /** Each question's answer, by its ordinal, or null where it hasn't been answered. */
        @NonNull final Object[] mAnswers = new Object[Question.values().length];

        Answers(@NonNull CameraInfo cameraInfo) {
            mCameraInfo = new WeakReference<>(cameraInfo);
        }
    }

    /** Asks CameraX itself, unless a test has put another in. Guarded by {@link #sKept}. */
    @NonNull private static Asker sAsker = CameraInfoAnswers::askCameraX;

    /** The answers kept, a list since only a handful of CameraInfos are ever alive. */
    private static final List<Answers> sKept = new ArrayList<>();

    private CameraInfoAnswers() {}

    /** The camera2 camera under a CameraInfo, for its id and characteristics. */
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @AnyThread
    @NonNull
    static Camera2CameraInfo camera2(@NonNull CameraInfo cameraInfo) {
        return (Camera2CameraInfo) answer(cameraInfo, Question.CAMERA2);
    }

    /**
     * A camera's zoom, which follows the camera as it zooms. CameraX hands out one that maps
     * the camera's own zoom onto the photo mode's range, reading the range again each time.
     */
    @SuppressWarnings("unchecked")
    @AnyThread
    @NonNull
    static LiveData<ZoomState> zoomState(@NonNull CameraInfo cameraInfo) {
        return (LiveData<ZoomState>) answer(cameraInfo, Question.ZOOM_STATE);
    }

    /**
     * The lowest and highest zoom ratios a camera takes, or null where it can't say yet: a
     * camera's zoom range is known once it has been bound.
     */
    @AnyThread
    @Nullable
    static float[] zoomRange(@NonNull CameraInfo cameraInfo) {
        ZoomState zoom = zoomState(cameraInfo).getValue();
        return zoom == null ? null : new float[] {zoom.getMinZoomRatio(), zoom.getMaxZoomRatio()};
    }

    /** The ratio a camera is zoomed to, or 1 where it can't say yet. */
    @AnyThread
    static float zoomRatio(@NonNull CameraInfo cameraInfo) {
        ZoomState zoom = zoomState(cameraInfo).getValue();
        return zoom == null ? 1f : zoom.getZoomRatio();
    }

    /** What a preview can do on a camera. */
    @AnyThread
    @NonNull
    static PreviewCapabilities previewCapabilities(@NonNull CameraInfo cameraInfo) {
        return (PreviewCapabilities) answer(cameraInfo, Question.PREVIEW_CAPABILITIES);
    }

    /** What a recording can do on a camera. */
    @AnyThread
    @NonNull
    static VideoCapabilities videoCapabilities(@NonNull CameraInfo cameraInfo) {
        return (VideoCapabilities) answer(cameraInfo, Question.VIDEO_CAPABILITIES);
    }

    /**
     * A question's answer, asked of CameraX the first time. An answer CameraX doesn't have
     * yet, or a question it throws at, is asked again the next time.
     */
    @AnyThread
    @Nullable
    private static Object answer(@NonNull CameraInfo cameraInfo, @NonNull Question question) {
        Asker asker;
        synchronized (sKept) {
            Answers answers = find(cameraInfo);
            Object kept = answers == null ? null : answers.mAnswers[question.ordinal()];
            if (kept != null) {
                return kept;
            }
            asker = sAsker;
        }
        // Outside the lock, since this is the slow part: two threads asking at once both ask.
        Object answer = asker.ask(cameraInfo, question);
        if (answer == null) {
            return null;
        }
        synchronized (sKept) {
            Answers answers = find(cameraInfo);
            if (answers == null) {
                answers = new Answers(cameraInfo);
                sKept.add(answers);
            }
            answers.mAnswers[question.ordinal()] = answer;
        }
        return answer;
    }

    /** A CameraInfo's answers, dropping those of CameraInfos let go. Holds {@link #sKept}. */
    @Nullable
    private static Answers find(@NonNull CameraInfo cameraInfo) {
        Answers found = null;
        for (Iterator<Answers> it = sKept.iterator(); it.hasNext(); ) {
            Answers answers = it.next();
            CameraInfo kept = answers.mCameraInfo.get();
            if (kept == null) {
                it.remove();
            } else if (kept == cameraInfo) {
                found = answers;
            }
        }
        return found;
    }

    /** Asks CameraX. */
    @AnyThread
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    @Nullable
    private static Object askCameraX(@NonNull CameraInfo cameraInfo, @NonNull Question question) {
        switch (question) {
            case CAMERA2:
                return Camera2CameraInfo.from(cameraInfo);
            case ZOOM_STATE:
                return cameraInfo.getZoomState();
            case PREVIEW_CAPABILITIES:
                return Preview.getPreviewCapabilities(cameraInfo);
            case VIDEO_CAPABILITIES:
                return Recorder.getVideoCapabilities(cameraInfo);
            default:
                throw new IllegalArgumentException("Unknown question " + question);
        }
    }

    /** Asks the asker given instead of CameraX, forgetting every answer kept, until reset. */
    @VisibleForTesting
    static void setAskerForTesting(@NonNull Asker asker) {
        synchronized (sKept) {
            sAsker = asker;
            sKept.clear();
        }
    }

    /** Asks CameraX again, forgetting every answer kept. */
    @VisibleForTesting
    static void resetForTesting() {
        setAskerForTesting(CameraInfoAnswers::askCameraX);
    }
}
