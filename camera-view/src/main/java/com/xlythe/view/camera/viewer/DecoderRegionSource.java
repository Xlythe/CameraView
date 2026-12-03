package com.xlythe.view.camera.viewer;

import static com.xlythe.view.camera.ICameraModule.TAG;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.ColorSpace;
import android.graphics.Rect;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.ArrayDeque;

/**
 * A picture decoded a piece at a time by the platform's region decoder, which reads JPEG, PNG and
 * WebP (and HEIF on newer releases) straight from the file without holding it in memory.
 *
 * <p>A region decoder decodes one piece at a time, so from Android 7.0 a second one is opened on
 * the same file when two threads decode at once. Each maps the file rather than reading through
 * the descriptor, so they share no position in it.</p>
 */
final class DecoderRegionSource implements RegionSource {
    /** The most decoders open on one picture, each decoding a piece on a thread of its own. */
    static final int MAX_DECODERS = 2;

    /** Guards the decoders and descriptor, which close while a worker may be decoding. */
    private final Object mLock = new Object();

    /** Decoders not decoding right now. */
    @GuardedBy("mLock")
    private final ArrayDeque<BitmapRegionDecoder> mIdle = new ArrayDeque<>();

    /** How many decoders are open, idle or decoding. */
    @GuardedBy("mLock")
    private int mOpen;

    /** How many decoders may be open at once. */
    @GuardedBy("mLock")
    private int mMaxDecoders = Build.VERSION.SDK_INT >= 24 ? MAX_DECODERS : 1;

    /** Whether the picture has been let go of. */
    @GuardedBy("mLock")
    private boolean mClosed;

    /** The file the decoders read, held open for as long as one does; null once let go of. */
    @GuardedBy("mLock")
    @Nullable
    private ParcelFileDescriptor mDescriptor;

    /** The stored width, kept so it can be asked for after closing. */
    private final int mWidth;

    /** The stored height. */
    private final int mHeight;

    /** What each piece is decoded into: 10 bits a channel for an HDR picture stored with 10. */
    @NonNull
    private final Bitmap.Config mConfig;

    /**
     * The HDR colour space each piece is given after it is decoded, where the picture names one
     * the decoder does not apply; or null to keep the decoder's.
     */
    @Nullable
    private final ColorSpace mColorSpace;

    private DecoderRegionSource(@NonNull BitmapRegionDecoder decoder,
            @NonNull ParcelFileDescriptor descriptor, @NonNull Bitmap.Config config,
            @Nullable ColorSpace colorSpace) {
        mIdle.add(decoder);
        mOpen = 1;
        mDescriptor = descriptor;
        mWidth = decoder.getWidth();
        mHeight = decoder.getHeight();
        mConfig = config;
        mColorSpace = colorSpace;
    }

    /**
     * Opens a picture for decoding in pieces.
     *
     * @throws IOException if it cannot be: a format the region decoder does not read, such as DNG,
     *     or a provider that hands out a pipe the decoder cannot seek in
     */
    @WorkerThread
    @NonNull
    static DecoderRegionSource open(@NonNull ParcelFileDescriptor descriptor) throws IOException {
        return open(descriptor, Bitmap.Config.ARGB_8888, null);
    }

    /**
     * Opens a picture for decoding in pieces into a config, each piece given a colour space
     * where the picture names an HDR one the decoder does not apply.
     *
     * @throws IOException as {@link #open(ParcelFileDescriptor)}
     */
    @WorkerThread
    @NonNull
    static DecoderRegionSource open(@NonNull ParcelFileDescriptor descriptor,
            @NonNull Bitmap.Config config, @Nullable ColorSpace colorSpace) throws IOException {
        try {
            BitmapRegionDecoder decoder = newDecoder(descriptor);
            if (decoder == null) {
                throw new IOException("The picture cannot be decoded in pieces");
            }
            return new DecoderRegionSource(decoder, descriptor, config, colorSpace);
        } catch (IOException | RuntimeException e) {
            closeQuietly(descriptor);
            throw e instanceof IOException ? (IOException) e : new IOException(e);
        }
    }

    @Nullable
    private static BitmapRegionDecoder newDecoder(@NonNull ParcelFileDescriptor descriptor)
            throws IOException {
        if (Build.VERSION.SDK_INT >= 31) {
            return BitmapRegionDecoder.newInstance(descriptor);
        }
        return newDecoderBefore31(descriptor.getFileDescriptor());
    }

