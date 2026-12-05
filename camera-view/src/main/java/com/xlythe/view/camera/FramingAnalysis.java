package com.xlythe.view.camera;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Matrix;
import android.media.Image;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;
import androidx.core.content.ContextCompat;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Looks at the camera's frames while a shot is framed, for codes and documents, and hands what
 * it finds to the main thread with its corners on the view.
 *
 * <p>Frames come as subject tracking's do: from frame analysis on the backends built on
 * camera2, no larger than 640 by 480, and from the preview callback on the original camera API.
 * {@link AnalysisPacer} picks two to five a second to look at, and none while the camera
 * captures; the rest go straight back to the camera. Codes are read by ML Kit, where the app
 * includes it, and documents by the crop's detector, from the frame's brightness.</p>
 */
final class FramingAnalysis {
    /** Log tag shared with CameraView. */
    private static final String TAG = CameraView.TAG;

    /**
     * The largest frame asked for. Documents are found in a few hundred pixels, and codes a
     * phone's length away still read at this size.
     */
    private static final int MAX_FRAME_WIDTH = 640;

    /** See {@link #MAX_FRAME_WIDTH}. */
    private static final int MAX_FRAME_HEIGHT = 480;

    /** What a document's findings are told apart by: there is one document at a time. */
    private static final String DOCUMENT_KEY = "document";

    /** Hears what each frame looked at holds. */
    interface Listener {
        /** Called on the main thread with each frame's findings, none if it held nothing. */
        @MainThread
        void onAnalyzed(@NonNull List<Finding> findings);
    }

    /** Reads codes out of frames: ML Kit's {@link FramingBarcodes}, or a test's. */
    interface CodeReader {
        /** The codes in a camera frame, with corners in the frame turned upright. */
        @RequiresApi(19)
        @WorkerThread
        @NonNull
        List<Code> read(@NonNull Image image, int rotationDegrees);

        /** The codes in an NV21 preview frame, with corners in the frame turned upright. */
        @WorkerThread
        @NonNull
        List<Code> readNv21(@NonNull byte[] nv21, int width, int height,
                int rotationDegrees);

        /** Lets the reader's model go. */
        @AnyThread
        void close();
    }

    /** The view findings are mapped onto. */
    private final CameraView mView;

    /** The backend that supplies the frames. */
    private final ICameraModule mModule;

    /** What to look for: {@link Suggestion#BARCODE}, {@link Suggestion#DOCUMENT}, or both. */
    @Suggestion.Kind
    private final int mKinds;

    /** Hears each frame's findings. */
    private final Listener mListener;

    /** Reads codes, or null when codes aren't looked for or can't be read here. */
    @Nullable
    private final CodeReader mCodes;

    /** Finds documents. Frame thread only. */
    private final DocumentFinder mDocuments = new DocumentFinder();

    /** Picks the frames to look at. */
    private final AnalysisPacer mPacer = new AnalysisPacer();

    /** Where findings are handed over. */
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    /** The view's size and rotation, refreshed on the main thread for the frame thread. */
    private volatile SubjectTracking.Geometry mGeometry = new SubjectTracking.Geometry(0, 0, 0);

    /** How many frames have been looked at, which a test waits on. */
    private final AtomicInteger mAnalyses = new AtomicInteger();

    /** Whether frames are being looked at; findings from a frame after a stop are dropped. */
    private volatile boolean mRunning;

    /** Frame analysis's frames, on a backend built on camera2. Main thread only. */
    @Nullable
    private FrameStream mFrameStream;

    /**
     * The thread the original camera API's frames are looked at on, since its callback arrives
     * on the main thread. Main thread only.
     */
    @Nullable
    private HandlerThread mFrameThread;

    FramingAnalysis(@NonNull CameraView view, @NonNull ICameraModule module,
            @Suggestion.Kind int kinds, @Nullable CodeReader codes, @NonNull Listener listener) {
        mView = view;
        mModule = module;
        mKinds = kinds;
        mCodes = codes;
        mListener = listener;
    }

