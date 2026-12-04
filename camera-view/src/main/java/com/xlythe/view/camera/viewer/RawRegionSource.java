package com.xlythe.view.camera.viewer;

import static com.xlythe.view.camera.ICameraModule.TAG;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.GuardedBy;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;

/**
 * A DNG's tiled JPEG XL raw, developed a region at a time as the viewer asks for each tile, so a
 * raw of any size pans and zooms at full detail with only the tiles on screen in memory, as a big
 * JPEG does.
 *
 * <p>The coarse levels come from an overview: the raw developed once, each pixel the mean of the
 * block it stands for, at no more than {@link ImageSources#MAX_OVERVIEW_PIXELS}, and kept in the
 * cache as a JPEG. Developing a whole picture's worth of tiles decodes every one of the raw's,
 * which takes a second or two at 50 MP, so the low-resolution copy and a zoomed-out view never
 * do. Finer levels develop from the raw, decoding only its tiles under the region.</p>
 */
final class RawRegionSource implements RegionSource {
    /** Guards the file, which closes while a worker may be developing from it. */
    private final Object mLock = new Object();

    /** The raw file, held open while a region may be developed from it. */
    @NonNull
    private final ParcelFileDescriptor mDescriptor;

    /** Reads the raw file; closing it closes its channel. */
    @NonNull
    private final FileInputStream mInput;

    /** Where the raw's tiles are read from, at their offsets. */
    @NonNull
    private final FileChannel mChannel;

    /** The raw: its tiles, and the part of it shown. */
    @NonNull
    private final RawPreview.Found mRaw;

    /** How to develop it, for a linear raw; null for a CFA raw. */
    @Nullable
    private final float[] mRecipe;

    /** A linear raw's LinearizationTable as the add-on follows it, or null. */
    @Nullable
    private final float[] mLinearization;

    /** How to develop it, for a CFA raw; null for a linear raw. */
    @Nullable
    private final CfaRaws.Recipe mCfaRecipe;

    /** The overview, answering in the raw's pixels. */
    @NonNull
    private final RegionSource mOverview;

    /** The sample size the overview was developed at: it answers for this and coarser. */
    private final int mOverviewSampleSize;

    /** How many regions are being developed from the file right now. */
    @GuardedBy("mLock")
    private int mDeveloping;

    /** Whether the picture has been let go of. */
    @GuardedBy("mLock")
    private boolean mClosed;

    /** Whether the file has been closed, which waits for the last development. */
    @GuardedBy("mLock")
    private boolean mFileClosed;

    /**
     * Takes over an open raw file, to close it once closed itself.
     *
     * @param recipe how to develop a linear raw, or null for a CFA raw
     * @param linearization a linear raw's LinearizationTable, or null
     * @param cfaRecipe how to develop a CFA raw, or null for a linear raw
     * @param overview the overview, answering in the raw's shown pixels
     * @param overviewSampleSize the sample size it was developed at, above 1
     */
    RawRegionSource(@NonNull ParcelFileDescriptor descriptor, @NonNull FileInputStream input,
            @NonNull RawPreview.Found raw, @Nullable float[] recipe,
            @Nullable float[] linearization, @Nullable CfaRaws.Recipe cfaRecipe,
            @NonNull RegionSource overview,
            int overviewSampleSize) {
        mDescriptor = descriptor;
        mInput = input;
        mChannel = input.getChannel();
        mRaw = raw;
        mRecipe = recipe;
        mLinearization = linearization;
        mCfaRecipe = cfaRecipe;
        mOverview = overview;
        mOverviewSampleSize = overviewSampleSize;
    }

    @AnyThread
    @Override
    public int getWidth() {
        return mRaw.width;
    }

    @AnyThread
    @Override
    public int getHeight() {
        return mRaw.height;
    }

    /** The sample size from which the overview answers, for tests. */
    @AnyThread
    int getOverviewSampleSize() {
        return mOverviewSampleSize;
    }

    @WorkerThread
    @Nullable
    @Override
    public Bitmap decode(@NonNull Rect region, int sampleSize) {
        if (sampleSize >= mOverviewSampleSize) {
            return mOverview.decode(region, sampleSize);
        }
        Rect inside = new Rect(region);
        if (!inside.intersect(0, 0, mRaw.width, mRaw.height)) {
            return null;
        }
        synchronized (mLock) {
            if (mClosed) {
                return null;
            }
            mDeveloping++;
        }
        try {
            return mCfaRecipe != null
                    ? JxlTiles.developCfaRegion(mChannel, mRaw, mCfaRecipe, inside, sampleSize)
                    : JxlTiles.developRegion(mChannel, mRaw, recipe(), mLinearization, inside,
                            sampleSize);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            Log.w(TAG, "Unable to develop " + inside + " of a raw at 1/" + sampleSize, e);
            return null;
        } finally {
            synchronized (mLock) {
                mDeveloping--;
                closeFileOnceIdle();
            }
        }
    }

    @NonNull
    private float[] recipe() throws IOException {
        if (mRecipe == null) {
            throw new IOException("A raw with no recipe");
        }
        return mRecipe;
    }

    @AnyThread
    @Override
    public void close() {
        synchronized (mLock) {
            if (mClosed) {
                return;
            }
            mClosed = true;
            closeFileOnceIdle();
        }
        mOverview.close();
    }

    /** Closes the file once the picture is let go of and no development reads it. */
    @GuardedBy("mLock")
    private void closeFileOnceIdle() {
        if (mClosed && mDeveloping == 0 && !mFileClosed) {
            mFileClosed = true;
            try {
                mInput.close();
            } catch (IOException e) {
                Log.w(TAG, "Unable to close a raw", e);
            }
            try {
                mDescriptor.close();
            } catch (IOException e) {
                Log.w(TAG, "Unable to close a raw", e);
            }
        }
    }
}
