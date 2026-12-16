package com.xlythe.view.camera.legacy;

import android.graphics.ImageFormat;
import android.media.Image;
import android.media.ImageWriter;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import com.xlythe.view.camera.FrameStream;

import java.nio.ByteBuffer;

import androidx.annotation.AnyThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

/**
 * Hands a frame stream the old camera's preview frames. The camera gives its frames only to a
 * callback, as NV21 bytes. From API 23 each frame is written into the stream's surface through an
 * {@link ImageWriter}, so the stream's frames are {@link Image}s as on every other camera. Below
 * it there is no writer, and each frame is handed over as its planes. Either way it is scaled down
 * to the stream's bound where the preview is larger.
 *
 * <p>Frames are written on a thread of the feed's own, so the camera's callback only hands them
 * over. A frame that comes while the last is still being written replaces any that waits, so the
 * stream always gets the newest. Each is stamped with when the callback received it, on the
 * boot clock, as the old API gives no capture time.</p>
 */
final class LegacyFrameFeed {
    private static final String TAG = "LegacyFrameFeed";

    /** How many images the writer may have out at once: one being filled, one being queued. */
    private static final int WRITER_IMAGES = 2;

    /** Puts images into a surface, which tests stand in for: Robolectric has no ImageWriter. */
    @RequiresApi(23)
    interface Writer {
        /** An image to fill, which waits for the surface's reader to free a buffer. */
        @NonNull
        Image dequeueInputImage();

        /** Hands a filled image to the surface, which closes it. */
        void queueInputImage(@NonNull Image image);

        /** Lets go of the surface. */
        void close();
    }

    /** Makes a writer for a surface. */
    @RequiresApi(23)
    interface Writers {
        @NonNull
        Writer writerFor(@NonNull Surface surface);
    }

    /** The platform's writer, in a class of its own so nothing loads it below API 23. */
    @RequiresApi(23)
    private static final class ImageWriters implements Writers {
        /** The one instance, which holds nothing. */
        static final ImageWriters INSTANCE = new ImageWriters();

        @NonNull
        @Override
        public Writer writerFor(@NonNull Surface surface) {
            ImageWriter writer = ImageWriter.newInstance(surface, WRITER_IMAGES);
            return new Writer() {
                @NonNull
                @Override
                public Image dequeueInputImage() {
                    return writer.dequeueInputImage();
                }

                @Override
                public void queueInputImage(@NonNull Image image) {
                    writer.queueInputImage(image);
                }

                @Override
                public void close() {
                    writer.close();
                }
            };
        }
    }

    /**
     * The {@link Writers} feeds use in place of the platform's, which a test sets and puts back,
     * or null for the platform's. An Object, so this class loads below API 23.
     */
    @VisibleForTesting
    @Nullable
    static Object sWriters;

    /** One preview frame, as the camera's callback handed it over. */
    private static final class Preview {
        /** The NV21 bytes, which the camera writes nothing else into until {@link #release} runs. */
        final byte[] data;
        /** The frame's width, in the sensor's orientation. */
        final int width;
        /** The frame's height, in the sensor's orientation. */
        final int height;
        /** The clockwise turn that makes the frame upright. */
        final int orientation;
        /** Whether the camera faces the user. */
        final boolean front;
        /** When the callback received it, on the boot clock. */
        final long timestampNanos;
        /** Gives the bytes back to the camera, once they are written or the frame is dropped. */
        final Runnable release;

        Preview(byte[] data, int width, int height, int orientation, boolean front,
                long timestampNanos, Runnable release) {
            this.data = data;
            this.width = width;
            this.height = height;
            this.orientation = orientation;
            this.front = front;
            this.timestampNanos = timestampNanos;
            this.release = release;
        }

        /** Whether {@code other} is a frame of the same camera, as the surface was asked for. */
        boolean sameStream(@NonNull Preview other) {
            return width == other.width && height == other.height
                    && orientation == other.orientation && front == other.front;
        }
    }

    /** The stream the frames go to. */
    private final FrameStream.FrameSurfaceProvider mProvider;

    /** Guards what's handed between the camera's callback, {@link #close} and the thread. */
    private final Object mLock = new Object();

    /** The newest frame not yet written, if any. */
    @GuardedBy("mLock")
    @Nullable
    private Preview mPending;

    /** Whether the feed is closed. */
    @GuardedBy("mLock")
    private boolean mClosed;