    /** The only form there is before API 31, where it is not yet deprecated. */
    @SuppressWarnings("deprecation")
    @Nullable
    private static BitmapRegionDecoder newDecoderBefore31(@NonNull FileDescriptor descriptor)
            throws IOException {
        return BitmapRegionDecoder.newInstance(descriptor, false);
    }

    @AnyThread
    @Override
    public int getWidth() {
        return mWidth;
    }

    @AnyThread
    @Override
    public int getHeight() {
        return mHeight;
    }

    /** Lets at most a number of decoders be open at once, for tests that compare. */
    @VisibleForTesting
    void setMaxDecoders(int count) {
        synchronized (mLock) {
            mMaxDecoders = count;
        }
    }

    @WorkerThread
    @Nullable
    @Override
    public Bitmap decode(@NonNull Rect region, int sampleSize) {
        BitmapRegionDecoder decoder = takeDecoder();
        if (decoder == null) {
            return null;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sampleSize;
        // The picture's own colour space is kept, which for an HDR one is what makes it HDR.
        options.inPreferredConfig = mConfig;
        try {
            Bitmap bitmap = decoder.decodeRegion(region, options);
            if (bitmap != null && mColorSpace != null && Build.VERSION.SDK_INT >= 34) {
                HdrStills.applyColorSpace(bitmap, mColorSpace);
            }
            return bitmap;
        } catch (RuntimeException | OutOfMemoryError e) {
            Log.w(TAG, "Unable to decode " + region + " at 1/" + sampleSize, e);
            return null;
        } finally {
            giveBack(decoder);
        }
    }

    /**
     * A decoder for this thread alone: an idle one, a new one while fewer than the most are
     * open, or else the next to come back. Null once the picture is let go of.
     */
    @WorkerThread
    @Nullable
    private BitmapRegionDecoder takeDecoder() {
        ParcelFileDescriptor descriptor;
        synchronized (mLock) {
            while (true) {
                if (mClosed) {
                    return null;
                }
                BitmapRegionDecoder idle = mIdle.poll();
                if (idle != null) {
                    return idle;
                }
                if (mOpen < mMaxDecoders && mDescriptor != null) {
                    // Counted now, so a close meanwhile keeps the file open for it.
                    mOpen++;
                    descriptor = mDescriptor;
                    break;
                }
                try {
                    mLock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        BitmapRegionDecoder opened = null;
        try {
            opened = newDecoder(descriptor);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            Log.w(TAG, "Unable to open another decoder", e);
        }
        if (opened == null) {
            synchronized (mLock) {
                // Not tried again: the decoders already open take the work.
                mMaxDecoders = Math.max(1, mOpen - 1);
                closeOne();
                mLock.notifyAll();
            }
            return takeDecoder();
        }
        return opened;
    }

    /** Hands a decoder back for the next decode, or closes it once the picture is let go of. */
    @WorkerThread
    private void giveBack(@NonNull BitmapRegionDecoder decoder) {
        synchronized (mLock) {
            if (mClosed) {
                decoder.recycle();
                closeOne();
            } else {
                mIdle.add(decoder);
            }
            mLock.notifyAll();
        }
    }

    /** Counts a decoder gone, and lets go of the file once the last is. */
    @GuardedBy("mLock")
    private void closeOne() {
        mOpen--;
        if (mOpen <= 0 && mClosed && mDescriptor != null) {
            closeQuietly(mDescriptor);
            mDescriptor = null;
        }
    }

    @AnyThread
    @Override
    public void close() {
        synchronized (mLock) {
            if (mClosed) {
                return;
            }
            mClosed = true;
            // A decoder in the middle of a decode is closed as it comes back.
            BitmapRegionDecoder idle;
            while ((idle = mIdle.poll()) != null) {
                idle.recycle();
                closeOne();
            }
            if (mOpen <= 0 && mDescriptor != null) {
                closeQuietly(mDescriptor);
                mDescriptor = null;
            }
            mLock.notifyAll();
        }
    }

    private static void closeQuietly(@NonNull ParcelFileDescriptor descriptor) {
        try {
            descriptor.close();
        } catch (IOException e) {
            Log.w(TAG, "Unable to close a picture", e);
        }
    }
}
