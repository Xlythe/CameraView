package com.xlythe.view.camera.x;

import android.graphics.ImageFormat;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.ImageWriter;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.AnyThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.gl.FrameRenderThread;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Feeds a frame stream with camera frames copied through GL, for frames asked for during a
 * recording that CameraX can't bind an analysis beside.
 *
 * <p>An analysis is a camera output of its own, and most cameras hold one beside a preview, a
 * recording and a still only by CameraX sharing a stream between the preview and the recording,
 * which it can't start under a recording already running. A render thread of ours that gets a
 * stream the camera already has copies its frames instead, as the camera wrote them, at the size
 * the stream reads them at: see {@link #newCopy}. OpenGL can't write a buffer that is read as
 * YUV, so a copy is RGBA, turned into YUV 4:2:0 here and written into the stream's surface
 * through an ImageWriter, so the stream reads Images, as it does from a camera. Below API 23,
 * which has no ImageWriter, the stream is handed each frame's planes.</p>
 *
 * <p>A feed lasts as long as its stream is fed. Each bind under the recording copies from its
 * own render thread through a copy of its own, labelled for the lens it binds.</p>
 */
final class GlFrameFeed {
    private static final String TAG = "GlFrameFeed";

    /** The copies a reader holds: one being turned into YUV, and the newest after it. */
    private static final int COPIES_HELD = 2;

    /** The images a writer into the stream's surface holds. */
    private static final int IMAGES_WRITTEN = 2;

    /** Writes images into a stream's surface: an ImageWriter, or a test's stand-in. */
    @VisibleForTesting
    interface Writer {
        /** An image to fill, the size of the surface. */
        @NonNull
        Image dequeueInputImage();

        /** Hands a filled image to the surface's reader. */
        void queueInputImage(@NonNull Image image);

        /** Lets go of the surface. */
        void close();
    }

    /** Makes {@link Writer}s. */
    @VisibleForTesting
    interface Writers {
        /** A writer into this surface. */
        @NonNull
        Writer writerFor(@NonNull Surface surface);
    }

    /** What makes writers where a test has said, or null for ImageWriters. */
    @VisibleForTesting
    @Nullable
    static volatile Writers sWriters;

    /** The stream fed. */
    @NonNull
    private final FrameStream.FrameSurfaceProvider mStream;

    /** The largest area a frame is written at, where the stream sets no size of its own. */
    private final long mMaxArea;

    /** The thread copies are read, turned into YUV and written on. */
    @NonNull
    private final HandlerThread mThread;

    /** Runs work on {@link #mThread}. */
    @NonNull
    private final Handler mHandler;

    /** Guards {@link #mClosed}. */
    private final Object mLock = new Object();

    /** Whether the feed is closed, after which a copy is neither drawn nor written. */
    @GuardedBy("mLock")
    private boolean mClosed;

    /** The writer into the stream's surface, or null before the first frame. Feed thread only. */
    @Nullable
    private Writer mWriter;

    /** The surface {@link #mWriter} writes into. Feed thread only. */
    @Nullable
    private Surface mSurface;

    /** The size the stream's surface was last asked for at. Feed thread only. */
    @Nullable
    private Size mWrittenSize;

    /** The sensor rotation the stream's surface was last asked for with. Feed thread only. */
    private int mWrittenOrientation;

    /** Whether the stream's surface was last asked for mirrored. Feed thread only. */
    private boolean mWrittenFlipped;

    /**
     * @param maxArea the largest area a frame is written at where the stream sets no size, which
     *     is the preview's, as a stream bound as an analysis is given
     */
    @AnyThread
    GlFrameFeed(@NonNull FrameStream.FrameSurfaceProvider stream, long maxArea) {
        mStream = stream;
        mMaxArea = maxArea;
        mThread = new HandlerThread("CameraView-GlFrames");
        mThread.start();
        mHandler = new Handler(mThread.getLooper());
    }

    /** The stream fed. */
    @AnyThread
    @NonNull
    FrameStream.FrameSurfaceProvider stream() {
        return mStream;
    }

    /**
     * A copy for a render thread to draw frames into, labelled for the lens they come from, as a
     * stream's frames are: with its sensor's rotation, and mirrored for a lens facing the user.
     */
    @AnyThread
    @NonNull
    Copy newCopy(int orientation, boolean flipped) {
        return new Copy(orientation, flipped);
    }

    /**
     * Stops feeding the stream. {@code released} runs, on any thread, once nothing more is
     * written into its surface, which is when the stream may close it.
     */
    @AnyThread
    void close(@NonNull Runnable released) {
        synchronized (mLock) {
            mClosed = true;
        }
        if (!mHandler.post(() -> {
            Writer writer = mWriter;
            mWriter = null;
            mSurface = null;
            if (writer != null) {
                writer.close();
            }
            mThread.quitSafely();
            released.run();
        })) {
            released.run();
        }
    }

    /** Whether the feed is closed. */
    @AnyThread
    private boolean isClosed() {
        synchronized (mLock) {
            return mClosed;
        }
    }

    /** Closes a reader on the feed's thread, after any copy it is turning into YUV. */
    @AnyThread
    private void retire(@Nullable ImageReader reader) {
        if (reader != null && !mHandler.post(reader::close)) {
            reader.close();
        }
    }

    /**
     * Frames drawn by one render thread, labelled for the lens they come from. The render thread
     * asks for the reader it draws into; the copies drawn are read and written on the feed's
     * thread.
     */
    final class Copy implements FrameRenderThread.FrameCopy {
        /** The sensor rotation of the lens the frames come from, in degrees. */
        private final int mOrientation;
        /** Whether that lens is shown mirrored. */
        private final boolean mFlipped;
        /** The reader frames are drawn into now, or null. */
        private final AtomicReference<ImageReader> mReader = new AtomicReference<>();

        private Copy(int orientation, boolean flipped) {
            mOrientation = orientation;
            mFlipped = flipped;
        }

        @WorkerThread
        @Nullable
        @Override
        public Target onFrameSize(@NonNull Size frameSize) {
            if (isClosed()) {
                return null;
            }
            Size size = fitted(frameSize, mStream.getMaxSize(), mMaxArea);
            ImageReader reader = ImageReader.newInstance(
                    size.getWidth(), size.getHeight(), PixelFormat.RGBA_8888, COPIES_HELD);
            reader.setOnImageAvailableListener(this::onCopied, mHandler);
            retire(mReader.getAndSet(reader));
            return new Target(reader.getSurface(), size);
        }

        @AnyThread
        @Override
        public void onCopyEnded() {
            retire(mReader.getAndSet(null));
        }

        /** Takes the newest copy drawn and writes it into the stream. */
        @WorkerThread
        private void onCopied(@NonNull ImageReader reader) {
            Image copy;
            try {
                copy = reader.acquireLatestImage();
            } catch (IllegalStateException closed) {
                return;
            }
            if (copy == null) {
                return;
            }
            try {
                if (!isClosed()) {
                    feed(copy, mOrientation, mFlipped);
                }
            } catch (RuntimeException error) {
                // The stream let go of its reader, as it does as it ends.
                Log.w(TAG, "Unable to hand a copied frame to frame analysis", error);
            } finally {
                copy.close();
            }
        }
    }

    /** Turns an RGBA copy into YUV and hands it to the stream. */
    @VisibleForTesting
    @WorkerThread
    void feed(@NonNull Image copy, int orientation, boolean flipped) {
        int width = copy.getWidth();
        int height = copy.getHeight();
        Image.Plane rgba = copy.getPlanes()[0];
        if (Build.VERSION.SDK_INT < 23) {
            offer(rgba, width, height, copy.getTimestamp(), orientation, flipped);
            return;
        }
        Writer writer = writerFor(width, height, orientation, flipped);
        if (writer == null) {
            return;
        }
        Image image = writer.dequeueInputImage();
        if (image.getWidth() != width || image.getHeight() != height) {
            // The stream's reader was made again at another size; the next frame asks again.
            image.close();
            mWrittenSize = null;
            return;
        }
        try {
            Image.Plane[] planes = image.getPlanes();
            toYuv(rgba.getBuffer(), rgba.getRowStride(), width, height, planeOf(planes[0]),
                    planeOf(planes[1]), planeOf(planes[2]));
            image.setTimestamp(copy.getTimestamp());
        } catch (RuntimeException error) {
            image.close();
            throw error;
        }
        writer.queueInputImage(image);
    }

    /**
     * The writer into the stream's surface for frames of this size and lens, asking the stream
     * for its surface again where either has changed: the same surface for the same size, whose
     * frames then report the new lens, and a new one otherwise.
     */
    @RequiresApi(23)
    @WorkerThread
    @Nullable
    private Writer writerFor(int width, int height, int orientation, boolean flipped) {
        Size size = new Size(width, height);
        if (mWriter != null && size.equals(mWrittenSize) && orientation == mWrittenOrientation
                && flipped == mWrittenFlipped) {
            return mWriter;
        }
        Surface surface = mStream.getSurface(width, height, orientation, flipped);
        if (surface != mSurface || mWriter == null) {
            Writer previous = mWriter;
            mWriter = null;
            if (previous != null) {
                previous.close();
            }
            Writers writers = sWriters;
            mWriter = surface == null ? null
                    : (writers != null ? writers : ImageWriters.INSTANCE).writerFor(surface);
            mSurface = surface;
        }
        mWrittenSize = size;
        mWrittenOrientation = orientation;
        mWrittenFlipped = flipped;
        return mWriter;
    }

    /** Hands a copy over as its planes, where there's no writer to put it into the surface. */
    @WorkerThread
    private void offer(@NonNull Image.Plane rgba, int width, int height, long timestampNanos,
            int orientation, boolean flipped) {
        int chromaWidth = (width + 1) / 2;
        int chromaHeight = (height + 1) / 2;
        ByteBuffer luma = ByteBuffer.allocate(width * height);
        ByteBuffer u = ByteBuffer.allocate(chromaWidth * chromaHeight);
        ByteBuffer v = ByteBuffer.allocate(chromaWidth * chromaHeight);
        toYuv(rgba.getBuffer(), rgba.getRowStride(), width, height,
                new FrameStream.Plane(luma, width, 1), new FrameStream.Plane(u, chromaWidth, 1),
                new FrameStream.Plane(v, chromaWidth, 1));
        // The stream's own bytes, which nothing else writes, so there is nothing to give back.
        mStream.offerPlanes(width, height, ImageFormat.YUV_420_888, timestampNanos,
                new FrameStream.Plane[] {
                        new FrameStream.Plane(luma.asReadOnlyBuffer(), width, 1),
                        new FrameStream.Plane(u.asReadOnlyBuffer(), chromaWidth, 1),
                        new FrameStream.Plane(v.asReadOnlyBuffer(), chromaWidth, 1)},
                orientation, flipped, () -> {});
    }

    /**
     * The size a frame of {@code frameSize} is written at: the largest of its shape within
     * {@code maxSize}, or within {@code maxArea} where there's none, in even numbers, as 4:2:0
     * halves them.
     */
    @VisibleForTesting
    @NonNull
    static Size fitted(@NonNull Size frameSize, @Nullable Size maxSize, long maxArea) {
        int width = frameSize.getWidth();
        int height = frameSize.getHeight();
        double scale = 1;
        if (maxSize != null) {
            scale = Math.min(scale, Math.min((double) maxSize.getWidth() / width,
                    (double) maxSize.getHeight() / height));
        } else if ((long) width * height > maxArea) {
            scale = Math.sqrt((double) maxArea / ((long) width * height));
        }
        return new Size(Math.max(2, (int) (width * scale) & ~1),
                Math.max(2, (int) (height * scale) & ~1));
    }

    /**
     * Turns an RGBA picture into YUV 4:2:0, in the full-range BT.601 a camera's JPEG-ready frames
     * use, writing into planes of any strides. Each chroma sample is the mean of the four pixels
     * it covers.
     *
     * <p>Rows go in whole wherever a plane's samples sit side by side, as a luma plane's do; a
     * plane whose samples are interleaved with another's is written a sample at a time, so the
     * other's are left as they are.</p>
     *
     * @param rgba red, green, blue and alpha bytes, a pixel's after another's, rows
     *     {@code rgbaRowStride} bytes apart
     */
    @VisibleForTesting
    static void toYuv(@NonNull ByteBuffer rgba, int rgbaRowStride, int width, int height,
            @NonNull FrameStream.Plane lumaPlane, @NonNull FrameStream.Plane uPlane,
            @NonNull FrameStream.Plane vPlane) {
        ByteBuffer source = rgba.duplicate();
        ByteBuffer luma = lumaPlane.getBuffer().duplicate();
        ByteBuffer u = uPlane.getBuffer().duplicate();
        ByteBuffer v = vPlane.getBuffer().duplicate();
        int chromaWidth = (width + 1) / 2;
        byte[] top = new byte[width * 4];
        byte[] bottom = new byte[width * 4];
        byte[] lumaRow = new byte[width];
        byte[] uRow = new byte[chromaWidth];
        byte[] vRow = new byte[chromaWidth];
        for (int y = 0; y < height; y += 2) {
            source.position(y * rgbaRowStride);
            source.get(top);
            boolean pair = y + 1 < height;
            if (pair) {
                source.position((y + 1) * rgbaRowStride);
                source.get(bottom);
            }
            byte[] below = pair ? bottom : top;
            toLuma(top, lumaRow);
            putRow(luma, y * lumaPlane.getRowStride(), lumaPlane.getPixelStride(), lumaRow);
            if (pair) {
                toLuma(bottom, lumaRow);
                putRow(luma, (y + 1) * lumaPlane.getRowStride(), lumaPlane.getPixelStride(),
                        lumaRow);
            }
            for (int x = 0; x < chromaWidth; x++) {
                int left = 8 * x;
                int right = Math.min(left + 4, (width - 1) * 4);
                int red = (top[left] & 0xFF) + (top[right] & 0xFF) + (below[left] & 0xFF)
                        + (below[right] & 0xFF);
                int green = (top[left + 1] & 0xFF) + (top[right + 1] & 0xFF)
                        + (below[left + 1] & 0xFF) + (below[right + 1] & 0xFF);
                int blue = (top[left + 2] & 0xFF) + (top[right + 2] & 0xFF)
                        + (below[left + 2] & 0xFF) + (below[right + 2] & 0xFF);
                uRow[x] = clamped(((-43 * red - 85 * green + 128 * blue + 512) >> 10) + 128);
                vRow[x] = clamped(((128 * red - 107 * green - 21 * blue + 512) >> 10) + 128);
            }
            int chromaRow = y / 2;
            putRow(u, chromaRow * uPlane.getRowStride(), uPlane.getPixelStride(), uRow);
            putRow(v, chromaRow * vPlane.getRowStride(), vPlane.getPixelStride(), vRow);
        }
    }

    /** The luma of each pixel of an RGBA row. */
    private static void toLuma(@NonNull byte[] rgbaRow, @NonNull byte[] into) {
        for (int x = 0; x < into.length; x++) {
            int pixel = 4 * x;
            into[x] = (byte) ((77 * (rgbaRow[pixel] & 0xFF) + 150 * (rgbaRow[pixel + 1] & 0xFF)
                    + 29 * (rgbaRow[pixel + 2] & 0xFF) + 128) >> 8);
        }
    }

    /** Writes a row of samples into a plane, {@code pixelStride} bytes apart. */
    private static void putRow(@NonNull ByteBuffer plane, int offset, int pixelStride,
            @NonNull byte[] row) {
        if (pixelStride == 1) {
            plane.position(offset);
            plane.put(row);
            return;
        }
        for (int i = 0; i < row.length; i++) {
            plane.put(offset + i * pixelStride, row[i]);
        }
    }

    /** A sample held to a byte's range. */
    private static byte clamped(int sample) {
        return (byte) Math.max(0, Math.min(255, sample));
    }

    /** An image's plane, as a frame stream's. */
    @NonNull
    private static FrameStream.Plane planeOf(@NonNull Image.Plane plane) {
        return new FrameStream.Plane(
                plane.getBuffer(), plane.getRowStride(), plane.getPixelStride());
    }

    /** Writes through ImageWriters, the framework's own. */
    @RequiresApi(23)
    private static final class ImageWriters implements Writers {
        /** The one instance, which holds nothing. */
        static final ImageWriters INSTANCE = new ImageWriters();

        @NonNull
        @Override
        public Writer writerFor(@NonNull Surface surface) {
            ImageWriter writer = ImageWriter.newInstance(surface, IMAGES_WRITTEN);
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
}
