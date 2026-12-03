package com.xlythe.view.camera.edit;

import android.graphics.Bitmap;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.WorkerThread;

import java.io.IOException;

/**
 * A segmenter that hands a picture to another when it fails: ML Kit's subject segmentation,
 * whose model Google Play services downloads on first use, with the selfie segmenter standing in
 * until it has.
 */
@RequiresApi(21)
final class FallbackSource implements ObjectSelector.MaskSource {
    /** Log tag shared with CameraView. */
    private static final String TAG = "CameraView";

    /** Makes the segmenter that stands in, the first time it's needed. */
    interface Factory {
        /**
         * @throws IllegalStateException where it can't be made
         */
        @NonNull
        ObjectSelector.MaskSource create();
    }

    /** Tried first, for every picture. */
    private final ObjectSelector.MaskSource mPrimary;
    /** Makes {@link #mFallback}. */
    private final Factory mFactory;
    /** Stands in where {@link #mPrimary} fails, or null until it first does. Guarded by this. */
    @Nullable
    private ObjectSelector.MaskSource mFallback;

    FallbackSource(@NonNull ObjectSelector.MaskSource primary, @NonNull Factory factory) {
        mPrimary = primary;
        mFactory = factory;
    }

    @WorkerThread
    @NonNull
    @Override
    public synchronized ObjectSelector.Grid segment(@NonNull Bitmap picture) throws IOException {
        try {
            return mPrimary.segment(picture);
        } catch (IOException error) {
            Log.w(TAG, "Subject segmentation isn't ready; the selfie segmenter stands in", error);
            if (mFallback == null) {
                try {
                    mFallback = mFactory.create();
                } catch (IllegalStateException unavailable) {
                    Log.w(TAG, "Nothing to stand in for it", unavailable);
                    throw error;
                }
            }
            return mFallback.segment(picture);
        }
    }

    @Override
    public synchronized void close() {
        mPrimary.close();
        if (mFallback != null) {
            mFallback.close();
        }
    }
}
