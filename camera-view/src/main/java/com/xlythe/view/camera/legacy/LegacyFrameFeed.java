package com.xlythe.view.camera.legacy;

import android.graphics.ImageFormat;
import android.media.Image;
import android.media.ImageWriter;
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
 * callback, as NV21 bytes, and a frame stream reads YUV images from a reader's surface, so each
 * frame is written into that surface through an {@link ImageWriter}, scaled down to the stream's
 * bound where the preview is larger.
 *
 * <p>Frames are written on a thread of the feed's own, so the camera's callback only hands them
 * over. A frame that comes while the last is still being written replaces any that waits, so the
 * stream always gets the newest. Each is stamped with when the callback received it, on the
 * boot clock, as the old API gives no capture time.</p>
 */
@RequiresApi(23)
final class LegacyFrameFeed {
    private static final String TAG = "LegacyFrameFeed";

    /** How many images the writer may have out at once: one being filled, one being queued. */
    private static final int WRITER_IMAGES = 2;

    /** Puts images into a surface, which tests stand in for: Robolectric has no ImageWriter. */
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
    interface Writers {
        @NonNull
        Writer writerFor(@NonNull Surface surface);
    }

    /** The platform's writer. */
    private static final Writers IMAGE_WRITERS = surface -> {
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
    };

    /** The writers feeds make, which a test replaces and puts back. */
    @VisibleForTesting
    static Writers sWriters = IMAGE_WRITERS;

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
        /** When the callback received it, on {@link SystemClock#elapsedRealtimeNanos}'s clock. */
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

    /** The writer into the stream's surface. The thread's alone. */
    @Nullable
    private Writer mWriter;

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
     * runs once the frame is written, or dropped for a newer one.
     */
    @AnyThread
    void onPreviewFrame(@NonNull byte[] data, int width, int height, int orientation,
            boolean front, @NonNull Runnable release) {
        Preview frame = new Preview(data, width, height, orientation, front,
                SystemClock.elapsedRealtimeNanos(), release);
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
                try {
                    write(frame);
                } finally {
                    frame.release.run();
                }
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } finally {
            if (mWriter != null) {
                mWriter.close();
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
    @WorkerThread
    private void write(@NonNull Preview frame) {
        if (mProvider.getImageFormat() != ImageFormat.YUV_420_888) {
            // The old API's frames are YUV, and turning them into anything else isn't done here.
            return;
        }
        if (mStreamed == null || !mStreamed.sameStream(frame)) {
            Size size = fitted(frame.width, frame.height, mProvider.getMaxSize());
            Surface surface = mProvider.getSurface(
                    size.getWidth(), size.getHeight(), frame.orientation, frame.front);
            if (surface != mSurface) {
                if (mWriter != null) {
                    mWriter.close();
                }
                mWriter = surface == null ? null : sWriters.writerFor(surface);
                mSurface = surface;
            }
            mStreamed = frame;
        }
        Writer writer = mWriter;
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
     * The size a {@code width} by {@code height} frame is written at: its own, or the largest of
     * its shape within {@code maxSize}, in even numbers, as 4:2:0 halves them.
     */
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
     *
     * <p>Rows go in whole wherever a plane's samples sit side by side, as a luma plane's do: a
     * put per sample costs a call each, which at hundreds of thousands a frame is most of the
     * work.</p>
     */
    @VisibleForTesting
    static void fill(@NonNull byte[] nv21, int width, int height, @NonNull Image image) {
        int targetWidth = image.getWidth();
        int targetHeight = image.getHeight();
        Image.Plane[] planes = image.getPlanes();
        byte[] row = new byte[targetWidth];

        int[] columns = new int[targetWidth];
        for (int column = 0; column < targetWidth; column++) {
            columns[column] = column * width / targetWidth;
        }
        ByteBuffer luma = planes[0].getBuffer().duplicate();
        int lumaRowStride = planes[0].getRowStride();
        int lumaPixelStride = planes[0].getPixelStride();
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
                planes[1], row);
        writeChroma(nv21, chroma, width, sourceChromaHeight, chromaColumns, chromaHeight,
                planes[2], row);
    }

    /**
     * Writes one of NV21's chroma channels, which starts at {@code first} and takes every other
     * byte of rows {@code width} long, into a plane.
     */
    private static void writeChroma(byte[] nv21, int first, int width, int sourceHeight,
            int[] columns, int height, Image.Plane plane, byte[] row) {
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