    /**
     * Starts looking at frames.
     *
     * @return whether frames will come. False without the camera permission, or where the
     *     backend has no frames to give.
     */
    @MainThread
    boolean start() {
        if (mRunning) {
            return true;
        }
        if (ContextCompat.checkSelfPermission(mView.getContext(), Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        refreshGeometry();
        mRunning = true;
        if (Build.VERSION.SDK_INT >= 21 && mModule.isFrameAnalysisSupported()) {
            startFrameStream();
            return true;
        }
        if (!startPreviewFrames()) {
            mRunning = false;
            return false;
        }
        return true;
    }

    /** Stops looking at frames, and lets the code reader go. Findings in flight are dropped. */
    @MainThread
    void stop() {
        if (!mRunning) {
            return;
        }
        mRunning = false;
        FrameStream stream = mFrameStream;
        mFrameStream = null;
        if (stream != null) {
            stream.close();
        }
        HandlerThread thread = mFrameThread;
        mFrameThread = null;
        if (thread != null) {
            mModule.setPreviewFrameListener(null);
            thread.quit();
        }
        if (mCodes != null) {
            mCodes.close();
        }
    }

    /** Whether frames are being looked at. */
    @MainThread
    boolean isRunning() {
        return mRunning;
    }

    /** Holds analysis off while a capture runs, until {@link #release}, or for at most this long. */
    @AnyThread
    void hold(long maxMillis) {
        mPacer.hold(SystemClock.uptimeMillis(), maxMillis);
    }

    /** Gives back a hold {@link #hold} took. */
    @AnyThread
    void release() {
        mPacer.release(SystemClock.uptimeMillis());
    }

    /** Reads frames from frame analysis, which hands them over on a thread of its own. */
    @RequiresApi(21)
    @MainThread
    private void startFrameStream() {
        // The library's own frames, so a photo mode, which detections give way to, is never
        // refused over them.
        FrameStream stream = FrameStream.forLibrary(mModule.getLibraryCanvas(),
                new FrameStream.Params().setMaxSize(new Size(MAX_FRAME_WIDTH, MAX_FRAME_HEIGHT)),
                this::onFrame);
        mFrameStream = stream;
        stream.startForLibrary();
    }

    /** Looks at a frame from frame analysis, if the pacer says it's time. */
    @RequiresApi(21)
    @WorkerThread
    private void onFrame(@NonNull FrameStream.Frame frame) {
        long start = SystemClock.uptimeMillis();
        if (!mRunning || !mPacer.shouldAnalyze(start)) {
            return;
        }
        Image image = frame.getImage();
        Image.Plane luma = image.getPlanes()[0];
        CodeReader codes = mCodes;
        int rotation = frame.getRotationDegrees();
        List<Finding> findings = analyze(luma.getBuffer(), frame.getWidth(), frame.getHeight(),
                luma.getRowStride(), rotation, frame.isMirrored(),
                codes == null ? null : () -> codes.read(image, rotation));
        mPacer.onAnalyzed(start, SystemClock.uptimeMillis());
        deliver(findings);
    }

    /**
     * Reads frames from the original camera API's preview callback. It arrives on the main
     * thread, so each frame chosen is looked at on a thread of this class's own, and one chosen
     * while the last is still being looked at is skipped rather than queued behind it.
     */
    @MainThread
    private boolean startPreviewFrames() {
        HandlerThread thread = new HandlerThread("CameraView-FramingAnalysis");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        AtomicBoolean busy = new AtomicBoolean();
        boolean started = mModule.setPreviewFrameListener(
                (nv21, width, height, rotationDegrees, frontFacing) -> {
                    long start = SystemClock.uptimeMillis();
                    if (busy.get() || !mPacer.shouldAnalyze(start)) {
                        return;
                    }
                    busy.set(true);
                    handler.post(() -> {
                        try {
                            onPreviewFrame(nv21, width, height, rotationDegrees, frontFacing,
                                    start);
                        } finally {
                            busy.set(false);
                        }
                    });
                });
        if (!started) {
            thread.quit();
            return false;
        }
        mFrameThread = thread;
        return true;
    }

    /** Looks at a preview callback's frame, which the callback lets this keep. */
    @WorkerThread
    private void onPreviewFrame(@NonNull byte[] nv21, int width, int height,
            int rotationDegrees, boolean frontFacing, long start) {
        if (!mRunning) {
            return;
        }
        CodeReader codes = mCodes;
        // NV21 starts with its brightness plane, a byte per pixel.
        List<Finding> findings = analyze(ByteBuffer.wrap(nv21), width, height, width,
                rotationDegrees, frontFacing,
                codes == null ? null : () -> codes.readNv21(nv21, width, height,
                        rotationDegrees));
        mPacer.onAnalyzed(start, SystemClock.uptimeMillis());
        deliver(findings);
    }

    /** Hands a frame's findings to the main thread, unless analysis has stopped meanwhile. */
    @WorkerThread
    private void deliver(@NonNull List<Finding> findings) {
        mMainHandler.post(() -> {
            if (!mRunning) {
                return;
            }
            refreshGeometry();
            mListener.onAnalyzed(findings);
            mAnalyses.incrementAndGet();
        });
    }

    /** How many frames' findings have been handed over. */
    @VisibleForTesting
    int getAnalysisCount() {
        return mAnalyses.get();
    }

    /** Reads a frame's codes, when asked to. */
    interface Codes {
        @WorkerThread
        @NonNull
        List<Code> read();
    }

    /**
     * What one frame holds, with corners on the view.
     *
     * @param luma the frame's brightness plane, a byte per pixel
     * @param sensorOrientation the clockwise turn, in degrees, that stands the frame upright in
     *     the device's natural orientation
     * @param mirrored whether the frame came from a user-facing lens, shown mirrored
     * @param codes reads the frame's codes, or null when codes aren't looked for
     */
    @VisibleForTesting
    @WorkerThread
    @NonNull
    List<Finding> analyze(@NonNull ByteBuffer luma, int width, int height, int rowStride,
            int sensorOrientation, boolean mirrored, @Nullable Codes codes) {
        SubjectTracking.FrameShape shape =
                new SubjectTracking.FrameShape(width, height, sensorOrientation, mirrored);
        Matrix toView = SubjectTracking.frameToView(shape, mGeometry);
        List<Finding> findings = new ArrayList<>();
        if ((mKinds & Suggestion.DOCUMENT) != 0) {
            DocumentFinder.Document document = mDocuments.find(luma, width, height, rowStride);
            if (document != null) {
                findings.add(new Finding(Suggestion.DOCUMENT, DOCUMENT_KEY,
                        onView(document.corners, toView), document.confidence, null,
                        documentType(document.shape)));
            }
        }
        if ((mKinds & Suggestion.BARCODE) != 0 && codes != null) {
            for (Code found : codes.read()) {
                float[] inFrame = uprightToFrame(found.corners, width, height,
                        sensorOrientation);
                findings.add(new Finding(Suggestion.BARCODE, keyOf(found.barcode),
                        onView(inFrame, toView), 1f, found.barcode,
                        Suggestion.DOCUMENT_NONE));
            }
        }
        return findings.isEmpty() ? Collections.<Finding>emptyList() : findings;
    }

    /** Snapshots the view's size and rotation for the frame thread. */
    @MainThread
    @VisibleForTesting
    void refreshGeometry() {
        mGeometry = new SubjectTracking.Geometry(mView.getWidth(), mView.getHeight(),
                mView.getDisplayRotation());
    }

    /** The public name of what a document's shape makes it. */
    @Suggestion.DocumentType
    private static int documentType(@DocumentFinder.Shape int shape) {
        switch (shape) {
            case DocumentFinder.RECEIPT:
                return Suggestion.DOCUMENT_RECEIPT;
            case DocumentFinder.CARD:
                return Suggestion.DOCUMENT_CARD;
            case DocumentFinder.PAGE:
            default:
                return Suggestion.DOCUMENT_PAGE;
        }
    }

    /** What makes two codes the same code: their format and what they say. */
    @NonNull
    private static String keyOf(@NonNull Barcode barcode) {
        String value = barcode.getRawValue();
        if (value == null) {
            value = barcode.getDisplayValue();
        }
        return barcode.getFormat() + ":" + value;
    }

    /**
     * Points in a frame turned upright, as ML Kit reports them, back in the frame as the camera
     * wrote it.
     *
     * @param rotation the clockwise turn that stood the frame upright
     */
    @VisibleForTesting
    @NonNull
    static float[] uprightToFrame(@NonNull float[] upright, int width, int height,
            int rotation) {
        float[] frame = new float[upright.length];
        for (int i = 0; i < upright.length; i += 2) {
            float x = upright[i];
            float y = upright[i + 1];
            switch (TransformMath.within360(rotation)) {
                case 90:
                    // Upright (x, y) came from (y, height - x).
                    frame[i] = y;
                    frame[i + 1] = height - x;
                    break;
                case 180:
                    frame[i] = width - x;
                    frame[i + 1] = height - y;
                    break;
                case 270:
                    frame[i] = width - y;
                    frame[i + 1] = x;
                    break;
                default:
                    frame[i] = x;
                    frame[i + 1] = y;
                    break;
            }
        }
        return frame;
    }

    /** Corners mapped onto the view, put clockwise from the one nearest the view's top left. */
    @NonNull
    private static float[] onView(@NonNull float[] corners, @NonNull Matrix toView) {
        float[] mapped = corners.clone();
        toView.mapPoints(mapped);
        return clockwiseFromTopLeft(mapped);
    }

    /**
     * Four points, each x then y, clockwise as the screen draws them, from the one nearest the
     * top left. A mirror reverses the order points go round in, so they are sorted afresh.
     */
    @VisibleForTesting
    @NonNull
    static float[] clockwiseFromTopLeft(@NonNull float[] points) {
        float cx = 0;
        float cy = 0;
        for (int i = 0; i < 4; i++) {
            cx += points[i * 2] / 4;
            cy += points[i * 2 + 1] / 4;
        }
        Integer[] order = {0, 1, 2, 3};
        final float mx = cx;
        final float my = cy;
        // With y running down the screen, a growing angle goes clockwise.
        Arrays.sort(order, (a, b) -> Double.compare(
                Math.atan2(points[a * 2 + 1] - my, points[a * 2] - mx),
                Math.atan2(points[b * 2 + 1] - my, points[b * 2] - mx)));
        int first = 0;
        for (int i = 1; i < 4; i++) {
            if (points[order[i] * 2] + points[order[i] * 2 + 1]
                    < points[order[first] * 2] + points[order[first] * 2 + 1]) {
                first = i;
            }
        }
        float[] sorted = new float[8];
        for (int i = 0; i < 4; i++) {
            int at = order[(first + i) % 4];
            sorted[i * 2] = points[at * 2];
            sorted[i * 2 + 1] = points[at * 2 + 1];
        }
        return sorted;
    }

    /** A code read in a frame, as a {@link CodeReader} found it. */
    static final class Code {
        /** What the code says. */
        @NonNull
        final Barcode barcode;

        /** Its corners in the frame turned upright, in order round the code, each x then y. */
        @NonNull
        final float[] corners;

        Code(@NonNull Barcode barcode, @NonNull float[] corners) {
            this.barcode = barcode;
            this.corners = corners;
        }
    }

    /** Something one frame held, with its corners on the view. */
    static final class Finding {
        /** What it is. */
        @Suggestion.Kind
        final int kind;

        /** What makes two findings in different frames the same thing. */
        @NonNull
        final String key;

        /** Its four corners on the view, each x then y, clockwise from the top left. */
        @NonNull
        final float[] corners;

        /** How cleanly it stood out, from 0 to 1. */
        final float confidence;

        /** What a code holds, or null for a document. */
        @Nullable
        final Barcode barcode;

        /** What a document is, or {@link Suggestion#DOCUMENT_NONE} for a code. */
        @Suggestion.DocumentType
        final int documentType;

        Finding(@Suggestion.Kind int kind, @NonNull String key, @NonNull float[] corners,
                float confidence, @Nullable Barcode barcode,
                @Suggestion.DocumentType int documentType) {
            this.kind = kind;
            this.key = key;
            this.corners = corners;
            this.confidence = confidence;
            this.barcode = barcode;
            this.documentType = documentType;
        }
    }
}