    /** Whether the thread has let go of the surface, for good. */
    @GuardedBy("mLock")
    private boolean mFinished;

    /** Runs once the thread lets go of the surface, after {@link #close}. */
    @GuardedBy("mLock")
    @Nullable
    private Runnable mReleased;

    /**
     * The {@link Writer} into the stream's surface, or null. An Object, so this class loads below
     * API 23. The thread's alone.
     */
    @Nullable
    private Object mWriter;

    /** The surface {@link #mWriter} writes into. The thread's alone. */
    @Nullable
    private Surface mSurface;

    /** The frame the surface was asked for. The thread's alone. */
    @Nullable
    private Preview mStreamed;

    LegacyFrameFeed(@NonNull FrameStream.FrameSurfaceProvider provider) {
        mProvider = provider;
        Thread thread = new Thread(this::run, "CameraView-LegacyFrames");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Takes one NV21 preview frame from the camera's callback. Returns at once; {@code release}
     * runs once nothing reads the frame's bytes any more: it is written, or its planes are let go
     * of, or it is dropped for a newer one. {@code timestampNanos} is when the callback got the
     * frame, on {@link #bootNanos}'s clock, as the old API says nothing of when it was exposed.
     */
    @AnyThread
    void onPreviewFrame(@NonNull byte[] data, int width, int height, int orientation,
            boolean front, long timestampNanos, @NonNull Runnable release) {
        Preview frame = new Preview(data, width, height, orientation, front, timestampNanos,
                release);
        Preview dropped;
        synchronized (mLock) {
            if (mClosed) {
                dropped = frame;
            } else {
                dropped = mPending;
                mPending = frame;
                mLock.notifyAll();
            }
        }
        if (dropped != null) {
            dropped.release.run();
        }
    }

    /**
     * Stops feeding the stream. {@code released} runs, on any thread, once nothing more is
     * written into its surface, which is when the stream may close it.
     */
    @AnyThread
    void close(@NonNull Runnable released) {
        boolean finished;
        Preview dropped;
        synchronized (mLock) {
            mClosed = true;
            dropped = mPending;
            mPending = null;
            mReleased = released;
            finished = mFinished;
            mLock.notifyAll();
        }
        if (dropped != null) {
            dropped.release.run();
        }
        if (finished) {
            released.run();
        }
    }

    @WorkerThread
    private void run() {
        try {
            while (true) {
                Preview frame;
                synchronized (mLock) {
                    while (!mClosed && mPending == null) {
                        mLock.wait();
                    }
                    if (mClosed) {
                        return;
                    }
                    frame = mPending;
                    mPending = null;
                }
                if (mProvider.getImageFormat() != ImageFormat.YUV_420_888) {
                    // The old API's frames are YUV, and turning them into anything else isn't
                    // done here.
                    frame.release.run();
                    continue;
                }
                if (Build.VERSION.SDK_INT >= 23) {
                    try {
                        write(frame);
                    } finally {
                        frame.release.run();
                    }
                } else {
                    offer(frame);
                }
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } finally {
            if (mWriter != null && Build.VERSION.SDK_INT >= 23) {
                ((Writer) mWriter).close();
                mWriter = null;
            }
            Runnable released;
            synchronized (mLock) {
                mFinished = true;
                released = mReleased;
            }
            if (released != null) {
                released.run();
            }
        }
    }

    /** Writes one frame into the stream's surface, asking for the surface first where needed. */
    @RequiresApi(23)
    @WorkerThread
    private void write(@NonNull Preview frame) {
        if (mStreamed == null || !mStreamed.sameStream(frame)) {
            Size size = fitted(frame.width, frame.height, mProvider.getMaxSize());
            Surface surface = mProvider.getSurface(
                    size.getWidth(), size.getHeight(), frame.orientation, frame.front);
            if (surface != mSurface) {
                if (mWriter != null) {
                    ((Writer) mWriter).close();
                }
                Writers writers = sWriters != null ? (Writers) sWriters : ImageWriters.INSTANCE;
                mWriter = surface == null ? null : writers.writerFor(surface);
                mSurface = surface;
            }
            mStreamed = frame;
        }
        Writer writer = (Writer) mWriter;
        if (writer == null) {
            return;
        }
        Image image = null;
        try {
            image = writer.dequeueInputImage();
            fill(frame.data, frame.width, frame.height, image);
            image.setTimestamp(frame.timestampNanos);
            writer.queueInputImage(image);
        } catch (RuntimeException error) {
            // The stream let go of its reader, as it does as it ends.
            Log.w(TAG, "Unable to hand a preview frame to frame analysis", error);
            if (image != null) {
                image.close();
            }
        }
    }

    /**
     * Hands one frame over as its planes, where there's no writer to put it into the surface
     * with: the callback's own bytes where the frame is within the stream's bound, and a copy
     * scaled to it otherwise.
     */
    @WorkerThread
    private void offer(@NonNull Preview frame) {
        byte[] nv21 = frame.data;
        int width = frame.width;
        int height = frame.height;
        // The planes are over the camera's own bytes, which go back once the stream lets go.
        Runnable release = frame.release;
        if (Build.VERSION.SDK_INT >= 21) {
            // Below API 21 a stream can't be given a bound.
            Size size = fitted(width, height, mProvider.getMaxSize());
            if (size.getWidth() != width || size.getHeight() != height) {
                try {
                    nv21 = scaled(frame.data, width, height, size.getWidth(), size.getHeight());
                } finally {
                    // The scaled copy is the stream's own, so the camera's bytes go back now.
                    frame.release.run();
                }
                release = () -> {};
                width = size.getWidth();
                height = size.getHeight();
            }
        }
        mProvider.offerPlanes(width, height, ImageFormat.YUV_420_888, frame.timestampNanos,
                planesOf(nv21, width, height), frame.orientation, frame.front, release);
    }

    /**
     * An NV21 frame's planes, over its own bytes, read-only, as YUV_420_888 lays them out: luma,
     * then U and V, which NV21 interleaves V first.
     */
    @VisibleForTesting
    @NonNull
    static FrameStream.Plane[] planesOf(@NonNull byte[] nv21, int width, int height) {
        int luma = width * height;
        return new FrameStream.Plane[] {
                new FrameStream.Plane(
                        ByteBuffer.wrap(nv21, 0, luma).slice().asReadOnlyBuffer(), width, 1),
                new FrameStream.Plane(
                        ByteBuffer.wrap(nv21, luma + 1, nv21.length - luma - 1).slice()
                                .asReadOnlyBuffer(), width, 2),
                new FrameStream.Plane(
                        ByteBuffer.wrap(nv21, luma, nv21.length - luma).slice()
                                .asReadOnlyBuffer(), width, 2)};
    }

    /** An NV21 frame scaled to {@code targetWidth} by {@code targetHeight}, as a new NV21 frame. */
    @VisibleForTesting
    @NonNull
    static byte[] scaled(@NonNull byte[] nv21, int width, int height, int targetWidth,
            int targetHeight) {
        int luma = targetWidth * targetHeight;
        byte[] target = new byte[luma + 2 * ((targetWidth + 1) / 2) * ((targetHeight + 1) / 2)];
        fill(nv21, width, height, targetWidth, targetHeight,
                new FrameStream.Plane(ByteBuffer.wrap(target, 0, luma).slice(), targetWidth, 1),
                new FrameStream.Plane(ByteBuffer.wrap(target, luma + 1, target.length - luma - 1)
                        .slice(), targetWidth, 2),
                new FrameStream.Plane(ByteBuffer.wrap(target, luma, target.length - luma)
                        .slice(), targetWidth, 2));
        return target;
    }

    /** The boot clock, in nanoseconds, which {@link SystemClock} gives in them from API 17. */
    static long bootNanos() {
        return Build.VERSION.SDK_INT >= 17 ? SystemClock.elapsedRealtimeNanos()
                : SystemClock.elapsedRealtime() * 1_000_000L;
    }

    /**
     * The size a {@code width} by {@code height} frame is written at: its own, or the largest of
     * its shape within {@code maxSize}, in even numbers, as 4:2:0 halves them.
     */
    @RequiresApi(21)
    @VisibleForTesting
    @NonNull
    static Size fitted(int width, int height, @Nullable Size maxSize) {
        if (maxSize == null || (width <= maxSize.getWidth() && height <= maxSize.getHeight())) {
            return new Size(width, height);
        }
        double scale = Math.min((double) maxSize.getWidth() / width,
                (double) maxSize.getHeight() / height);
        return new Size(Math.max(2, (int) (width * scale) & ~1),
                Math.max(2, (int) (height * scale) & ~1));
    }

    /**
     * Writes a {@code width} by {@code height} NV21 frame into {@code image}'s three planes,
     * whatever their strides, scaled to the image's size by taking the nearest pixel.
     */
    @RequiresApi(19)
    @VisibleForTesting
    static void fill(@NonNull byte[] nv21, int width, int height, @NonNull Image image) {
        Image.Plane[] planes = image.getPlanes();
        fill(nv21, width, height, image.getWidth(), image.getHeight(), planeOf(planes[0]),
                planeOf(planes[1]), planeOf(planes[2]));
    }

    /** An image's plane, as a frame stream's. */
    @RequiresApi(19)
    @NonNull
    private static FrameStream.Plane planeOf(@NonNull Image.Plane plane) {
        return new FrameStream.Plane(
                plane.getBuffer(), plane.getRowStride(), plane.getPixelStride());
    }

    /**
     * Writes a {@code width} by {@code height} NV21 frame into a {@code targetWidth} by
     * {@code targetHeight} frame's planes, whatever their strides, taking the nearest pixel.
     *
     * <p>Rows go in whole wherever a plane's samples sit side by side, as a luma plane's do: a
     * put per sample costs a call each, which at hundreds of thousands a frame is most of the
     * work.</p>
     */
    private static void fill(@NonNull byte[] nv21, int width, int height, int targetWidth,
            int targetHeight, @NonNull FrameStream.Plane lumaPlane,
            @NonNull FrameStream.Plane uPlane, @NonNull FrameStream.Plane vPlane) {
        byte[] row = new byte[targetWidth];

        int[] columns = new int[targetWidth];
        for (int column = 0; column < targetWidth; column++) {
            columns[column] = column * width / targetWidth;
        }
        ByteBuffer luma = lumaPlane.getBuffer().duplicate();
        int lumaRowStride = lumaPlane.getRowStride();
        int lumaPixelStride = lumaPlane.getPixelStride();
        for (int y = 0; y < targetHeight; y++) {
            int from = (y * height / targetHeight) * width;
            int to = y * lumaRowStride;
            if (lumaPixelStride == 1) {
                if (targetWidth == width) {
                    System.arraycopy(nv21, from, row, 0, width);
                } else {
                    for (int x = 0; x < targetWidth; x++) {
                        row[x] = nv21[from + columns[x]];
                    }
                }
                luma.position(to);
                luma.put(row, 0, targetWidth);
            } else {
                for (int x = 0; x < targetWidth; x++) {
                    luma.put(to + x * lumaPixelStride, nv21[from + columns[x]]);
                }
            }
        }

        // NV21's chroma follows its luma: rows as wide as the frame, V then U for each pair of
        // pixels.
        int chromaWidth = (targetWidth + 1) / 2;
        int chromaHeight = (targetHeight + 1) / 2;
        int sourceChromaWidth = (width + 1) / 2;
        int sourceChromaHeight = (height + 1) / 2;
        int[] chromaColumns = new int[chromaWidth];
        for (int column = 0; column < chromaWidth; column++) {
            chromaColumns[column] = 2 * (column * sourceChromaWidth / chromaWidth);
        }
        int chroma = width * height;
        writeChroma(nv21, chroma + 1, width, sourceChromaHeight, chromaColumns, chromaHeight,
                uPlane, row);
        writeChroma(nv21, chroma, width, sourceChromaHeight, chromaColumns, chromaHeight,
                vPlane, row);
    }

    /**
     * Writes one of NV21's chroma channels, which starts at {@code first} and takes every other
     * byte of rows {@code width} long, into a plane.
     */
    private static void writeChroma(@NonNull byte[] nv21, int first, int width, int sourceHeight,
            @NonNull int[] columns, int height, @NonNull FrameStream.Plane plane,
            @NonNull byte[] row) {
        ByteBuffer buffer = plane.getBuffer().duplicate();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        int samples = columns.length;
        for (int y = 0; y < height; y++) {
            int from = first + (y * sourceHeight / height) * width;
            int to = y * rowStride;
            if (pixelStride == 1) {
                for (int x = 0; x < samples; x++) {
                    row[x] = nv21[from + columns[x]];
                }
                buffer.position(to);
                buffer.put(row, 0, samples);
            } else {
                for (int x = 0; x < samples; x++) {
                    buffer.put(to + x * pixelStride, nv21[from + columns[x]]);
                }
            }
        }
    }
}
