package com.xlythe.view.camera.shadow;

import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.view.Surface;

import androidx.annotation.Nullable;

import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.annotation.Resetter;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowImageReader;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Lets a test hand an {@link ImageReader} a frame.
 *
 * <p>Robolectric shadows the reader's native buffer plumbing, but a buffer only becomes available
 * by drawing to the reader's Surface, and under test the camera that would draw it produces
 * nothing. So {@code acquireLatestImage} always returns null and the listener never fires, which
 * leaves every still-capture path unreachable: the code that decodes a frame, writes it, attaches
 * EXIF and reports success or failure is never entered.</p>
 *
 * <p>{@link #offerImage} queues a frame and dispatches the listener the way the framework would,
 * on the handler the caller registered. Readers register themselves as they are given a listener,
 * so a test can reach one that production code created for itself.</p>
 */
@Implements(ImageReader.class)
public class ShadowInjectableImageReader extends ShadowImageReader {
    private static final List<ImageReader> sReaders = new ArrayList<>();

    @RealObject private ImageReader realReader;

    /** Frames offered and not yet acquired, oldest first. Every use holds its lock. */
    private final Deque<Image> mImages = new ArrayDeque<>();
    @Nullable private ImageReader.OnImageAvailableListener mListener;
    @Nullable private Handler mHandler;
    /**
     * The thread that first registered this reader and the library call that did it, which tells
     * apart readers of the same size and format. Guarded by {@link #sReaders}.
     */
    @Nullable private String mOrigin;
    /**
     * The application of the test the reader was made in. A reader made in an earlier test whose
     * camera that test never let go of may still be handed out by that test's threads, and is
     * never taken for a later test's latest reader.
     */
    private final Object mTest = RuntimeEnvironment.getApplication();

    /** The most recently created reader that registered a listener, or null if there is none. */
    @Nullable
    public static ImageReader latestReader() {
        synchronized (sReaders) {
            return sReaders.isEmpty() ? null : sReaders.get(sReaders.size() - 1);
        }
    }

    /** The most recently registered reader of a format, or null if there is none. */
    @Nullable
    public static ImageReader latestReader(int format) {
        synchronized (sReaders) {
            for (int i = sReaders.size() - 1; i >= 0; i--) {
                if (sReaders.get(i).getImageFormat() == format) {
                    return sReaders.get(i);
                }
            }
            return null;
        }
    }

    /**
     * How many readers are open.
     *
     * <p>An ImageReader holds native buffers the garbage collector cannot reclaim, so leaking one
     * per camera session is how a camera app runs out of graphics memory. Counting them is the
     * only way a unit test can see that.</p>
     */
    public static int openReaderCount() {
        synchronized (sReaders) {
            return sReaders.size();
        }
    }

    /** Describes the open readers, for a test that has to say which one leaked. */
    public static String describeOpenReaders() {
        StringBuilder description = new StringBuilder();
        synchronized (sReaders) {
            for (ImageReader reader : sReaders) {
                ShadowInjectableImageReader shadow = Shadow.extract(reader);
                description.append(reader.getWidth()).append('x').append(reader.getHeight())
                        .append(" format=").append(reader.getImageFormat())
                        .append(" from ").append(shadow.mOrigin).append("; ");
            }
        }
        return description.toString();
    }

    /** Queues a frame on a reader and tells its listener, as the framework would. */
    public static void offerImage(ImageReader reader, Image image) {
        ShadowInjectableImageReader shadow = org.robolectric.shadow.api.Shadow.extract(reader);
        shadow.offer(image);
    }

    @Resetter
    public static void reset() {
        synchronized (sReaders) {
            sReaders.clear();
        }
    }

    @Implementation
    protected void setOnImageAvailableListener(
            ImageReader.OnImageAvailableListener listener, Handler handler) {
        mListener = listener;
        mHandler = handler;
        register();
    }

    /**
     * Registers a reader that has handed out its surface.
     *
     * <p>A reader is reachable from a test once something could be drawing to it, which is not
     * only when it has a listener: a caller that polls {@code acquireLatestImage} on a thread of
     * its own never registers one.</p>
     */
    @Implementation
    protected Surface nativeGetSurface() {
        register();
        return super.nativeGetSurface();
    }

    @Implementation
    protected void close() {
        synchronized (sReaders) {
            sReaders.remove(realReader);
        }
        super.close();
    }

    private void register() {
        if (mTest != RuntimeEnvironment.getApplication()) {
            return;
        }
        synchronized (sReaders) {
            if (mOrigin == null) {
                mOrigin = origin();
            }
            sReaders.remove(realReader);
            sReaders.add(realReader);
        }
    }

    /**
     * The current thread's name and the first two library frames below this shadow on its stack:
     * two, since the first is often a wrapper every session shares.
     */
    private static String origin() {
        StringBuilder origin = new StringBuilder(Thread.currentThread().getName());
        int frames = 0;
        for (StackTraceElement frame : new Throwable().getStackTrace()) {
            String name = frame.getClassName();
            if (name.startsWith("com.xlythe.")
                    && !name.startsWith(ShadowInjectableImageReader.class.getPackage().getName())) {
                origin.append(frames == 0 ? " at " : " < ").append(frame);
                if (++frames == 2) {
                    break;
                }
            }
        }
        return origin.toString();
    }

    /**
     * Locks the queue, since a test offers frames on its own thread while the code under test
     * acquires them on another, as a camera and a reader do. Unlocked, a frame offered between
     * taking the newest and clearing the rest was dropped without being closed.
     */
    @Implementation
    @Nullable
    protected Image acquireLatestImage() {
        synchronized (mImages) {
            // Matches the real contract: everything older than the newest frame is dropped.
            Image latest = mImages.pollLast();
            for (Image stale : mImages) {
                stale.close();
            }
            mImages.clear();
            return latest;
        }
    }

    @Implementation
    @Nullable
    protected Image acquireNextImage() {
        synchronized (mImages) {
            return mImages.pollFirst();
        }
    }

    private void offer(Image image) {
        synchronized (mImages) {
            mImages.add(image);
        }
        ImageReader.OnImageAvailableListener listener = mListener;
        if (listener == null) {
            return;
        }
        Runnable delivery = () -> listener.onImageAvailable(realReader);
        if (mHandler != null) {
            mHandler.post(delivery);
        } else {
            delivery.run();
        }
    }
}
