package com.xlythe.view.camera;

import android.Manifest;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Looper;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RequiresPermission;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.stream.VideoRecorder;

import java.io.Closeable;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static android.os.Process.THREAD_PRIORITY_DISPLAY;
import static android.os.Process.THREAD_PRIORITY_VIDEO;
import static android.os.Process.setThreadPriority;

/**
 * The camera's frames, one at a time, for code that wants to look at them.
 *
 * <p>This is the general form of what the barcode scanner does: attach a surface to whichever
 * backend is running, pull frames off it as fast as they are produced, and hand each one to an
 * analyzer. It exists so that detection - faces, text, objects, a model of your own - does not
 * have to be built into the library to be possible, and so that every analyzer gets the same
 * answer about where a frame's pixels land on screen.</p>
 *
 * <p>Frames arrive on a background thread and only the most recent one is kept, so an analyzer
 * that takes longer than a frame interval drops frames rather than falling behind. A
 * {@link Frame}'s planes belong to the camera and are recycled as soon as
 * {@link Analyzer#onFrame} returns: anything that outlives the call has to be copied out.</p>
 *
 * <p>Start one with {@link CameraView#startFrameAnalysis}.</p>
 */
public final class FrameStream implements Closeable {
    private static final String TAG = CameraView.class.getSimpleName();

    /** Maximum time allowed for the backend to hand over a surface. */
    private static final long SURFACE_TIMEOUT_SECONDS = 10;

    /** How long to wait before asking the camera for another frame. */
    private static final long IDLE_POLL_MILLIS = 10;

    /**
     * Three buffers: one the analyzer reads, the newest frame kept for it meanwhile, and one more
     * taken in to replace that, so the camera always has somewhere to write.
     */
    private static final int BUFFER_COUNT = 3;

    /**
     * The surface frame analysis reads planes from, as a backend is handed it.
     *
     * <p>A backend has to fill it from the camera itself. A camera that shares one stream among
     * more outputs than it can hold copies the shared frames to each with OpenGL, and OpenGL
     * cannot write the planes of a buffer that is read as YUV: the reader is handed buffers it
     * cannot lock, and reading a plane aborts the process.</p>
     *
     * <p>A backend that reads frames for itself, as CameraX's analysis does, can hand them over
     * through {@link #offerFrame} instead of asking for the surface. The stream takes frames from
     * either, and from one and then the other as the backend rebinds.</p>
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public interface FrameSurfaceProvider extends VideoRecorder.SurfaceProvider {
        /**
         * The pixel format the frames are read in. A backend hands over only frames in this
         * format, and otherwise asks for the surface.
         */
        int getImageFormat();

        /**
         * Takes a frame the backend read itself, in place of one written into the surface.
         *
         * <p>Returns at once. Only the newest frame waits for the analyzer, as with the surface,
         * so one not yet analyzed when a newer one arrives is released unread.</p>
         *
         * @param orientation the clockwise turn, in degrees, that makes the frame upright
         * @param flipped whether the frame comes from a user-facing lens
         * @param release gives the frame back to the camera. Run once, on any thread: when the
         *     analyzer returns from the frame, when a newer frame replaces it, or at once if the
         *     stream has ended.
         */
        @RequiresApi(19)
        @AnyThread
        void offerFrame(@NonNull Image image, int orientation, boolean flipped,
                @NonNull Runnable release);

