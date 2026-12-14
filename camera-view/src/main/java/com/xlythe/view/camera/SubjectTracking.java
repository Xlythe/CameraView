package com.xlythe.view.camera;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.media.Image;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.core.content.ContextCompat;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Keeps the camera's focus and exposure on a subject, and reports where the subject goes.
 *
 * <p>Preview frames arrive on a background thread, where {@link SubjectTracker} finds the subject
 * in each: from frame analysis on the backends built on camera2, and from the preview callback on
 * the original camera API. Everything that touches the camera or the app is posted to the main
 * thread, tagged with the request it belongs to, so a frame that was in flight when tracking
 * stopped or moved to a new subject is dropped rather than reported.</p>
 */
final class SubjectTracking {
    private static final String TAG = CameraView.TAG;

    /**
     * How long to wait for a frame before deciding the subject is gone. A camera that stops
     * delivering frames would otherwise leave the app's box frozen over the preview.
     */
    static final long FRAME_TIMEOUT_MILLIS = 3000;

    /** The least time between two moves of the camera's regions, each of which costs a request. */
    static final long MIN_AREA_INTERVAL_MILLIS = 100;

    /** How far the subject moves before the camera is told, in focus-area units across 2000. */
    static final int MIN_AREA_SHIFT = 40;

    /** How much the subject's size changes, as a fraction, before the camera is told. */
    private static final float MIN_AREA_RESIZE = 0.15f;

    /**
     * The largest frame asked for. The tracker averages anything larger down to a few hundred
     * pixels before reading it, so a bigger frame only costs the camera bandwidth.
     */
    private static final int MAX_FRAME_WIDTH = 640;

    /** See {@link #MAX_FRAME_WIDTH}. */
    private static final int MAX_FRAME_HEIGHT = 480;

    /** The view the subject is reported on, and whose listener hears about it. */
    private final CameraView mView;

    /** The backend that supplies the frames and takes the focus area. */
    private final ICameraModule mModule;

    /** Finds the subject in each frame. Touched only on a frame thread, holding its own lock. */
    private final SubjectTracker mTracker = new SubjectTracker();

    /** Where results are reported. */
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    /** Gives the subject up once frames have stopped arriving. */
    private final Runnable mFrameTimeout = this::onFrameTimeout;

    /** A tap waiting for the next frame to pick its subject from, or null for none. */
    private final AtomicReference<Request> mPendingRequest = new AtomicReference<>();

    /** Bumped on the main thread by every start and stop; results tagged otherwise are stale. */
    private volatile int mGeneration;

    /** The view's size and orientation, refreshed on the main thread for the frame thread. */
    private volatile Geometry mGeometry = new Geometry(0, 0, 0);

    /** Frame analysis feeding the tracker, on a backend built on camera2. Main thread only. */
    @Nullable
    private FrameStream mFrameStream;

    /**
     * The thread the original camera API's frames are tracked on, since its callback arrives on
     * the main thread. Main thread only.
     */
    @Nullable
    private HandlerThread mFrameThread;

    /** Whether frames are being delivered. Main thread only. */
    private boolean mFramesRunning;

    /** Whether a subject is followed, or waits on a frame to be picked. Main thread only. */
    private boolean mTracking;

    /**
     * Whether the app has been told where a subject is since the last loss it heard of, and so
     * is owed one. A tap that never finds anything to follow has shown the app nothing to take
     * down. Main thread only.
     */
    private boolean mReported;

    /** The generation the tracker's subject belongs to. Frame thread only. */
    private int mTrackerGeneration;

    /** The last area the camera was told about. Frame thread only. */
    @Nullable
    private Rect mLastArea;

    /** When {@link #mLastArea} was sent, in uptime milliseconds. Frame thread only. */
    private long mLastAreaMillis;

    SubjectTracking(@NonNull CameraView view, @NonNull ICameraModule module) {
        mView = view;
        mModule = module;
    }

    /**
     * Starts the frames tracking needs ahead of a tap, so that the first one is answered at once.
     *
     * @return whether frames are running. False where this camera cannot track, where its
     *     frames are already taken by frame analysis, the barcode scanner, a sweep, a
     *     replaced background or a face mask, and while a photo mode is on, whose camera hands
     *     out no frames. Framing analysis gives them up to tracking.
     */
    @MainThread
    boolean prepare() {
        if (mFramesRunning) {
            return true;
        }
        if (!mModule.isSubjectTrackingSupported() || mView.isReadingFrames()
                || mView.isReplacingBackground() || mView.isShowingFaceMask()
                || mModule.isPhotoModeOn()) {
            return false;
        }
        // Tracking takes the frames framing analysis was reading, until it lets them go.
        mView.suspendDetections();
        mFramesRunning = startFrames();
        if (!mFramesRunning) {
            mView.updateDetections();
        }
        return mFramesRunning;
    }

