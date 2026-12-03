package com.xlythe.view.camera;

import android.util.Log;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;

import com.google.mlkit.vision.barcode.BarcodeScannerOptions;
import com.google.mlkit.vision.barcode.BarcodeScanning;
import com.google.mlkit.vision.common.InputImage;

import java.util.ArrayList;
import java.util.List;

/**
 * Scans the preview frames the old camera API hands its callback, as NV21 bytes, for barcodes.
 *
 * <p>That API's frames reach no ImageReader. A stream has them painted onto its surface through a
 * Canvas, and ML Kit cannot read the planes of a surface filled that way: it aborts the process.
 * The bytes themselves are what a sweep reads, and what this reads. One frame is scanned at a
 * time, and those that arrive meanwhile are skipped, so a slow scan never holds up the camera.</p>
 *
 * <p>Everything happens on the main thread, where the camera delivers its frames and ML Kit its
 * answers, and the listener hears each frame's barcodes there, as it does on every backend that
 * scans in the camera module.</p>
 */
@RequiresApi(21)
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class PreviewBarcodeScanner implements ICameraModule.PreviewFrameListener {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.class.getSimpleName();

    /** Reads the codes out of each frame. */
    private final com.google.mlkit.vision.barcode.BarcodeScanner mScanner;

    /** Hears the codes found in each frame scanned. */
    private final CameraView.BarcodeDetectorListener mListener;

    /** Whether a frame is being scanned, so that the frames behind it are skipped. Main thread. */
    private boolean mScanning;

    /** Whether the scanner is closed, so that a scan finishing afterwards goes unheard. */
    private boolean mClosed;

    /**
     * @throws RuntimeException or a {@link LinkageError} where ML Kit cannot build a scanner on
     *     this device, which the caller reports as no scanning
     */
    public PreviewBarcodeScanner(@NonNull CameraView.BarcodeDetectorListener listener,
            @Barcode.Format int format, @Barcode.Format int... formats) {
        this(listener, BarcodeScanning.getClient(new BarcodeScannerOptions.Builder()
                .setBarcodeFormats(format, formats)
                .build()));
    }

    /** With a scanner of the caller's, which a test fakes. */
    @VisibleForTesting
    PreviewBarcodeScanner(@NonNull CameraView.BarcodeDetectorListener listener,
            @NonNull com.google.mlkit.vision.barcode.BarcodeScanner scanner) {
        mListener = listener;
        mScanner = scanner;
    }

    @UiThread
    @Override
    public void onPreviewFrame(@NonNull byte[] nv21, int width, int height, int rotationDegrees,
            boolean frontFacing) {
        if (mClosed || mScanning) {
            return;
        }
        InputImage image;
        try {
            image = InputImage.fromByteArray(nv21, width, height, rotationDegrees,
                    InputImage.IMAGE_FORMAT_NV21);
        } catch (IllegalArgumentException error) {
            Log.w(TAG, "A preview frame could not be scanned", error);
            return;
        }
        mScanning = true;
        // Without an executor, ML Kit answers on the main thread.
        mScanner.process(image).addOnCompleteListener(task -> {
            mScanning = false;
            if (mClosed) {
                return;
            }
            if (!task.isSuccessful()) {
                Log.w(TAG, "Barcode processing failed", task.getException());
                return;
            }
            List<com.google.mlkit.vision.barcode.common.Barcode> found = task.getResult();
            List<Barcode> barcodes = new ArrayList<>(found.size());
            for (com.google.mlkit.vision.barcode.common.Barcode barcode : found) {
                barcodes.add(new Barcode(barcode));
            }
            mListener.onBarcodeFound(barcodes);
        });
    }

    /** Stops scanning. A frame being scanned finishes unheard. */
    @MainThread
    public void close() {
        if (mClosed) {
            return;
        }
        mClosed = true;
        mScanner.close();
    }
}