        /**
         * Takes a frame the backend has only as planes, with no {@link Image} behind it, as the
         * old camera API's preview callback gives them. Otherwise as {@link #offerFrame}. One
         * that reads only images, as a stream shared among a Camera2 session's readers does,
         * gives the frame straight back.
         *
         * @param format the frame's {@link ImageFormat}
         * @param timestampNanos when the frame was taken, on the boot clock
         */
        @AnyThread
        default void offerPlanes(int width, int height, int format, long timestampNanos,
                @NonNull Plane[] planes, int orientation, boolean flipped,
                @NonNull Runnable release) {
            release.run();
        }
    }

    /** What an analyzer is given for each frame the camera produces. */
    public interface Analyzer {
        /**
         * Called on a background thread for each frame.
         *
         * <p>The frame's image is recycled when this returns.</p>
         */
        void onFrame(@NonNull Frame frame);
    }

    /** What the analyzer wants from the camera. */
    public static final class Params {
        @Nullable private Size mMaxSize;
        private int mImageFormat = ImageFormat.YUV_420_888;

        /**
         * Caps the frame size, which is otherwise whatever the preview is using.
         *
         * <p>Detection costs scale with pixels, and most detectors are no better at full preview
         * resolution than at a fraction of it. The backend picks the closest size it supports
         * within this bound, so the frames are usually smaller than asked for and never larger.
         * </p>
         */
        @RequiresApi(21)
        @NonNull
        public Params setMaxSize(@Nullable Size maxSize) {
            mMaxSize = maxSize;
            return this;
        }

        @Nullable
        public Size getMaxSize() {
            return mMaxSize;
        }

        /**
         * The pixel format of the frames, {@link ImageFormat#YUV_420_888} by default.
         *
         * <p>YUV is the format every camera can produce without conversion, and the one ML Kit and
         * most native detectors take. {@link ImageFormat#PRIVATE} is worth asking for when the
         * frames only ever go to the GPU.</p>
         */
        @NonNull
        public Params setImageFormat(int imageFormat) {
            mImageFormat = imageFormat;
            return this;
        }

        public int getImageFormat() {
            return mImageFormat;
        }
    }

    /**
     * One plane of a frame's pixels, laid out as an {@link Image.Plane} is: rows
     * {@link #getRowStride} bytes apart, samples {@link #getPixelStride} bytes apart within a row.
     */
    public static final class Plane {
        /** The plane's bytes, positioned at its first sample. */
        private final ByteBuffer mBuffer;
        /** The bytes from one row's first sample to the next row's. */
        private final int mRowStride;
        /** The bytes from one sample to the next within a row. */
        private final int mPixelStride;

        /** @hide */
        @RestrictTo(RestrictTo.Scope.LIBRARY)
        public Plane(@NonNull ByteBuffer buffer, int rowStride, int pixelStride) {
            mBuffer = buffer;
            mRowStride = rowStride;
            mPixelStride = pixelStride;
        }

        /**
         * The plane's bytes, from its first sample. Read them during the
         * {@link Analyzer#onFrame} call that received the frame, and do not keep them.
         */
        @NonNull
        public ByteBuffer getBuffer() {
            return mBuffer;
        }

        /** The bytes from the start of one row to the start of the next. */
        public int getRowStride() {
            return mRowStride;
        }

        /** The bytes from one sample to the next within a row. */
        public int getPixelStride() {
            return mPixelStride;
        }
    }

    /** One frame, valid for the duration of the {@link Analyzer#onFrame} call that received it. */
    public final class Frame {
        /** The camera's image, or null where the backend has only the frame's planes. */
        @Nullable
        private final Image mImage;
        /** The frame's width, in its own pixels. */
        private final int mWidth;
        /** The frame's height, in its own pixels. */
        private final int mHeight;
        /** The frame's {@link ImageFormat}. */
        private final int mFormat;
        /** When the frame was taken, in nanoseconds. */
        private final long mTimestampNanos;
        /** The frame's planes, or null until asked for where they come from {@link #mImage}. */
        @Nullable
        private Plane[] mPlanes;
        /** The clockwise turn, in degrees, that makes the frame upright. */
        private final int mRotationDegrees;
        /** Whether the frame came from a user-facing lens. */
        private final boolean mMirrored;
        /** What the camera noted of the frame as it captured it, once looked up, or null. */
        @Nullable
        private ICameraModule.CapturedFrame mCaptured;
        /** Whether {@link #mCaptured} has been looked up, so a frame never waits twice. */
        private boolean mCapturedLooked;

        @RequiresApi(19)
        Frame(@NonNull Image image, int rotationDegrees, boolean mirrored) {
            mImage = image;
            mWidth = image.getWidth();
            mHeight = image.getHeight();
            mFormat = image.getFormat();
            mTimestampNanos = image.getTimestamp();
            mRotationDegrees = rotationDegrees;
            mMirrored = mirrored;
        }

        Frame(int width, int height, int format, long timestampNanos, @NonNull Plane[] planes,
                int rotationDegrees, boolean mirrored) {
            mImage = null;
            mWidth = width;
            mHeight = height;
            mFormat = format;
            mTimestampNanos = timestampNanos;
            mPlanes = planes;
            mRotationDegrees = rotationDegrees;
            mMirrored = mirrored;
        }

        /**
         * Whether the frame has an {@link Image} behind it. Below API 23, a frame from the old
         * camera API has only its planes, as does one CameraX copies for analysis started during
         * a recording.
         */
        public boolean hasImage() {
            return mImage != null;
        }

        /**
         * The camera's own image. Do not close it, and do not keep it.
         *
         * @throws IllegalStateException if the frame has no image, as {@link #hasImage} says:
         *     read {@link #getPlanes} instead, which every frame has
         */
        @RequiresApi(19)
        @NonNull
        public Image getImage() {
            if (mImage == null) {
                throw new IllegalStateException("This frame has no Image: read its planes");
            }
            return mImage;
        }

        /**
         * The frame's pixels, plane by plane: for {@link ImageFormat#YUV_420_888}, luma, then
         * the blue difference (U), then the red (V), as an {@link Image}'s are.
         */
        @NonNull
        public Plane[] getPlanes() {
            Plane[] planes = mPlanes;
            if (planes == null && mImage != null && Build.VERSION.SDK_INT >= 19) {
                Image.Plane[] imagePlanes = mImage.getPlanes();
                planes = new Plane[imagePlanes.length];
                for (int i = 0; i < imagePlanes.length; i++) {
                    planes[i] = new Plane(imagePlanes[i].getBuffer(),
                            imagePlanes[i].getRowStride(), imagePlanes[i].getPixelStride());
                }
                mPlanes = planes;
            }
            return planes == null ? new Plane[0] : planes;
        }

        /** The frame's {@link ImageFormat}: what {@link Params#setImageFormat} asked for. */
        public int getFormat() {
            return mFormat;
        }

        /**
         * When the frame was taken, in nanoseconds, on the clock {@link MotionStream}'s samples
         * use: the camera's own where it gives one, and otherwise the boot clock as the frame
         * arrived.
         */
        public long getTimestamp() {
            return mTimestampNanos;
        }

        public int getWidth() {
            return mWidth;
        }

        public int getHeight() {
            return mHeight;
        }

        /**
         * The clockwise rotation, in degrees, that makes this frame upright.
         *
         * <p>Frames come off the sensor in the sensor's own orientation, which on almost every
         * phone is a quarter turn from the way the device is held. This is the value ML Kit's
         * {@code InputImage} and most other detectors take.</p>
         */
        public int getRotationDegrees() {
            return mRotationDegrees;
        }

        /** Whether the frame came from a user-facing lens, whose image is a mirror of the scene. */
        public boolean isMirrored() {
            return mMirrored;
        }

        /** The frame's size once {@link #getRotationDegrees} has been applied. */
        @RequiresApi(21)
        @NonNull
        public Size getUprightSize() {
            return TransformMath.rotateSize(
                    new Size(getWidth(), getHeight()), mRotationDegrees);
        }

        /**
         * What the lens did to this frame, in its own pixels: its intrinsics, distortion and
         * pose, and how long its rows were exposed and read out, for fusing it with
         * {@link MotionStream}'s samples, whose timestamps are on the same clock as
         * {@link #getTimestamp}.
         *
         * <p>A camera can hand a frame over before it says how it captured it, so this waits up
         * to a few frames' time for that, on the analyzer's thread.</p>
         *
         * @return the calibration, or null where the camera said nothing of this frame or its
         *     lens, or this stream is not attached to a view
         */
        @WorkerThread
        @Nullable
        public LensCalibration getLensCalibration() {
            CameraView view = mCameraView;
            return view == null ? null
                    : view.getLensCalibration(mTimestampNanos, getWidth(), getHeight());
        }

        /**
         * What the camera read as it captured this frame: its ISO, exposure time and focus
         * distance, with no colour temperature. Null where the camera says nothing of each frame,
         * as the old camera API doesn't. Waits, as {@link #getLensCalibration} does, for a camera
         * that hands the frame over before it says how it captured it.
         *
         * @hide
         */
        @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
        @WorkerThread
        @Nullable
        public CameraReadings getReadingsForLibrary() {
            ICameraModule.CapturedFrame captured = captured();
            return captured == null || Build.VERSION.SDK_INT < 21 ? null : captured.readings();
        }

        /**
         * This frame's place among every frame its camera captured, counting up from any start,
         * so the gap from an earlier frame's is how many frames came between them; or -1 where
         * it isn't known.
         *
         * @hide
         */
        @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
        @WorkerThread
        public long getSequenceForLibrary() {
            ICameraModule.CapturedFrame captured = captured();
            return captured == null ? -1 : captured.sequence;
        }

        /** What the camera noted of this frame as it captured it, looked up once, or null. */
        @WorkerThread
        @Nullable
        private ICameraModule.CapturedFrame captured() {
            if (!mCapturedLooked) {
                CameraView view = mCameraView;
                mCaptured = view == null ? null : view.getCapturedFrame(mTimestampNanos);
                mCapturedLooked = true;
            }
            return mCaptured;
        }

        /**
         * Maps this frame's pixels onto the CameraView showing it.
         *
         * <p>Use this to draw over the preview: run the detection in frame coordinates, then map
         * the result through this matrix to get view coordinates. It turns the frame upright for
         * the device's current orientation and scales it to cover the view, which is what the
         * preview itself does with the same frames, so a point on a face lands on that face.</p>
         *
         * <p>Mirroring is left to the caller. {@link #isMirrored} says whether the frame came from
         * a user-facing lens; whether the preview shows it mirrored is up to the backend.</p>
         *
         * @return the mapping, or an identity matrix if the view is not laid out or this stream is
         *     not attached to one
         */
        @NonNull
        public Matrix getFrameToViewTransform() {
            CameraView view = mCameraView;
            if (view == null) {
                return new Matrix();
            }
            return TransformMath.centerCrop(
                    new RectF(0f, 0f, getWidth(), getHeight()),
                    TransformMath.within360(mRotationDegrees - view.getDisplayRotation()),
                    false /* the caller decides about mirroring */,
                    view.getWidth(), view.getHeight());
        }
    }

    /** The backend's surfaces. */
    private final VideoRecorder.Canvas mCanvas;

    /** The view the frames are being previewed on, for {@link Frame#getFrameToViewTransform}. */
    @Nullable
    private final CameraView mCameraView;

    private final Params mParams;
    private final Analyzer mAnalyzer;

    /** Whether the background thread should keep pulling frames. */
    private final AtomicBoolean mIsAlive = new AtomicBoolean();

    /** The thread pulling frames, once started. */
    private final AtomicReference<Thread> mThread = new AtomicReference<>();

    /** The surface provider the pump attached to the camera, until it is detached. */
    private final AtomicReference<VideoRecorder.SurfaceProvider> mAttached =
            new AtomicReference<>();

    /**
     * Held while the pump hands its surface to the camera and while the stream stops, so a
     * stream stopped first never hands it over, and one stopped after finds it handed over.
     */
    private final Object mAttachLock = new Object();

    /**
     * Lets frames reach the analyzer until the stream is closed, so none is handed over once
     * closing returns, even by a pump that has yet to notice.
     */
    private final ReleaseGate mDelivery = new ReleaseGate();

    FrameStream(@NonNull VideoRecorder.Canvas canvas, @Nullable CameraView cameraView,
            @NonNull Params params, @NonNull Analyzer analyzer) {
        mCanvas = canvas;
        mCameraView = cameraView;
        mParams = params;
        mAnalyzer = analyzer;
    }

    /** Whether frames are being delivered. */
    public boolean isAnalyzing() {
        return mIsAlive.get();
    }

    /**
     * A stream the library reads for itself. An app starts one with
     * {@link CameraView#startFrameAnalysis(Analyzer)} instead.
     *
     * @hide
     */
    @RequiresApi(19)
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @NonNull
    public static FrameStream forLibrary(@NonNull VideoRecorder.Canvas canvas,
            @NonNull Params params, @NonNull Analyzer analyzer) {
        return new FrameStream(canvas, null /* view */, params, analyzer);
    }

    /** Starts delivering frames. Does nothing if already started. */
    @RequiresPermission(Manifest.permission.CAMERA)
    public void start() {
        startPump();
    }

    /**
     * Starts delivering frames to the library, whose caller checked the camera permission at run
     * time and fell back without it, which lint cannot follow up a tap or a camera callback.
     *
     * @hide
     */
    @RequiresApi(19)
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public void startForLibrary() {
        startPump();
    }

    /** Starts the thread that reads frames. Does nothing if already started. */
    private void startPump() {
        if (mDelivery.isClosed()) {
            // Its frames would never reach the analyzer: each start takes a stream of its own.
            Log.w(TAG, "A closed FrameStream cannot be started again");
            return;
        }
        if (!mIsAlive.compareAndSet(false, true)) {
            Log.w(TAG, "FrameStream is already running");
            return;
        }
        Thread thread = new Thread(this::pump, "CameraView-FrameAnalysis");
        thread.setDaemon(true);
        mThread.set(thread);
        thread.start();
    }

    /** Stops delivering frames and waits briefly for the thread to notice. */
    @Override
    public void close() {
        Thread thread = stop();
        if (thread == null) {
            return;
        }
        try {
            thread.join(300);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Stops delivering frames as {@link #close} does, but returns at once: a frame the analyzer
     * is reading finishes on the stream's thread, and no other is handed to it. For a stream the
     * main thread turns off, whose analyzer lets its own model go once that frame is done.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    public void closeWithoutWaiting() {
        stop();
    }

    /**
     * Stops delivering frames as {@link #closeWithoutWaiting} does, returning at once, and runs
     * {@code release} on the release thread once the frame the analyzer is reading, if any, is
     * done. For an analyzer whose models go with the stream, which a frame still being read
     * must not see go. Only the first close of a stream hands a release on: one already closed
     * never runs {@code release}.
     */
    @AnyThread
    void closeThenRelease(@NonNull Runnable release) {
        // The gate first, so no frame reaches the analyzer once the release is handed over.
        mDelivery.closeThenRelease(release);
        stop();
    }

    /**
     * Stops delivering frames and tells the thread pulling them to end.
     *
     * @return that thread, for the caller to wait for, or null when there is none other than the
     *     caller's own
     */
    @AnyThread
    @Nullable
    private Thread stop() {
        mIsAlive.set(false);
        mDelivery.close();
        // The pump's own detach waits on the main thread, which close() then waits for the pump
        // on, so from the main thread the camera is let go of now: a session rebuilt without the
        // stream is then on its way before anything asked for next, which waits for it.
        VideoRecorder.SurfaceProvider attached;
        synchronized (mAttachLock) {
            attached = mAttached.get();
        }
        // Only the pump, from API 19, attaches anything.
        if (attached != null && Build.VERSION.SDK_INT >= 19
                && Looper.myLooper() == Looper.getMainLooper()) {
            mCanvas.detachSurface(attached);
        }
        Thread thread = mThread.getAndSet(null);
        if (thread == null || thread == Thread.currentThread()) {
            return null;
        }
        thread.interrupt();
        return thread;
    }

    private void pump() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            setThreadPriority(THREAD_PRIORITY_VIDEO);
        } else {
            setThreadPriority(THREAD_PRIORITY_DISPLAY);
        }

        // The backend decides the frame size and tells us only as it asks for the surface to
        // fill, so the reader is made then, on its thread. It asks again whenever it rebuilds its
        // session, a lens switch among them, and a new size gets a new reader. A backend that
        // reads the frames itself hands each one over instead, saying what it is as it does.
        Readers readers = new Readers(mParams.getImageFormat());
        VideoRecorder.SurfaceProvider provider = new FrameSurfaceProvider() {
            @Override
            public Surface getSurface(int width, int height, int orientation, boolean flipped) {
                if (Build.VERSION.SDK_INT < 19) {
                    throw new UnsupportedOperationException(
                            "Frames are read from a surface from API 19");
                }
                return readers.surfaceFor(new Configuration(width, height, orientation, flipped));
            }

            @Nullable
            @Override
            public Size getMaxSize() {
                return mParams.getMaxSize();
            }

            @Override
            public int getImageFormat() {
                return mParams.getImageFormat();
            }

            @Override
            public void offerFrame(@NonNull Image image, int orientation, boolean flipped,
                    @NonNull Runnable release) {
                readers.offer(new Offered(image, orientation, flipped, release));
            }

            @Override
            public void offerPlanes(int width, int height, int format, long timestampNanos,
                    @NonNull Plane[] planes, int orientation, boolean flipped,
                    @NonNull Runnable release) {
                readers.offer(new Offered(width, height, format, timestampNanos, planes,
                        orientation, flipped, release));
            }
        };
        synchronized (mAttachLock) {
            // A stream stopped before it got here has nothing to give back, and a camera handed
            // the surface now would rebuild its session around a stream that reads nothing.
            if (!mIsAlive.get()) {
                return;
            }
            mAttached.set(provider);
            mCanvas.attachSurface(provider);
        }

        if (Build.VERSION.SDK_INT >= 19) {
            // Keeps the reader emptied while a frame is analyzed, so a slow analyzer never
            // leaves the camera without a buffer, which holds up its requests, the preview's
            // among them. Below API 19 frames are only ever handed over, and nothing is read.
            Thread keeper =
                    new Thread(readers::keepNewestWhileAnalyzing, "CameraView-FrameKeeper");
            keeper.setDaemon(true);
            keeper.start();
        }
        try {
            readers.awaitFirst(SURFACE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            while (mIsAlive.get()) {
                Offered offered = readers.takeOffered();
                if (offered != null) {
                    try {
                        analyze(offered);
                    } finally {
                        offered.release.run();
                    }
                    continue;
                }
                boolean read = Build.VERSION.SDK_INT >= 19 && analyzeFromReader(readers);
                if (!read) {
                    try {
                        readers.awaitOffer(IDLE_POLL_MILLIS);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } catch (InterruptedException | TimeoutException | RuntimeException error) {
            Log.e(TAG, "Exception with the frame analysis stream", error);
        } finally {
            mIsAlive.set(false);
            readers.stopTaking();
            // Again where close() let go of it already, which changes nothing but waits for the
            // camera to stop filling the surface, emptying the reader meanwhile, before it closes.
            detachWhileDraining(provider, readers);
            mAttached.set(null);
            readers.closeAll();
        }
    }

    /**
     * Analyzes the newest frame in the readers, if there is one.
     *
     * @return whether there was one
     */
    @RequiresApi(19)
    @WorkerThread
    private boolean analyzeFromReader(@NonNull Readers readers) {
        Kept kept = readers.takeKept();
        Configured frames = kept != null ? kept.from : readers.current();
        Image image = kept != null ? kept.image
                : frames == null ? null : frames.reader.acquireLatestImage();
        if (image == null) {
            return false;
        }
        // A frame in the newest reader means the camera writes there now, and no longer into the
        // readers before it.
        readers.closeRetiredOnFrameFrom(frames.reader);
        readers.setAnalyzing(true);
        try {
            analyze(image, frames.configuration.orientation, frames.configuration.flipped);
        } finally {
            readers.setAnalyzing(false);
            image.close();
        }
        return true;
    }

    /**
     * Tells the backend the surface is going, and lets go of every frame that reaches it until
     * the backend says the camera has. The camera writes into the reader until its session
     * without it is up, and a reader nobody empties runs out of buffers, which holds up the
     * camera's requests, the preview's frames among them. A camera that never completes a
     * request it found no buffer for, as the API 37 emulator's does, then fails the next session.
     */
    @WorkerThread
    private void detachWhileDraining(@NonNull VideoRecorder.SurfaceProvider provider,
            @NonNull Readers readers) {
        // A stream closing interrupts this thread, which the wait below would take as its own.
        boolean interrupted = Thread.interrupted();
        Thread detaching = new Thread(() -> {
            try {
                mCanvas.detachSurface(provider);
            } catch (RuntimeException error) {
                Log.e(TAG, "Unable to give the frame analysis surface back", error);
            }
        }, "CameraView-FrameDetach");
        detaching.setDaemon(true);
        detaching.start();
        while (detaching.isAlive()) {
            readers.drain();
            try {
                detaching.join(IDLE_POLL_MILLIS);
            } catch (InterruptedException error) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Hands one frame to the analyzer, which may throw without ending the stream, unless the
     * stream has been closed.
     */
    @RequiresApi(19)
    @WorkerThread
    private void analyze(@NonNull Image image, int orientation, boolean flipped) {
        analyze(new Frame(image, orientation, flipped));
    }

    /** Hands a frame the backend handed over to the analyzer. */
    @WorkerThread
    private void analyze(@NonNull Offered offered) {
        if (offered.image != null && Build.VERSION.SDK_INT >= 19) {
            analyze((Image) offered.image, offered.orientation, offered.flipped);
        } else if (offered.planes != null) {
            analyze(new Frame(offered.width, offered.height, offered.format,
                    offered.timestampNanos, offered.planes, offered.orientation,
                    offered.flipped));
        }
    }

    /**
     * Hands one frame to the analyzer, which may throw without ending the stream, unless the
     * stream has been closed.
     */
    @WorkerThread
    private void analyze(@NonNull Frame frame) {
        if (!mDelivery.enter()) {
            return;
        }
        try {
            mAnalyzer.onFrame(frame);
        } catch (RuntimeException error) {
            Log.w(TAG, "Frame analysis failed", error);
        } finally {
            mDelivery.exit();
        }
    }

    /**
     * The readers the backend has been handed: the one it was given last, which frames are read
     * from, and any before it that the camera may still be writing into. Also the frame the
     * backend handed over last, until the pump takes it.
     *
     * <p>Asked for on the backend's thread and read on the pump's, so every method holds the
     * lock. A reader the backend has moved away from stays open until a frame reaches the newer
     * one, since closing it while the session being replaced still writes there would fail that
     * session's last requests.</p>
     *
     * <p>A frame handed over leaves the readers as they are. Nothing says the camera is done
     * with a reader then, and a backend that goes back to the surface asks for it again, and is
     * handed the reader it had, or a new one for a new size.</p>
     */
    private static final class Readers {
        /** The pixel format every reader is made in. */
        private final int mImageFormat;

        /** The reader frames are read from, with what they are, or null until the first. */
        @Nullable
        private Configured mCurrent;

        /** Readers handed out before {@link #mCurrent}, waiting to be closed. */
        private final List<ImageReader> mRetired = new ArrayList<>();

        /** The frame the backend handed over last, until the pump takes it. */
        @Nullable
        private Offered mOffered;

        /** Whether the backend has handed over a frame, which starts the stream as a surface does. */
        private boolean mWasOffered;

        /** Whether the stream has ended, after which no surface is handed out. */
        private boolean mClosed;

        /** Whether the pump has stopped, after which a frame handed over goes straight back. */
        private boolean mStopped;

        /** Whether the pump is analyzing a frame, while which the readers are kept emptied. */
        private boolean mAnalyzing;

        /** The newest frame taken from a reader while the pump was busy, for it next, or null. */
        @Nullable
        private Kept mKept;

        Readers(int imageFormat) {
            mImageFormat = imageFormat;
        }

        /**
         * The surface for frames of this shape: the current reader's when the size is unchanged,
         * whose frames then report the new rotation and lens, and a new reader's otherwise.
         */
        @RequiresApi(19)
        @AnyThread
        @NonNull
        synchronized Surface surfaceFor(@NonNull Configuration configuration) {
            if (mClosed) {
                throw new IllegalStateException("The frame stream has ended");
            }
            Configured current = mCurrent;
            if (current != null && current.configuration.width == configuration.width
                    && current.configuration.height == configuration.height) {
                mCurrent = new Configured(current.reader, configuration);
                return current.reader.getSurface();
            }
            ImageReader reader = ImageReader.newInstance(configuration.width,
                    configuration.height, mImageFormat, BUFFER_COUNT);
            if (current != null) {
                mRetired.add(current.reader);
            }
            mCurrent = new Configured(reader, configuration);
            notifyAll();
            return reader.getSurface();
        }

        /** Waits for the backend to ask for its first surface, or hand over its first frame. */
        @WorkerThread
        synchronized void awaitFirst(long timeout, @NonNull TimeUnit unit)
                throws InterruptedException, TimeoutException {
            long deadline = System.nanoTime() + unit.toNanos(timeout);
            while (mCurrent == null && !mWasOffered) {
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remaining <= 0) {
                    throw new TimeoutException(
                            "No surface was asked for within " + timeout + " " + unit);
                }
                wait(remaining);
            }
        }

        /** The reader frames are read from now, or null if the backend only hands them over. */
        @AnyThread
        @Nullable
        synchronized Configured current() {
            return mCurrent;
        }

        /**
         * Keeps a frame the backend handed over for the pump, and releases the one it replaces,
         * or this one if the pump has stopped.
         *
         * <p>The release runs outside the lock, since giving a frame back to the camera can have
         * it hand over the next one from inside the call.</p>
         */
        @AnyThread
        void offer(@NonNull Offered frame) {
            Offered dropped;
            synchronized (this) {
                if (mStopped || mClosed) {
                    dropped = frame;
                } else {
                    dropped = mOffered;
                    mOffered = frame;
                    mWasOffered = true;
                    notifyAll();
                }
            }
            if (dropped != null) {
                dropped.release.run();
            }
        }

        /**
         * Releases the frame waiting for the pump, which has stopped analyzing, and releases each
         * one handed over from now on as it arrives, rather than once the stream has finished
         * ending: telling the backend the surface is going can take a while.
         */
        @WorkerThread
        void stopTaking() {
            Offered waiting;
            synchronized (this) {
                mStopped = true;
                waiting = mOffered;
                mOffered = null;
            }
            if (waiting != null) {
                waiting.release.run();
            }
        }

        /** The frame the backend handed over, now the pump's to analyze and release, or null. */
        @WorkerThread
        @Nullable
        synchronized Offered takeOffered() {
            Offered offered = mOffered;
            mOffered = null;
            return offered;
        }

        /**
         * Waits up to this long for the backend to hand over a frame, which is also how long the
         * pump waits before it looks in the reader again.
         */
        @WorkerThread
        synchronized void awaitOffer(long millis) throws InterruptedException {
            if (mOffered == null && !mClosed) {
                wait(millis);
            }
        }

        /**
         * Closes the readers the backend has moved on from, once a frame has come from the
         * current one. The backend may have moved on since this frame's reader was picked, and
         * closing that reader now would close the frame before it is analyzed.
         */
        @RequiresApi(19)
        @AnyThread
        synchronized void closeRetiredOnFrameFrom(@NonNull ImageReader reader) {
            if (mCurrent != null && mCurrent.reader == reader) {
                closeRetired();
            }
        }

        /** Says whether the pump is analyzing a frame, so the readers are kept emptied or not. */
        @WorkerThread
        synchronized void setAnalyzing(boolean analyzing) {
            mAnalyzing = analyzing;
            notifyAll();
        }

        /** The frame kept for the pump while it was busy, now the pump's, or null. */
        @RequiresApi(19)
        @WorkerThread
        @Nullable
        synchronized Kept takeKept() {
            Kept kept = mKept;
            mKept = null;
            return kept;
        }

        /**
         * Until the stream ends: while the pump analyzes a frame, takes every frame the camera
         * writes as it lands, keeping only the newest for the pump and letting the rest go.
         */
        @RequiresApi(19)
        @WorkerThread
        synchronized void keepNewestWhileAnalyzing() {
            try {
                while (!mClosed) {
                    if (!mAnalyzing) {
                        wait();
                        continue;
                    }
                    keepNewest();
                    wait(IDLE_POLL_MILLIS);
                }
            } catch (InterruptedException ended) {
                Thread.currentThread().interrupt();
            }
        }

        /** Takes in what the camera has written since, keeping only the newest frame. */
        @RequiresApi(19)
        private void keepNewest() {
            Configured current = mCurrent;
            if (current != null) {
                while (true) {
                    Image next;
                    try {
                        next = current.reader.acquireNextImage();
                    } catch (IllegalStateException full) {
                        break;
                    }
                    if (next == null) {
                        break;
                    }
                    dropKept();
                    mKept = new Kept(next, current);
                }
            }
            for (ImageReader reader : mRetired) {
                closeLatest(reader);
            }
        }

        /** Lets go of the frame kept for the pump, if there is one. */
        private void dropKept() {
            if (mKept != null && Build.VERSION.SDK_INT >= 19) {
                mKept.image.close();
                mKept = null;
            }
        }

        /** Lets go, unread, of the newest frame in each reader and of a frame handed over. */
        @WorkerThread
        void drain() {
            Offered offered;
            synchronized (this) {
                offered = mOffered;
                mOffered = null;
                dropKept();
                if (Build.VERSION.SDK_INT >= 19) {
                    if (mCurrent != null) {
                        closeLatest(mCurrent.reader);
                    }
                    for (ImageReader reader : mRetired) {
                        closeLatest(reader);
                    }
                }
            }
            if (offered != null) {
                offered.release.run();
            }
        }

        /** Closes the newest frame waiting in a reader, and with it every older one. */
        @RequiresApi(19)
        private static void closeLatest(@NonNull ImageReader reader) {
            Image image;
            try {
                image = reader.acquireLatestImage();
            } catch (IllegalStateException closed) {
                return;
            }
            if (image != null) {
                image.close();
            }
        }

        /** Closes the readers the backend has moved on from. */
        @AnyThread
        synchronized void closeRetired() {
            if (Build.VERSION.SDK_INT < 19) {
                // No reader is made below API 19.
                return;
            }
            if (mKept != null && mRetired.contains(mKept.from.reader)) {
                // Closed with its reader otherwise, and handed to the pump closed.
                dropKept();
            }
            for (ImageReader reader : mRetired) {
                reader.close();
            }
            mRetired.clear();
        }

        /**
         * Closes every reader and releases a frame still waiting, once the backend has been told
         * the surface is going.
         */
        @AnyThread
        void closeAll() {
            Offered waiting;
            synchronized (this) {
                mClosed = true;
                notifyAll();
                dropKept();
                closeRetired();
                if (mCurrent != null && Build.VERSION.SDK_INT >= 19) {
                    mCurrent.reader.close();
                    mCurrent = null;
                }
                waiting = mOffered;
                mOffered = null;
            }
            if (waiting != null) {
                waiting.release.run();
            }
        }
    }

    /** A frame taken from a reader while the pump was busy, with what its reader said of it. */
    @RequiresApi(19)
    private static final class Kept {
        /** The frame, which is closed once analyzed or replaced by a newer one. */
        final Image image;
        /** The reader it came from, and what the backend said about its frames. */
        final Configured from;

        Kept(@NonNull Image image, @NonNull Configured from) {
            this.image = image;
            this.from = from;
        }
    }

    /**
     * A frame the backend read itself and handed over, with what it said about it: an
     * {@link Image}, or where the backend has none, its planes.
     */
    private static final class Offered {
        /** The camera's image, which stays the backend's to release, or null for planes. */
        @Nullable
        final Object image;
        /** The frame's planes where it has no image, or null. */
        @Nullable
        final Plane[] planes;
        /** The frame's width, for planes. */
        final int width;
        /** The frame's height, for planes. */
        final int height;
        /** The frame's {@link ImageFormat}, for planes. */
        final int format;
        /** When the frame was taken, in nanoseconds, for planes. */
        final long timestampNanos;
        /** The clockwise turn, in degrees, that makes the frame upright. */
        final int orientation;
        /** Whether the frame comes from a user-facing lens. */
        final boolean flipped;
        /** Gives the frame back to the camera. */
        final Runnable release;

        @RequiresApi(19)
        Offered(@NonNull Image image, int orientation, boolean flipped,
                @NonNull Runnable release) {
            this.image = image;
            this.planes = null;
            this.width = image.getWidth();
            this.height = image.getHeight();
            this.format = image.getFormat();
            this.timestampNanos = image.getTimestamp();
            this.orientation = orientation;
            this.flipped = flipped;
            this.release = release;
        }

        Offered(int width, int height, int format, long timestampNanos, @NonNull Plane[] planes,
                int orientation, boolean flipped, @NonNull Runnable release) {
            this.image = null;
            this.planes = planes;
            this.width = width;
            this.height = height;
            this.format = format;
            this.timestampNanos = timestampNanos;
            this.orientation = orientation;
            this.flipped = flipped;
            this.release = release;
        }
    }

    /** A reader and what the backend said about the frames it writes into it. */
    @RequiresApi(19)
    private static final class Configured {
        /** Where the frames land. */
        final ImageReader reader;

        /** Their size, and the rotation and lens to report with them. */
        final Configuration configuration;

        Configured(@NonNull ImageReader reader, @NonNull Configuration configuration) {
            this.reader = reader;
            this.configuration = configuration;
        }
    }

    /** What the backend reported about the frames it is going to produce. */
    private static final class Configuration {
        /** The frame's width, as the camera writes it. */
        final int width;
        /** The frame's height, as the camera writes it. */
        final int height;
        /** The clockwise turn, in degrees, that makes a frame upright. */
        final int orientation;
        /** Whether the frames come from a user-facing lens. */
        final boolean flipped;

        Configuration(int width, int height, int orientation, boolean flipped) {
            this.width = width;
            this.height = height;
            this.orientation = orientation;
            this.flipped = flipped;
        }
    }
}
