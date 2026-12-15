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

import com.xlythe.view.camera.text.RecognizedText;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Looks at the camera's frames while a shot is framed, for codes, documents and text, and hands
 * what it finds to the main thread with its corners on the view.
 *
 * <p>Frames come as subject tracking's do: from frame analysis on the backends built on
 * camera2, no larger than 640 by 480, and from the preview callback on the original camera API.
 * {@link AnalysisPacer} picks two to five a second to look at, and none while the camera
 * captures; the rest go straight back to the camera. Codes are read by ML Kit, where the app
 * includes it, and documents by the crop's detector, from the frame's brightness.</p>
 *
 * <p>Text is read by ML Kit too, which takes several times as long as a code, so it is read
 * less often: off a page in view, or anywhere when text is all that's looked for, at most once
 * a second, and on a slower device less often still, so that reading it takes no more than a
 * tenth of the time. Its time counts towards the frame's, which the pacer paces as any other.
 * Between reads, the text last read on a page moves with the page.</p>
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

    /** What text's findings are told apart by: the text in view, or on the page, is one. */
    private static final String TEXT_KEY = "text";

    /** The shortest wait between two reads of text. */
    @VisibleForTesting
    static final long MIN_TEXT_INTERVAL_MILLIS = 1000;

    /** How many times its own length a read of text waits before the next. */
    @VisibleForTesting
    static final int INTERVALS_PER_TEXT_READ = 10;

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

    /** Reads text out of frames: ML Kit's {@link FramingText}, or a test's. */
    interface TextReader {
        /**
         * The text in a camera frame, with corners in the frame turned upright, or null where it
         * could not be read.
         */
        @RequiresApi(19)
        @WorkerThread
        @Nullable
        RecognizedText read(@NonNull Image image, int rotationDegrees);

        /**
         * The text in an NV21 preview frame, with corners in the frame turned upright, or null
         * where it could not be read.
         */
        @WorkerThread
        @Nullable
        RecognizedText readNv21(@NonNull byte[] nv21, int width, int height,
                int rotationDegrees);

        /** Lets the reader's model go. */
        @AnyThread
        void close();
    }

    /** The view findings are mapped onto. */
    private final CameraView mView;

    /** The backend that supplies the frames. */
    private final ICameraModule mModule;

    /**
     * What to look for: any of {@link Suggestion#BARCODE}, {@link Suggestion#DOCUMENT} and
     * {@link Suggestion#TEXT}.
     */
    @Suggestion.Kind
    private final int mKinds;

    /** Hears each frame's findings. */
    private final Listener mListener;

    /** Reads codes, or null when codes aren't looked for or can't be read here. */
    @Nullable
    private final CodeReader mCodes;

    /** Reads text, or null when text isn't looked for or can't be read here. */
    @Nullable
    private final TextReader mTexts;

    /** Finds documents. Frame thread only. */
    private final DocumentFinder mDocuments = new DocumentFinder();

    /** When text may next be read, on {@link SystemClock#uptimeMillis()}. Frame thread only. */
    private long mNextTextMillis;

    /**
     * The text last read, on the view, carried from frame to frame until the next read. Null when
     * none is. Frame thread only.
     */
    @Nullable
    private RecognizedText mLastText;

    /** The Wi-Fi network {@link #mLastText} names, or null. Frame thread only. */
    @Nullable
    private WifiNetwork mLastWifi;

    /**
     * The corners on the view of the page {@link #mLastText} was read off, from which it is
     * carried to where the page is now; null for text read off no page. Frame thread only.
     */
    @Nullable
    private float[] mLastTextPage;

    /**
     * How many frames in a row have missed the page {@link #mLastText} was read off. Frame
     * thread only.
     */
    private int mPageMisses;

    /** Whether the text last read is to be forgotten before the next frame is looked at. */
    private volatile boolean mForgetText;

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
        this(view, module, kinds, codes, null, listener);
    }

    FramingAnalysis(@NonNull CameraView view, @NonNull ICameraModule module,
            @Suggestion.Kind int kinds, @Nullable CodeReader codes, @Nullable TextReader texts,
            @NonNull Listener listener) {
        mView = view;
        mModule = module;
        mKinds = kinds;
        mCodes = codes;
        mTexts = texts;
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

    /**
     * Stops looking at frames, and lets the readers go. Findings in flight are dropped. Returns
     * at once: a frame stream's readers go on the release thread once the frame being read, if
     * any, is done.
     */
    @MainThread
    void stop() {
        if (!mRunning) {
            return;
        }
        mRunning = false;
        HandlerThread thread = mFrameThread;
        mFrameThread = null;
        if (thread != null) {
            mModule.setPreviewFrameListener(null);
            thread.quit();
        }
        FrameStream stream = mFrameStream;
        mFrameStream = null;
        if (stream != null) {
            // Not close(), which waits for the stream's thread: that thread gives the camera's
            // surface back through the main thread as it ends, so a wait here only runs out.
            stream.closeThenRelease(this::closeReaders);
        } else {
            closeReaders();
        }
    }

    /** Lets the code and text readers go. */
    @AnyThread
    private void closeReaders() {
        if (mCodes != null) {
            mCodes.close();
        }
        if (mTexts != null) {
            mTexts.close();
        }
    }

    /**
     * Forgets the text last read, so none is carried onto what the camera sees next, as when the
     * lens changes.
     */
    @AnyThread
    void forgetText() {
        mForgetText = true;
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
        // A frame without an image, as the old camera API's below API 23, is read as NV21.
        Image image = frame.hasImage() ? frame.getImage() : null;
        FrameStream.Plane luma = frame.getPlanes()[0];
        CodeReader codes = mCodes;
        TextReader texts = mTexts;
        int rotation = frame.getRotationDegrees();
        int width = frame.getWidth();
        int height = frame.getHeight();
        byte[] nv21 = image == null && (codes != null || texts != null)
                ? UprightFrames.toNv21(frame, 0) : null;
        List<Finding> findings = analyze(luma.getBuffer(), width, height,
                luma.getRowStride(), rotation, frame.isMirrored(),
                codes == null ? null : () -> image != null ? codes.read(image, rotation)
                        : codes.readNv21(nv21, width, height, rotation),
                texts == null ? null : () -> image != null ? texts.read(image, rotation)
                        : texts.readNv21(nv21, width, height, rotation));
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
                (nv21, width, height, rotationDegrees, frontFacing, release) -> {
                    long start = SystemClock.uptimeMillis();
                    if (busy.get() || !mPacer.shouldAnalyze(start)) {
                        release.run();
                        return;
                    }
                    busy.set(true);
                    boolean posted = handler.post(() -> {
                        try {
                            onPreviewFrame(nv21, width, height, rotationDegrees, frontFacing,
                                    start);
                        } finally {
                            busy.set(false);
                            release.run();
                        }
                    });
                    if (!posted) {
                        // The thread has quit: analysis stopped.
                        busy.set(false);
                        release.run();
                    }
                });
        if (!started) {
            thread.quit();
            return false;
        }
        mFrameThread = thread;
        return true;
    }

    /** Looks at a preview callback's frame, which the callback lets this read until it returns. */
    @WorkerThread
    private void onPreviewFrame(@NonNull byte[] nv21, int width, int height,
            int rotationDegrees, boolean frontFacing, long start) {
        if (!mRunning) {
            return;
        }
        CodeReader codes = mCodes;
        TextReader texts = mTexts;
        // NV21 starts with its brightness plane, a byte per pixel.
        List<Finding> findings = analyze(ByteBuffer.wrap(nv21), width, height, width,
                rotationDegrees, frontFacing,
                codes == null ? null : () -> codes.readNv21(nv21, width, height,
                        rotationDegrees),
                texts == null ? null : () -> texts.readNv21(nv21, width, height,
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

    /** Reads a frame's text, when asked to. */
    interface Texts {
        /**
         * The frame's text, with corners in the frame turned upright, or null where it could not
         * be read.
         */
        @WorkerThread
        @Nullable
        RecognizedText read();
    }

    /** What one frame holds, with corners on the view, reading no text. */
    @VisibleForTesting
    @WorkerThread
    @NonNull
    List<Finding> analyze(@NonNull ByteBuffer luma, int width, int height, int rowStride,
            int sensorOrientation, boolean mirrored, @Nullable Codes codes) {
        return analyze(luma, width, height, rowStride, sensorOrientation, mirrored, codes, null);
    }

    /**
     * What one frame holds, with corners on the view.
     *
     * @param luma the frame's brightness plane, a byte per pixel
     * @param sensorOrientation the clockwise turn, in degrees, that stands the frame upright in
     *     the device's natural orientation
     * @param mirrored whether the frame came from a user-facing lens, shown mirrored
     * @param codes reads the frame's codes, or null when codes aren't looked for
     * @param texts reads the frame's text, or null when text isn't looked for
     */
    @VisibleForTesting
    @WorkerThread
    @NonNull
    List<Finding> analyze(@NonNull ByteBuffer luma, int width, int height, int rowStride,
            int sensorOrientation, boolean mirrored, @Nullable Codes codes,
            @Nullable Texts texts) {
        SubjectTracking.FrameShape shape =
                new SubjectTracking.FrameShape(width, height, sensorOrientation, mirrored);
        Matrix toView = SubjectTracking.frameToView(shape, mGeometry);
        List<Finding> findings = new ArrayList<>();
        if (mForgetText) {
            mForgetText = false;
            forgetLastText();
        }
        boolean readsText = (mKinds & Suggestion.TEXT) != 0 && texts != null;
        // Text looked for alone is read wherever it is. Beside anything else it is read only off
        // a page, which is looked for then whether documents are offered or not.
        boolean textAnywhere = mKinds == Suggestion.TEXT;
        float[] page = null;
        @Suggestion.DocumentType int pageType = Suggestion.DOCUMENT_NONE;
        if ((mKinds & Suggestion.DOCUMENT) != 0 || (readsText && !textAnywhere)) {
            DocumentFinder.Document document = mDocuments.find(luma, width, height, rowStride);
            if (document != null) {
                page = onView(document.corners, toView);
                pageType = documentType(document.shape);
                if ((mKinds & Suggestion.DOCUMENT) != 0) {
                    findings.add(new Finding(Suggestion.DOCUMENT, DOCUMENT_KEY, page,
                            document.confidence, null, pageType));
                }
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
        if (readsText) {
            Finding text = text(texts, textAnywhere, page, pageType, width, height,
                    sensorOrientation, toView);
            if (text != null) {
                findings.add(text);
            }
        }
        return findings.isEmpty() ? Collections.<Finding>emptyList() : findings;
    }

    /**
     * A frame's text: read afresh where a read is due and there is somewhere to read it, and
     * otherwise the text last read, carried to where its page is now. Null for none.
     *
     * @param anywhere whether text is read wherever it is, rather than only off a page
     * @param page the page in view, its corners on the view, or null for none
     * @param pageType what shape of document the page is
     * @param rotation the clockwise turn that stands the frame upright
     */
    @WorkerThread
    @Nullable
    private Finding text(@NonNull Texts texts, boolean anywhere, @Nullable float[] page,
            @Suggestion.DocumentType int pageType, int width, int height, int rotation,
            @NonNull Matrix toView) {
        long start = SystemClock.uptimeMillis();
        // A capture that began while codes and pages were being looked at holds the read off
        // too: it is the slowest part, a tenth of a second or more on a phone.
        if ((anywhere || page != null) && start >= mNextTextMillis && !mPacer.isHeld(start)) {
            RecognizedText upright = texts.read();
            long took = SystemClock.uptimeMillis() - start;
            mNextTextMillis = start
                    + Math.max(MIN_TEXT_INTERVAL_MILLIS, took * INTERVALS_PER_TEXT_READ);
            // One that couldn't be read leaves the text last read in place.
            if (upright != null) {
                Matrix uprightToView = uprightToFrame(width, height, rotation);
                uprightToView.postConcat(toView);
                RecognizedText read = upright.transform(uprightToView);
                if (page != null) {
                    read = within(read, page);
                }
                if (read.isEmpty()) {
                    forgetLastText();
                    return null;
                }
                mLastText = read;
                mLastWifi = WifiNetwork.find(read);
                mLastTextPage = page;
                mPageMisses = 0;
                return textFinding(read, mLastWifi, pageType, true);
            }
        }
        RecognizedText last = mLastText;
        if (last == null) {
            return null;
        }
        float[] readOn = mLastTextPage;
        if (readOn == null) {
            // Text read wherever it was stays where it was read until the next read.
            return textFinding(last, mLastWifi, Suggestion.DOCUMENT_NONE, false);
        }
        if (page == null) {
            // The page has gone, and its text with it, unless it is back in a frame or two.
            if (++mPageMisses >= SuggestionTracker.MISSES_TO_FORGET) {
                forgetLastText();
            }
            return null;
        }
        mPageMisses = 0;
        return textFinding(last.transform(follow(readOn, page)), mLastWifi, pageType, false);
    }

    /** Forgets the text last read, so that none is carried until the next read. */
    @WorkerThread
    private void forgetLastText() {
        mLastText = null;
        mLastWifi = null;
        mLastTextPage = null;
        mPageMisses = 0;
    }

    /**
     * Text's finding: one for all of it, its corners a box round every block, turned the way the
     * text runs.
     *
     * @param fresh whether it was read in this frame, rather than carried from an earlier one
     */
    @NonNull
    private static Finding textFinding(@NonNull RecognizedText text, @Nullable WifiNetwork wifi,
            @Suggestion.DocumentType int documentType, boolean fresh) {
        float confidence = 0;
        for (RecognizedText.Block block : text.getBlocks()) {
            confidence += block.getConfidence() / text.getBlocks().size();
        }
        return new Finding(Suggestion.TEXT, TEXT_KEY, clockwiseFromTopLeft(textBounds(text)),
                Math.max(0f, Math.min(1f, confidence)), null, documentType, text, wifi, fresh);
    }

    /**
     * The smallest box round every block of text, turned the way the first block's text runs,
     * its corners each x then y.
     */
    @VisibleForTesting
    @NonNull
    static float[] textBounds(@NonNull RecognizedText text) {
        float[] first = text.getBlocks().get(0).getCornerPoints();
        double angle = Math.atan2(first[3] - first[1], first[2] - first[0]);
        float cos = (float) Math.cos(angle);
        float sin = (float) Math.sin(angle);
        float minAlong = Float.MAX_VALUE;
        float maxAlong = -Float.MAX_VALUE;
        float minAcross = Float.MAX_VALUE;
        float maxAcross = -Float.MAX_VALUE;
        for (RecognizedText.Block block : text.getBlocks()) {
            float[] corners = block.getCornerPoints();
            for (int i = 0; i < 8; i += 2) {
                // Into the text's own axes: along its lines, and down across them.
                float along = corners[i] * cos + corners[i + 1] * sin;
                float across = corners[i + 1] * cos - corners[i] * sin;
                minAlong = Math.min(minAlong, along);
                maxAlong = Math.max(maxAlong, along);
                minAcross = Math.min(minAcross, across);
                maxAcross = Math.max(maxAcross, across);
            }
        }
        float[] box = {minAlong, minAcross, maxAlong, minAcross, maxAlong, maxAcross,
                minAlong, maxAcross};
        for (int i = 0; i < 8; i += 2) {
            float along = box[i];
            float across = box[i + 1];
            box[i] = along * cos - across * sin;
            box[i + 1] = along * sin + across * cos;
        }
        return box;
    }

    /** The blocks of text whose middles are on the page, leaving out what's beside it. */
    @NonNull
    private static RecognizedText within(@NonNull RecognizedText text, @NonNull float[] page) {
        List<RecognizedText.Block> kept = new ArrayList<>();
        for (RecognizedText.Block block : text.getBlocks()) {
            float[] corners = block.getCornerPoints();
            float x = (corners[0] + corners[2] + corners[4] + corners[6]) / 4;
            float y = (corners[1] + corners[3] + corners[5] + corners[7]) / 4;
            if (inside(page, x, y)) {
                kept.add(block);
            }
        }
        return kept.size() == text.getBlocks().size() ? text : new RecognizedText(kept);
    }

    /** Whether a point is inside a convex quadrilateral, whichever way its corners go round. */
    @VisibleForTesting
    static boolean inside(@NonNull float[] quad, float x, float y) {
        boolean anyLeft = false;
        boolean anyRight = false;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            float cross = (quad[j * 2] - quad[i * 2]) * (y - quad[i * 2 + 1])
                    - (quad[j * 2 + 1] - quad[i * 2 + 1]) * (x - quad[i * 2]);
            anyLeft |= cross < 0;
            anyRight |= cross > 0;
        }
        return !(anyLeft && anyRight);
    }

    /**
     * The map that carries what was on a page where it was to where it is now: the affine map
     * that takes its corners nearest their new places, by least squares. Its corners are matched
     * up by whichever turn of them moves them least, since the one counted first changes as a
     * page turns past an eighth of a turn.
     */
    @VisibleForTesting
    @NonNull
    static Matrix follow(@NonNull float[] from, @NonNull float[] to) {
        int shift = 0;
        double nearest = Double.MAX_VALUE;
        for (int k = 0; k < 4; k++) {
            double moved = 0;
            for (int i = 0; i < 4; i++) {
                int j = (i + k) % 4;
                moved += Math.hypot(to[j * 2] - from[i * 2], to[j * 2 + 1] - from[i * 2 + 1]);
            }
            if (moved < nearest) {
                nearest = moved;
                shift = k;
            }
        }
        // The normal equations of x' = a x + b y + c, and of y' = d x + e y + f, which share
        // their left side.
        double sxx = 0;
        double sxy = 0;
        double syy = 0;
        double sx = 0;
        double sy = 0;
        double[] sumsX = new double[3];
        double[] sumsY = new double[3];
        for (int i = 0; i < 4; i++) {
            int j = (i + shift) % 4;
            double x = from[i * 2];
            double y = from[i * 2 + 1];
            double u = to[j * 2];
            double v = to[j * 2 + 1];
            sxx += x * x;
            sxy += x * y;
            syy += y * y;
            sx += x;
            sy += y;
            sumsX[0] += x * u;
            sumsX[1] += y * u;
            sumsX[2] += u;
            sumsY[0] += x * v;
            sumsY[1] += y * v;
            sumsY[2] += v;
        }
        double[][] normal = {{sxx, sxy, sx}, {sxy, syy, sy}, {sx, sy, 4}};
        double[] rowX = solve(normal, sumsX);
        double[] rowY = solve(normal, sumsY);
        Matrix matrix = new Matrix();
        if (rowX == null || rowY == null) {
            // Corners all in a line are no page; what was on it stays put.
            return matrix;
        }
        matrix.setValues(new float[] {(float) rowX[0], (float) rowX[1], (float) rowX[2],
                (float) rowY[0], (float) rowY[1], (float) rowY[2], 0, 0, 1});
        return matrix;
    }

    /** Solves three linear equations by Cramer's rule, or returns null where they don't settle. */
    @Nullable
    private static double[] solve(@NonNull double[][] a, @NonNull double[] b) {
        double det = det(a[0][0], a[0][1], a[0][2], a[1][0], a[1][1], a[1][2],
                a[2][0], a[2][1], a[2][2]);
        if (Math.abs(det) < 1e-9) {
            return null;
        }
        double[] x = new double[3];
        for (int column = 0; column < 3; column++) {
            double[][] m = {a[0].clone(), a[1].clone(), a[2].clone()};
            for (int row = 0; row < 3; row++) {
                m[row][column] = b[row];
            }
            x[column] = det(m[0][0], m[0][1], m[0][2], m[1][0], m[1][1], m[1][2],
                    m[2][0], m[2][1], m[2][2]) / det;
        }
        return x;
    }

    /** The determinant of a 3 by 3 matrix, row by row. */
    private static double det(double a, double b, double c, double d, double e, double f,
            double g, double h, double i) {
        return a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g);
    }

    /**
     * The map from a frame turned upright, as ML Kit reports what it reads, back to the frame as
     * the camera wrote it: {@link #uprightToFrame(float[], int, int, int)} as a matrix.
     *
     * @param rotation the clockwise turn that stood the frame upright
     */
    @VisibleForTesting
    @NonNull
    static Matrix uprightToFrame(int width, int height, int rotation) {
        Matrix matrix = new Matrix();
        switch (TransformMath.within360(rotation)) {
            case 90:
                // Upright (x, y) came from (y, height - x).
                matrix.setValues(new float[] {0, 1, 0, -1, 0, height, 0, 0, 1});
                break;
            case 180:
                matrix.setValues(new float[] {-1, 0, width, 0, -1, height, 0, 0, 1});
                break;
            case 270:
                matrix.setValues(new float[] {0, -1, width, 1, 0, 0, 0, 0, 1});
                break;
            default:
                break;
        }
        return matrix;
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

        /** What a code holds, or null for anything else. */
        @Nullable
        final Barcode barcode;

        /**
         * What a document is, or the one text was read off, or
         * {@link Suggestion#DOCUMENT_NONE}.
         */
        @Suggestion.DocumentType
        final int documentType;

        /** What text reads, its corners on the view, or null for anything else. */
        @Nullable
        final RecognizedText text;

        /** The Wi-Fi network text names, or null. */
        @Nullable
        final WifiNetwork wifi;

        /**
         * Whether text was read in this frame, rather than carried from an earlier read. True
         * for anything else, which each frame finds afresh.
         */
        final boolean fresh;

        Finding(@Suggestion.Kind int kind, @NonNull String key, @NonNull float[] corners,
                float confidence, @Nullable Barcode barcode,
                @Suggestion.DocumentType int documentType) {
            this(kind, key, corners, confidence, barcode, documentType, null, null, true);
        }

        Finding(@Suggestion.Kind int kind, @NonNull String key, @NonNull float[] corners,
                float confidence, @Nullable Barcode barcode,
                @Suggestion.DocumentType int documentType, @Nullable RecognizedText text,
                @Nullable WifiNetwork wifi, boolean fresh) {
            this.kind = kind;
            this.key = key;
            this.corners = corners;
            this.confidence = confidence;
            this.barcode = barcode;
            this.documentType = documentType;
            this.text = text;
            this.wifi = wifi;
            this.fresh = fresh;
        }
    }
}
