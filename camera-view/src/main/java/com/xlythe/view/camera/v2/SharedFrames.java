package com.xlythe.view.camera.v2;

import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.AnyThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.stream.VideoRecorder;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Frame streams attached at once, fed from the one stream a session has room for.
 *
 * <p>A session carries one stream beside its preview and still. Text recognition, frame analysis
 * and face tracking each read frames through a {@link FrameStream} of their own, so a second one
 * attached would take the first's place, and the first would never be asked for a surface again.
 * This takes the stream's place instead: the camera fills one reader, and each frame is handed to
 * every stream, which takes frames handed over as it takes those written into its own reader. A
 * frame goes back to the camera once every stream has let go of it.</p>
 *
 * <p>The frames fit every stream's cap, since each is promised frames no larger than its own, so
 * a stream that asks for none reads frames as small as the smallest cap. The streams share one
 * pixel format.</p>
 */
@RequiresApi(21)
final class SharedFrames implements FrameStream.FrameSurfaceProvider {
    /**
     * The most frames the streams hold at once, past which newer ones wait in the reader: with
     * two streams, one being read by each and one waiting for both.
     */
    @VisibleForTesting
    static final int MAX_HELD = 3;

    /**
     * Buffers kept free beside those the streams hold: one the camera writes into, and one that
     * taking the newest frame takes in for a moment as it lets the older ones go.
     */
    private static final int FREE_BUFFERS = 2;

    /** The pixel format every stream reads. */
    private final int mImageFormat;

    /** The streams the frames are handed to. */
    private final List<FrameStream.FrameSurfaceProvider> mStreams = new CopyOnWriteArrayList<>();

    /** Where frames are taken from the readers, and handed out. */
    private final HandlerThread mThread;

    /** Posts to {@link #mThread}. */
    private final Handler mHandler;

    /** The reader the camera was given last, or null before the first. */
    @GuardedBy("this")
    @Nullable
    private Reader mCurrent;

    /** Readers given out before {@link #mCurrent}, closed once the camera writes there no more. */
    @GuardedBy("this")
    private final List<Reader> mRetired = new ArrayList<>();

    /** Whether every stream has gone, after which no surface is given out. */
    @GuardedBy("this")
    private boolean mClosed;

    /** Shares the frames of streams reading this format, starting with these two. */
    @MainThread
    SharedFrames(@NonNull FrameStream.FrameSurfaceProvider first,
            @NonNull FrameStream.FrameSurfaceProvider second) {
        mImageFormat = first.getImageFormat();
        mStreams.add(first);
        mStreams.add(second);
        mThread = new HandlerThread("CameraView-SharedFrames");
        mThread.start();
        mHandler = new Handler(mThread.getLooper());
    }

    /** Whether a stream reads the frames these are. */
    @AnyThread
    boolean canShareWith(@NonNull FrameStream.FrameSurfaceProvider stream) {
        return stream.getImageFormat() == mImageFormat;
    }

    /** Hands frames to one more stream, from the next frame on. */
    @MainThread
    void add(@NonNull FrameStream.FrameSurfaceProvider stream) {
        if (!mStreams.contains(stream)) {
            mStreams.add(stream);
        }
    }

    /**
     * Stops handing frames to a stream. The frames it holds stay out until it lets them go.
     *
     * @return whether it was one of these streams
     */
    @MainThread
    boolean remove(@NonNull VideoRecorder.SurfaceProvider stream) {
        return mStreams.remove(stream);
    }

    /** Whether no stream is left. */
    @AnyThread
    boolean isEmpty() {
        return mStreams.isEmpty();
    }

    /**
     * The largest frame within every stream's cap, or null when none sets one: each side as
     * short as the shortest any cap allows.
     */
    @Nullable
    @Override
    public Size getMaxSize() {
        int width = Integer.MAX_VALUE;
        int height = Integer.MAX_VALUE;
        for (FrameStream.FrameSurfaceProvider stream : mStreams) {
            Size cap = stream.getMaxSize();
            if (cap != null) {
                width = Math.min(width, cap.getWidth());
                height = Math.min(height, cap.getHeight());
            }
        }
        return width == Integer.MAX_VALUE ? null : new Size(width, height);
    }

    @Override
    public int getImageFormat() {
        return mImageFormat;
    }

    /**
     * The surface for frames of this shape: the current reader's when the size is unchanged,
     * whose frames then report the new rotation and lens, and a new reader's otherwise.
     */
    @AnyThread
    @NonNull
    @Override
    public synchronized Surface getSurface(int width, int height, int orientation,
            boolean flipped) {
        if (mClosed) {
            throw new IllegalStateException("Every stream sharing these frames has gone");
        }
        Reader current = mCurrent;
        if (current != null && current.width == width && current.height == height) {
            current.orientation = orientation;
            current.flipped = flipped;
            return current.reader.getSurface();
        }
        Reader reader = new Reader(width, height, orientation, flipped);
        if (current != null) {
            mRetired.add(current);
        }
        mCurrent = reader;
        return reader.reader.getSurface();
    }

    /**
     * Hands a frame a backend read itself to every stream, and gives it back once all have let it
     * go.
     */
    @AnyThread
    @Override
    public void offerFrame(@NonNull Image image, int orientation, boolean flipped,
            @NonNull Runnable release) {
        List<FrameStream.FrameSurfaceProvider> streams = new ArrayList<>(mStreams);
        if (streams.isEmpty()) {
            release.run();
            return;
        }
        AtomicInteger holders = new AtomicInteger(streams.size());
        Runnable releaseOnce = () -> {
            if (holders.decrementAndGet() == 0) {
                release.run();
            }
        };
        for (FrameStream.FrameSurfaceProvider stream : streams) {
            stream.offerFrame(image, orientation, flipped, releaseOnce);
        }
    }