    /**
     * Picks the subject under a point on the view, replacing any subject already followed.
     *
     * @return whether tracking started. False where this camera cannot track, in which case
     *     nothing will be reported.
     */
    @MainThread
    boolean start(float x, float y) {
        if (!prepare()) {
            return false;
        }
        mGeneration++;
        mTracking = true;
        refreshGeometry();
        mPendingRequest.set(new Request(x, y, mGeneration));
        mMainHandler.removeCallbacks(mFrameTimeout);
        mMainHandler.postDelayed(mFrameTimeout, FRAME_TIMEOUT_MILLIS);
        return true;
    }

    /** Stops following the subject, gives focus back to the camera, and tells the app if owed. */
    @MainThread
    void stop() {
        if (!mTracking) {
            return;
        }
        mGeneration++;
        mTracking = false;
        mPendingRequest.set(null);
        mMainHandler.removeCallbacks(mFrameTimeout);
        mModule.setSubjectArea(null);
        boolean owed = mReported;
        mReported = false;
        CameraView.SubjectTrackingListener listener = mView.getSubjectTrackingListener();
        if (owed && listener != null) {
            listener.onSubjectLost();
        }
    }

    /** Stops tracking, telling the app, and stops the frames it was reading. */
    @MainThread
    void release() {
        stop();
        if (!mFramesRunning) {
            return;
        }
        mFramesRunning = false;
        FrameStream stream = mFrameStream;
        mFrameStream = null;
        if (stream != null) {
            stream.close();
        }
        HandlerThread thread = mFrameThread;
        mFrameThread = null;
        if (thread != null) {
            mModule.setPreviewFrameListener(null);
            thread.quit();
        }
    }

    /** Whether a subject is being followed. */
    @MainThread
    boolean isTracking() {
        return mTracking;
    }

    /** Whether frames are being read for tracking. */
    @MainThread
    boolean isReadingFrames() {
        return mFramesRunning;
    }

