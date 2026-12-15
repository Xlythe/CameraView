package com.xlythe.view.camera;

import android.graphics.Matrix;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

import com.google.mlkit.vision.barcode.BarcodeScannerOptions;
import com.google.mlkit.vision.barcode.BarcodeScanning;
import com.google.mlkit.vision.common.InputImage;
import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.TextRecognizer;

import java.io.Closeable;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;

/**
 * The readers camera-view's own scanners run, for camera-compose's barcode, text and document
 * detectors on Android: ML Kit's barcode scanner and text recognizer, and camera-view's document
 * finder. Each reads an upright frame's brightness, a byte a pixel without padding, which
 * camera-compose has already turned and mirrored as the scene reads, and gives corners in its
 * pixels.
 *
 * <p>ML Kit is as optional here as it is for camera-view's scanners: {@link #hasBarcodeScanner()}
 * and {@link #hasTextModel(int)} say whether the app has it.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
@RequiresApi(21)
public final class FrameReaders {
    private static final String TAG = CameraView.class.getSimpleName();

    /** How long a read may take before it is logged as slow. It is waited for regardless. */
    private static final long SLOW_READ_MILLIS = 10_000;

    /** The grey that NV21's colour planes are filled with, which no reader looks at. */
    private static final byte GREY = (byte) 128;

    private FrameReaders() {}

    /** Whether the app has ML Kit's barcode scanning. */
    @AnyThread
    public static boolean hasBarcodeScanner() {
        return BarcodeScanner.isAvailable();
    }

    /** Whether the app has the text model for a script. */
    @AnyThread
    public static boolean hasTextModel(@TextRecognizer.Script int script) {
        return TextRecognizer.isAvailable(script);
    }

    /**
     * NV21 for ML Kit: the brightness, then colour planes of grey. Kept in {@code reuse} where
     * it's the right size, and remade otherwise.
     */
    @NonNull
    private static byte[] nv21(@NonNull byte[] luma, int width, int height,
            @Nullable byte[] reuse) {
        int size = width * height;
        int length = size + 2 * ((width + 1) / 2) * ((height + 1) / 2);
        byte[] nv21 = reuse != null && reuse.length == length ? reuse : new byte[length];
        System.arraycopy(luma, 0, nv21, 0, size);
        Arrays.fill(nv21, size, length, GREY);
        return nv21;
    }

    /** A code ML Kit found. */
    public static final class FoundCode {
        /** Its symbology. */
        @Barcode.Format
        public final int format;

        /** What it says. */
        @NonNull
        public final String value;

        /** Its corners in the pixels read: x then y, clockwise from its own top left. */
        @NonNull
        public final float[] corners;

        FoundCode(@Barcode.Format int format, @NonNull String value, @NonNull float[] corners) {
            this.format = format;
            this.value = value;
            this.corners = corners;
        }
    }

    /** ML Kit's barcode scanner, for one set of formats. Reads one frame at a time. */
    public static final class Barcodes implements Closeable {
        /** The scanner. */
        @NonNull
        private final com.google.mlkit.vision.barcode.BarcodeScanner mScanner;

        /** The last frame's NV21, kept for the next. The reading thread only. */
        @Nullable
        private byte[] mNv21;

        /**
         * A scanner for the formats, at least one. Check {@link #hasBarcodeScanner()} first.
         */
        @AnyThread
        public Barcodes(@NonNull @Barcode.Format int[] formats) {
            int[] rest = Arrays.copyOfRange(formats, 1, formats.length);
            mScanner = BarcodeScanning.getClient(new BarcodeScannerOptions.Builder()
                    .setBarcodeFormats(formats[0], rest)
                    .build());
        }

        /**
         * The codes in an upright frame's brightness, {@code width} by {@code height}; none where
         * ML Kit fails, as camera-view's own scanner drops such a frame.
         */
        @WorkerThread
        @NonNull
        public List<FoundCode> scan(@NonNull byte[] luma, int width, int height) {
            mNv21 = nv21(luma, width, height, mNv21);
            InputImage image = InputImage.fromByteArray(
                    mNv21, width, height, 0, InputImage.IMAGE_FORMAT_NV21);
            List<com.google.mlkit.vision.barcode.common.Barcode> barcodes;
            try {
                barcodes = MlKitTasks.awaitFrameRead(
                        mScanner.process(image), SLOW_READ_MILLIS, "A barcode scan");
            } catch (ExecutionException | CancellationException e) {
                Log.w(TAG, "Barcode processing failed", e);
                return Collections.emptyList();
            }
            List<FoundCode> found = new ArrayList<>(barcodes.size());
            for (com.google.mlkit.vision.barcode.common.Barcode barcode : barcodes) {
                String value = barcode.getRawValue();
                float[] corners = corners(barcode.getCornerPoints(), barcode.getBoundingBox());
                if (value != null && corners != null) {
                    found.add(new FoundCode(barcode.getFormat(), value, corners));
                }
            }
            return found;
        }

        @Override
        public void close() {
            mScanner.close();
        }

        /** A code's corners, or its box's where ML Kit gives no corners; null for neither. */
        @Nullable
        private static float[] corners(@Nullable Point[] points, @Nullable Rect box) {
            if (points != null && points.length == 4) {
                float[] corners = new float[8];
                for (int i = 0; i < 4; i++) {
                    corners[2 * i] = points[i].x;
                    corners[2 * i + 1] = points[i].y;
                }
                return corners;
            }
            if (box == null) {
                return null;
            }
            return new float[] {
                    box.left, box.top, box.right, box.top,
                    box.right, box.bottom, box.left, box.bottom};
        }
    }

    /**
     * ML Kit's text recognizer for one script, as camera-view's text scanner runs it: text
     * running at a slant or sideways is turned until it reads across, and the turn is kept for
     * the next frame. Reads one frame at a time.
     */
    public static final class Text implements Closeable {
        /** The recognizer. */
        @NonNull
        private final com.google.mlkit.vision.text.TextRecognizer mClient;

        /** Turns frames as their text needs. */
        @NonNull
        private final TextReader mReader;

        /** The last frame's NV21, kept for the next. The reading thread only. */
        @Nullable
        private byte[] mNv21;

        /**
         * A recognizer for the script, whose model the app has to have: check
         * {@link #hasTextModel(int)} first. It loads the model, so it isn't made on the main
         * thread.
         */
        @WorkerThread
        public Text(@TextRecognizer.Script int script) {
            mClient = MlKitText.client(script);
            mReader = new TextReader(mClient);
        }

        /**
         * The lines of text in an upright frame's brightness, {@code width} by {@code height},
         * with corners in its pixels; none where ML Kit fails.
         */
        @WorkerThread
        @NonNull
        public List<RecognizedText.Line> read(@NonNull byte[] luma, int width, int height) {
            mNv21 = nv21(luma, width, height, mNv21);
            TextReader.Read read;
            try {
                read = MlKitTasks.awaitFrameRead(
                        mReader.read(mNv21, width, height, 0), SLOW_READ_MILLIS, "A text read");
            } catch (ExecutionException | CancellationException e) {
                Log.w(TAG, "Text recognition failed", e);
                return Collections.emptyList();
            }
            // The pixels read are the frame turned clockwise by read.turn: turned back, and
            // moved to where the frame starts.
            Matrix toFrame = new Matrix();
            toFrame.setRotate(-read.turn);
            RectF bounds = new RectF(0, 0, read.width, read.height);
            toFrame.mapRect(bounds);
            toFrame.postTranslate(-bounds.left, -bounds.top);
            List<RecognizedText.Line> lines = new ArrayList<>();
            for (RecognizedText.Block block : MlKitText.map(read.text, toFrame).getBlocks()) {
                lines.addAll(block.getLines());
            }
            return lines;
        }

        @Override
        public void close() {
            mClient.close();
        }
    }

    /** A document camera-view's finder found. */
    public static final class FoundDocument {
        /** Its corners in the pixels read: x then y. */
        @NonNull
        public final float[] corners;

        /** How sure the finder is, from 0 to 1. */
        public final float confidence;

        FoundDocument(@NonNull float[] corners, float confidence) {
            this.corners = corners;
            this.confidence = confidence;
        }
    }

    /** camera-view's document finder. Reads one frame at a time. */
    public static final class Documents {
        /** The finder, which keeps its buffers from frame to frame. */
        @NonNull
        private final DocumentFinder mFinder = new DocumentFinder();

        /** The document in an upright frame's brightness, or null where there's none. */
        @WorkerThread
        @Nullable
        public FoundDocument find(@NonNull byte[] luma, int width, int height) {
            DocumentFinder.Document document =
                    mFinder.find(ByteBuffer.wrap(luma), width, height, width);
            return document == null
                    ? null : new FoundDocument(document.corners, document.confidence);
        }
    }
}
