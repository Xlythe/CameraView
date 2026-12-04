package com.xlythe.view.camera;

import android.graphics.Point;
import android.media.Image;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.WorkerThread;

import com.google.android.gms.tasks.Task;
import com.google.mlkit.vision.barcode.BarcodeScannerOptions;
import com.google.mlkit.vision.barcode.BarcodeScanning;
import com.google.mlkit.vision.common.InputImage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reads every kind of code ML Kit knows out of the frames framing analysis looks at.
 *
 * <p>Kept apart from {@link FramingAnalysis}, which runs without ML Kit, so that nothing loads
 * ML Kit's classes until codes are asked for and ML Kit is there. No ML Kit type appears in a
 * signature here for the same reason.</p>
 */
@RequiresApi(21)
final class FramingBarcodes implements FramingAnalysis.CodeReader {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    /** How long a scan may take before it is logged as slow. It is waited for regardless. */
    private static final long SLOW_SCAN_MILLIS = 10_000;

    /** Reads the codes. */
    private final com.google.mlkit.vision.barcode.BarcodeScanner mScanner;

    /** Ensures the scanner is closed exactly once. */
    private final AtomicBoolean mClosed = new AtomicBoolean();

    /**
     * @throws RuntimeException or a {@link LinkageError} where ML Kit cannot build a scanner on
     *     this device, which the caller takes as no codes
     */
    FramingBarcodes() {
        mScanner = BarcodeScanning.getClient(new BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.Format.ALL_FORMATS)
                .build());
    }

    /**
     * The codes in a camera frame, each with its corners in the frame turned upright.
     *
     * @param rotationDegrees the clockwise turn that stands the frame upright
     */
    @Override
    @WorkerThread
    @NonNull
    public List<Found> read(@NonNull Image image, int rotationDegrees) {
        return await(mScanner.process(InputImage.fromMediaImage(image, rotationDegrees)));
    }

    /** The codes in a preview callback's NV21 frame, as {@link #read(Image, int)} finds them. */
    @Override
    @WorkerThread
    @NonNull
    public List<Found> readNv21(@NonNull byte[] nv21, int width, int height,
            int rotationDegrees) {
        InputImage image;
        try {
            image = InputImage.fromByteArray(nv21, width, height, rotationDegrees,
                    InputImage.IMAGE_FORMAT_NV21);
        } catch (IllegalArgumentException error) {
            Log.w(TAG, "A preview frame could not be scanned", error);
            return Collections.emptyList();
        }
        return await(mScanner.process(image));
    }

    /**
     * The codes a scan found, waiting for it: the frame it reads stays the caller's until it is
     * done.
     */
    @WorkerThread
    @NonNull
    private List<Found> await(
            @NonNull Task<List<com.google.mlkit.vision.barcode.common.Barcode>> task) {
        if (mClosed.get()) {
            return Collections.emptyList();
        }
        List<com.google.mlkit.vision.barcode.common.Barcode> found;
        try {
            found = MlKitTasks.awaitFrameRead(task, SLOW_SCAN_MILLIS, "A barcode scan");
        } catch (ExecutionException | CancellationException error) {
            Log.w(TAG, "Barcode processing failed", error);
            return Collections.emptyList();
        }
        List<Found> barcodes = new ArrayList<>(found.size());
        for (com.google.mlkit.vision.barcode.common.Barcode barcode : found) {
            Point[] corners = barcode.getCornerPoints();
            if (corners == null || corners.length != 4) {
                // Without its corners a code can't be shown where it is.
                continue;
            }
            float[] upright = new float[8];
            for (int i = 0; i < 4; i++) {
                upright[i * 2] = corners[i].x;
                upright[i * 2 + 1] = corners[i].y;
            }
            barcodes.add(new Found(new Barcode(barcode), upright));
        }
        return barcodes;
    }

    /** A code found in a frame. */
    static final class Found {
        /** What the code says. */
        @NonNull
        final Barcode barcode;

        /** Its corners in the frame turned upright, in order round the code, each x then y. */
        @NonNull
        final float[] corners;

        Found(@NonNull Barcode barcode, @NonNull float[] corners) {
            this.barcode = barcode;
            this.corners = corners;
        }
    }

    @Override
    @AnyThread
    public void close() {
        if (mClosed.compareAndSet(false, true)) {
            mScanner.close();
        }
    }
}
