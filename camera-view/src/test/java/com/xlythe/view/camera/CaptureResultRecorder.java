package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.List;

/**
 * Keeps every result a capture listener is given, and waits for one. A success reaches the
 * listener after its metadata is read on a thread of its own, so a test waits for it rather than
 * only idling the main looper once.
 */
public final class CaptureResultRecorder implements CameraView.OnCaptureResultListener {
    /** Every result heard, in order. */
    private final List<CaptureResult> mResults = new ArrayList<>();

    /** Whether each result arrived on the main thread. */
    private boolean mAllOnMainThread = true;

    @Override
    public void onCaptureResult(@NonNull CaptureResult result) {
        mAllOnMainThread &= Looper.myLooper() == Looper.getMainLooper();
        mResults.add(result);
    }

    /** Every result heard so far. */
    @NonNull
    public List<CaptureResult> results() {
        return mResults;
    }

    /** The one result heard, or null if none has been; fails if there was more than one. */
    @Nullable
    public CaptureResult result() {
        assertTrue("a capture is reported once, but heard " + mResults, mResults.size() <= 1);
        return mResults.isEmpty() ? null : mResults.get(0);
    }

    /** Waits up to five seconds for the one result, idling the main looper meanwhile. */
    @NonNull
    public CaptureResult await() {
        long deadline = System.currentTimeMillis() + 5_000;
        while (mResults.isEmpty() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper();
            if (mResults.isEmpty()) {
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        // Anything else that was going to arrive has had its chance.
        ShadowLooper.idleMainLooper();
        assertEquals("expected exactly one result, heard " + mResults, 1, mResults.size());
        assertTrue("results arrive on the main thread", mAllOnMainThread);
        return mResults.get(0);
    }

    /** Waits for the one result and returns it as a success, failing the test if it is not. */
    @NonNull
    public CaptureResult.Success awaitSuccess() {
        CaptureResult result = await();
        if (!(result instanceof CaptureResult.Success)) {
            fail("expected a success, heard " + result);
        }
        return (CaptureResult.Success) result;
    }

    /** Waits for the one result and returns its error, failing the test if it is not one. */
    @NonNull
    public CameraError awaitError() {
        CaptureResult result = await();
        if (!(result instanceof CaptureResult.Failure)) {
            fail("expected a failure, heard " + result);
        }
        return ((CaptureResult.Failure) result).getError();
    }

    /** Asserts the one result is a failure with an error of the given kind, and returns it. */
    @NonNull
    public <T extends CameraError> T awaitError(@NonNull Class<T> kind) {
        CameraError error = awaitError();
        assertTrue("expected " + kind.getSimpleName() + ", heard " + error, kind.isInstance(error));
        return kind.cast(error);
    }
}