    /**
     * Gives no more surfaces out, and closes each reader once the frames taken from it are let
     * go. Called once the camera no longer fills them.
     */
    @MainThread
    void close() {
        synchronized (this) {
            if (mClosed) {
                return;
            }
            mClosed = true;
            if (mCurrent != null) {
                mRetired.add(mCurrent);
                mCurrent = null;
            }
            closeRetired();
        }
        mThread.quitSafely();
    }

    /**
     * Takes the newest frame from a reader and hands it to every stream, unless the streams hold
     * as many as they may, in which case it waits there until one is let go. A reader the camera
     * has moved on from is emptied instead.
     */
    @WorkerThread
    private void take(@NonNull Reader from) {
        Image image;
        int orientation;
        boolean flipped;
        synchronized (this) {
            if (from.closed) {
                return;
            }
            if (from != mCurrent || from.closing) {
                // Written by a session being replaced, which needs the buffers to finish.
                closeLatest(from.reader);
                return;
            }
            if (from.held >= MAX_HELD) {
                return;
            }
            try {
                image = from.reader.acquireLatestImage();
            } catch (IllegalStateException full) {
                return;
            }
            if (image == null) {
                return;
            }
            from.held++;
            // A frame in the newest reader means the camera writes there now.
            closeRetired();
            orientation = from.orientation;
            flipped = from.flipped;
        }
        List<FrameStream.FrameSurfaceProvider> streams = new ArrayList<>(mStreams);
        Frame frame = new Frame(image, from, Math.max(1, streams.size()));
        if (streams.isEmpty()) {
            frame.release();
            return;
        }
        for (FrameStream.FrameSurfaceProvider stream : streams) {
            stream.offerFrame(image, orientation, flipped, frame::release);
        }
    }

    /**
     * Closes the readers given out before the current one, each once the streams hold no frame
     * from it, since closing a reader takes back the frames it gave out.
     */
    @GuardedBy("this")
    private void closeRetired() {
        for (int i = mRetired.size() - 1; i >= 0; i--) {
            Reader reader = mRetired.get(i);
            reader.closing = true;
            if (reader.held == 0) {
                reader.close();
                mRetired.remove(i);
            }
        }
    }

    /** A frame was let go by every stream it was handed to. */
    @AnyThread
    private void onReleased(@NonNull Reader from) {
        synchronized (this) {
            from.held--;
            if (from.closing && from.held == 0 && !from.closed) {
                from.close();
                mRetired.remove(from);
            }
            if (from.closing) {
                // Written no more, so nothing waits there.
                return;
            }
        }
        // A frame may have waited in the reader while the streams held all they may.
        mHandler.post(() -> take(from));
    }

    /** Closes the newest frame waiting in a reader, and with it every older one. */
    private static void closeLatest(@NonNull ImageReader reader) {
        Image image;
        try {
            image = reader.acquireLatestImage();
        } catch (IllegalStateException closedOrFull) {
            return;
        }
        if (image != null) {
            image.close();
        }
    }

    /** A frame handed to the streams, given back once each has let it go. */
    private final class Frame {
        /** The camera's frame. */
        private final Image mImage;
        /** The reader it came from. */
        private final Reader mFrom;
        /** How many streams hold it still. */
        private final AtomicInteger mHolders;

        Frame(@NonNull Image image, @NonNull Reader from, int holders) {
            mImage = image;
            mFrom = from;
            mHolders = new AtomicInteger(holders);
        }

        /** One stream lets the frame go; the last gives it back to the camera. */
        @AnyThread
        void release() {
            if (mHolders.decrementAndGet() == 0) {
                mImage.close();
                onReleased(mFrom);
            }
        }
    }

    /** A reader the camera was given, and what to say about the frames it writes there. */
    private final class Reader implements ImageReader.OnImageAvailableListener {
        /** Where the camera writes. */
        final ImageReader reader;
        /** The frames' width, as the camera writes them. */
        final int width;
        /** Their height. */
        final int height;
        /** The clockwise turn, in degrees, that makes a frame upright. */
        volatile int orientation;
        /** Whether the frames come from a user-facing lens. */
        volatile boolean flipped;
        /** How many frames taken from it the streams still hold. */
        @GuardedBy("SharedFrames.this")
        int held;
        /** Whether it is to close once the streams let go of its frames. */
        @GuardedBy("SharedFrames.this")
        boolean closing;
        /** Whether it is closed. */
        @GuardedBy("SharedFrames.this")
        boolean closed;

        Reader(int width, int height, int orientation, boolean flipped) {
            this.width = width;
            this.height = height;
            this.orientation = orientation;
            this.flipped = flipped;
            reader = ImageReader.newInstance(width, height, mImageFormat,
                    MAX_HELD + FREE_BUFFERS);
            reader.setOnImageAvailableListener(this, mHandler);
        }

        @WorkerThread
        @Override
        public void onImageAvailable(ImageReader imageReader) {
            take(this);
        }

        @GuardedBy("SharedFrames.this")
        void close() {
            closed = true;
            reader.close();
        }
    }
}