    @MainThread
    private boolean startFrames() {
        if (ContextCompat.checkSelfPermission(mView.getContext(), Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 21 && mModule.isFrameAnalysisSupported()) {
            startFrameStream();
            return true;
        }
        return startPreviewFrames();
    }

    /**
     * Reads frames from frame analysis, which hands them over on a thread of its own. The caller
     * has checked the camera permission. The library's canvas, since a photo mode does not wait
     * for these frames: setting one lets the subject go first.
     */
    @RequiresApi(21)
    @MainThread
    private void startFrameStream() {
        FrameStream stream = FrameStream.forLibrary(mModule.getLibraryCanvas(),
                new FrameStream.Params().setMaxSize(new Size(MAX_FRAME_WIDTH, MAX_FRAME_HEIGHT)),
                frame -> {
                    Image.Plane luma = frame.getImage().getPlanes()[0];
                    onFrame(luma.getBuffer(), frame.getWidth(), frame.getHeight(),
                            luma.getRowStride(), frame.getRotationDegrees(), frame.isMirrored());
                });
        mFrameStream = stream;
        stream.startForLibrary();
    }

    /**
     * Reads frames from the original camera API's preview callback. It arrives on the main thread,
     * so each frame is tracked on a thread of this class's own, and one that comes while the last
     * is still being tracked is dropped rather than queued behind it.
     */
    @MainThread
    private boolean startPreviewFrames() {
        HandlerThread thread = new HandlerThread("CameraView-SubjectTracking");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        AtomicBoolean busy = new AtomicBoolean();
        boolean started = mModule.setPreviewFrameListener(
                (nv21, width, height, rotationDegrees, frontFacing, release) -> {
                    if (!busy.compareAndSet(false, true)) {
                        release.run();
                        return;
                    }
                    boolean posted = handler.post(() -> {
                        try {
                            // NV21 starts with its brightness plane, a byte per pixel.
                            onFrame(ByteBuffer.wrap(nv21), width, height, width, rotationDegrees,
                                    frontFacing);
                        } finally {
                            busy.set(false);
                            release.run();
                        }
                    });
                    if (!posted) {
                        // The thread has quit: tracking stopped.
                        busy.set(false);
                        release.run();
                    }
                });
        if (!started) {
            thread.quit();
            return false;
        }
        mFrameThread = thread;
        return true;
    }

    /**
     * Finds the subject in one frame, or picks it from the frame if a tap is waiting.
     *
     * @param luma the frame's brightness plane, a byte per pixel
     * @param sensorOrientation the clockwise turn, in degrees, that stands the frame upright in
     *     the device's natural orientation
     * @param mirrored whether the frame came from a user-facing lens, shown mirrored
     */
    @VisibleForTesting
    @WorkerThread
    void onFrame(@NonNull ByteBuffer luma, int width, int height, int rowStride,
            int sensorOrientation, boolean mirrored) {
        // A stream restarted quickly can overlap the last frame of the one it replaced.
        synchronized (mTracker) {
            FrameShape shape = new FrameShape(width, height, sensorOrientation, mirrored);
            Request request = mPendingRequest.getAndSet(null);
            if (request != null) {
                mTrackerGeneration = request.generation;
                Geometry geometry = mGeometry;
                float[] point = {request.x, request.y};
                Matrix viewToFrame = new Matrix();
                frameToView(shape, geometry).invert(viewToFrame);
                viewToFrame.mapPoints(point);
                mLastArea = null;
                if (!mTracker.start(luma, width, height, rowStride, point[0], point[1])) {
                    int generation = request.generation;
                    mMainHandler.post(() -> onNothingToTrack(generation, request.x, request.y));
                    return;
                }
                report(shape, geometry, mTracker.getBounds(), request.generation);
                return;
            }

            if (mGeneration != mTrackerGeneration) {
                mTracker.stop();
            }
            if (!mTracker.isTracking()) {
                return;
            }
            RectF bounds = mTracker.track(luma, width, height, rowStride);
            int generation = mTrackerGeneration;
            if (bounds == null) {
                mMainHandler.post(() -> onLost(generation));
                return;
            }
            report(shape, mGeometry, bounds, generation);
        }
    }

    /** Hands a frame's result to the main thread, and moves the camera's regions if worth it. */
    @WorkerThread
    private void report(@NonNull FrameShape shape, @NonNull Geometry geometry,
            @NonNull RectF bounds, int generation) {
        RectF onView = new RectF(bounds);
        frameToView(shape, geometry).mapRect(onView);
        Rect area = toFocusArea(bounds, shape.width, shape.height);
        long now = SystemClock.uptimeMillis();
        boolean moveArea = shouldMoveArea(mLastArea, area, now - mLastAreaMillis);
        if (moveArea) {
            mLastArea = area;
            mLastAreaMillis = now;
        }
        mMainHandler.post(() -> onTracked(generation, onView, moveArea ? area : null));
    }

    @MainThread
    private void onTracked(int generation, @NonNull RectF onView, @Nullable Rect area) {
        if (generation != mGeneration || !mTracking) {
            return;
        }
        refreshGeometry();
        mMainHandler.removeCallbacks(mFrameTimeout);
        mMainHandler.postDelayed(mFrameTimeout, FRAME_TIMEOUT_MILLIS);
        if (area != null) {
            mModule.setSubjectArea(area);
        }
        CameraView.SubjectTrackingListener listener = mView.getSubjectTrackingListener();
        if (listener != null) {
            mReported = true;
            listener.onSubjectTracked(onView);
        }
    }

    @MainThread
    private void onLost(int generation) {
        if (generation == mGeneration) {
            stop();
        }
    }

    /**
     * Answers a tap on something flat with the focus the tap would have had anyway, so tapping a
     * blank wall still focuses on it.
     */
    @MainThread
    private void onNothingToTrack(int generation, float x, float y) {
        if (generation != mGeneration) {
            return;
        }
        stop();
        mView.focusAt(x, y);
    }

    /**
     * Gives the subject up when frames stop, and lets go of the frames too: whatever stopped them
     * may have taken the stream they came from. The next tap starts them again.
     */
    @MainThread
    private void onFrameTimeout() {
        Log.w(TAG, "Subject tracking stopped receiving frames");
        release();
    }

    @MainThread
    private void refreshGeometry() {
        mGeometry = new Geometry(mView.getWidth(), mView.getHeight(), mView.getDisplayRotation());
    }

    /**
     * Maps a frame onto the view, as the preview shows it.
     *
     * <p>A frame is in the sensor's orientation, so it is turned upright for the display's current
     * rotation and scaled to cover the view. A user-facing lens is shown mirrored, and a mirror
     * reverses which way the display's rotation turns the picture, hence the sum rather than the
     * difference for one.</p>
     */
    @VisibleForTesting
    @NonNull
    static Matrix frameToView(@NonNull FrameShape frame, @NonNull Geometry geometry) {
        int rotation = frame.mirrored
                ? frame.sensorOrientation + geometry.displayRotation
                : frame.sensorOrientation - geometry.displayRotation;
        return TransformMath.centerCrop(new RectF(0, 0, frame.width, frame.height),
                TransformMath.within360(rotation), frame.mirrored,
                geometry.width, geometry.height);
    }

    /**
     * The area a camera focuses on for a subject at these bounds, from -1000 to 1000 across the
     * frame, which is the space {@link ICameraModule#focus} takes. Frames are in the sensor's
     * orientation and unmirrored, as that space is, so no turning is needed.
     */
    @VisibleForTesting
    @NonNull
    static Rect toFocusArea(@NonNull RectF bounds, int width, int height) {
        Rect area = new Rect(
                normalize(bounds.left, width),
                normalize(bounds.top, height),
                normalize(bounds.right, width),
                normalize(bounds.bottom, height));
        if (area.width() == 0) {
            area.right = Math.min(1000, area.left + 1);
            area.left = area.right - 1;
        }
        if (area.height() == 0) {
            area.bottom = Math.min(1000, area.top + 1);
            area.top = area.bottom - 1;
        }
        return area;
    }

    /**
     * Whether a new area is worth a request: each change rewrites the camera's repeating request
     * and can restart its focus search, so a subject standing still keeps the area it has.
     */
    @VisibleForTesting
    static boolean shouldMoveArea(@Nullable Rect last, @NonNull Rect next, long sinceLastMillis) {
        if (last == null) {
            return true;
        }
        if (sinceLastMillis < MIN_AREA_INTERVAL_MILLIS) {
            return false;
        }
        boolean moved = Math.abs(next.centerX() - last.centerX()) > MIN_AREA_SHIFT
                || Math.abs(next.centerY() - last.centerY()) > MIN_AREA_SHIFT;
        boolean resized = Math.abs(next.width() - last.width()) > last.width() * MIN_AREA_RESIZE
                || Math.abs(next.height() - last.height()) > last.height() * MIN_AREA_RESIZE;
        return moved || resized;
    }

    /** Maps a position across a frame of this size onto -1000 to 1000. */
    private static int normalize(float value, int size) {
        int normalized = Math.round(-1000 + 2000 * value / size);
        return Math.max(-1000, Math.min(1000, normalized));
    }

    /** A tap waiting for a frame. */
    private static final class Request {
        /** Where the tap landed, in view pixels. */
        final float x;

        /** See {@link #x}. */
        final float y;

        /** The start this tap belongs to. */
        final int generation;

        Request(float x, float y, int generation) {
            this.x = x;
            this.y = y;
            this.generation = generation;
        }
    }

    /** How a frame lies relative to the device, which says where its pixels land on the view. */
    @VisibleForTesting
    static final class FrameShape {
        /** The frame's size, in the sensor's orientation. */
        final int width;

        /** See {@link #width}. */
        final int height;

        /** The clockwise turn, in degrees, that stands the frame upright. */
        final int sensorOrientation;

        /** Whether the frame came from a user-facing lens, whose preview is shown mirrored. */
        final boolean mirrored;

        FrameShape(int width, int height, int sensorOrientation, boolean mirrored) {
            this.width = width;
            this.height = height;
            this.sensorOrientation = sensorOrientation;
            this.mirrored = mirrored;
        }
    }

    /** What the frame thread needs to know about the view to map a frame onto it. */
    @VisibleForTesting
    static final class Geometry {
        /** The view's size, in pixels. */
        final int width;

        /** See {@link #width}. */
        final int height;

        /** The display's rotation, in degrees. */
        final int displayRotation;

        Geometry(int width, int height, int displayRotation) {
            this.width = width;
            this.height = height;
            this.displayRotation = displayRotation;
        }
    }
}
