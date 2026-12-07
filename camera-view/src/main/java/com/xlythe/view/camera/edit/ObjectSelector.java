package com.xlythe.view.camera.edit;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.segmentation.Segmentation;
import com.google.mlkit.vision.segmentation.SegmentationMask;
import com.google.mlkit.vision.segmentation.Segmenter;
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions;

import com.xlythe.view.camera.MediaPipeModels;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;

/**
 * Picks an object out of a picture, where the user taps it or draws a loop around it, and hands
 * back its mask and its cutout as a {@link Selection}. {@link SelectionView} is the overlay that
 * hears the tap or the loop.
 *
 * <p>The objects are the subjects the library's segmenter finds, the same ML Kit selfie
 * segmentation that replaces a background: people, each one separately where they stand apart. A
 * tap takes the one under it, or the nearest within reach of a finger. A loop takes those mostly
 * inside it, whole, so a loose circle around someone takes all of them; a loop with no one inside
 * cuts out exactly what it encloses, which is how anything else in the picture is selected.</p>
 *
 * <p>The picture is segmented once, on the first selection, so each later one costs only the
 * geometry. Both block, so call them off the main thread. The full build includes the segmenter;
 * on the core build the app adds {@code com.google.mlkit:segmentation-selfie}, and
 * {@link #isAvailable()} says whether it is there.</p>
 *
 * <p>Built with a {@link Context}, it selects any object, not only people, where the app adds
 * MediaPipe's interactive segmenter: {@code com.google.mediapipe:tasks-vision}, and Google's
 * {@code interactive_segmentation.task} model, in the app's assets under
 * {@link #DEFAULT_MODEL_ASSET} or in a file. The model segments whatever is under the tap, or at
 * the middle of the loop, so each selection runs it again. Without MediaPipe or the model it
 * selects people, as above.</p>
 *
 * <p>The model is a task bundle holding an encoder and a decoder,
 * {@code interactive_segmentation_encoder.int8.tflite} and
 * {@code interactive_segmentation_decoder.int8.tflite}, and works with tasks-vision 1.2.3 and
 * later. A single model such as {@code magic_touch.tflite}, under that name or any other, is not
 * one: it is logged as an error and people are selected.</p>
 *
 * <p>Where the app adds ML Kit's subject segmentation,
 * {@code com.google.android.gms:play-services-mlkit-subject-segmentation}, on API 24 and up,
 * the subjects are every foreground subject rather than people alone: pets, things and people,
 * each apart from the others even where they touch. {@link #selectSubjects()} takes them all
 * with no tap or loop, for an app that offers to pick a subject. Google Play services downloads
 * its model; until it has, the selfie segmenter stands in.</p>
 */
@RequiresApi(21)
public final class ObjectSelector implements Closeable {
    /** Log tag shared with CameraView. */
    private static final String TAG = "CameraView";

    /** Loaded to learn whether ML Kit's segmenter is on the classpath. */
    private static final String ML_KIT_CLASS =
            "com.google.mlkit.vision.segmentation.Segmentation";

    /** Loaded to learn whether ML Kit's subject segmentation is on the classpath. */
    private static final String ML_KIT_SUBJECT_CLASS =
            "com.google.mlkit.vision.segmentation.subject.SubjectSegmentation";

    /** Where the interactive segmenter's model is looked for in the app's assets. */
    public static final String DEFAULT_MODEL_ASSET = "interactive_segmentation.task";

    /** The longest side of the picture the interactive segmenter is given. */
    private static final int MAX_INTERACTIVE_SIDE = 1024;

    /**
     * TensorFlow Lite's file identifier, which a single model carries at {@link
     * #TFLITE_IDENTIFIER_OFFSET}, after its flatbuffer's root offset. A task bundle is a zip.
     */
    private static final byte[] TFLITE_IDENTIFIER = {'T', 'F', 'L', '3'};

    /** Where {@link #TFLITE_IDENTIFIER} sits in a single model. */
    private static final int TFLITE_IDENTIFIER_OFFSET = 4;

    /**
     * Logged for a single model where the task bundle belongs. MediaPipe's own message for it
     * suggests its legacy segmenter, which segments nothing with such a model, so this says what
     * to ship.
     */
    @VisibleForTesting
    static final String SINGLE_MODEL = "The interactive segmenter's model is a single TensorFlow"
            + " Lite model, such as magic_touch.tflite, not a task bundle. It needs"
            + " interactive_segmentation.task, which holds an encoder and a decoder. Selecting"
            + " people instead";

    /**
     * Finds the object at a point of a picture, which a test stands in for. MediaPipe's
     * interactive segmenter, outside tests.
     */
    @VisibleForTesting
    interface PointSource extends Closeable {
        /**
         * Segments the object at a point.
         *
         * @param x the point, as a fraction of the picture's width
         * @param y the point, as a fraction of the picture's height
         * @return the object's confidence, a grid stretched over the whole picture
         */
        @WorkerThread
        @NonNull
        Grid segmentAt(@NonNull Bitmap picture, float x, float y) throws IOException;

        @Override
        void close();
    }

    /** Finds the subjects in a picture, which a test stands in for. */
    @VisibleForTesting
    interface MaskSource extends Closeable {
        /**
         * Segments a picture.
         *
         * @return the subject's confidence, a grid stretched over the whole picture
         */
        @WorkerThread
        @NonNull
        Grid segment(@NonNull Bitmap picture) throws IOException;

        @Override
        void close();
    }

    /** A grid of confidences from 0, the background, to 1, the subject, row major. */
    @VisibleForTesting
    static final class Grid {
        /** One confidence a cell, row major. */
        final float[] confidence;
        /**
         * Which object each cell belongs to, from 1, with 0 for the background; or null where
         * the segmenter can't tell objects apart and touching cells are taken as one.
         */
        @Nullable final int[] labels;
        /** The grid's width in cells. */
        final int width;
        /** The grid's height in cells. */
        final int height;

        Grid(@NonNull float[] confidence, int width, int height) {
            this(confidence, null, width, height);
        }

        Grid(@NonNull float[] confidence, @Nullable int[] labels, int width, int height) {
            if (confidence.length != width * height || width <= 0 || height <= 0
                    || (labels != null && labels.length != confidence.length)) {
                throw new IllegalArgumentException(
                        "A " + width + "x" + height + " grid needs that many confidences");
            }
            this.confidence = confidence;
            this.labels = labels;
            this.width = width;
            this.height = height;
        }
    }

    /** The picture the objects are picked from. */
    private final Bitmap mPicture;
    /**
     * Segments it for its subjects. Made with the selector, except where {@link #mPointSource}
     * picks out each object, when {@link #selectSubjects()} makes it. Guarded by this.
     */
    @Nullable
    private MaskSource mSource;
    /** Segments the object at each selection's point, or null to select people. */
    @Nullable
    private final PointSource mPointSource;
    /**
     * The picture as the interactive segmenter is given it, made by the first selection and no
     * longer than {@link #MAX_INTERACTIVE_SIDE}. Guarded by this.
     */
    @Nullable
    private Bitmap mInteractivePicture;
    /** The picture's segmentation, made by the first selection. Guarded by this. */
    @Nullable
    private Grid mGrid;
    /** The objects in {@link #mGrid}, labelled, made alongside it. Guarded by this. */
    @Nullable
    private int[] mLabels;

    /**
     * @param picture the picture, which has to stay unrecycled until this is closed
     * @throws IllegalStateException if the segmenter is missing; see {@link #isAvailable()}
     */
    public ObjectSelector(@NonNull Bitmap picture) {
        this(picture, newMaskSource());
    }

    /**
     * Selects any object, through MediaPipe's interactive segmenter and the model in the app's
     * assets under {@link #DEFAULT_MODEL_ASSET}; people only, as {@link #ObjectSelector(Bitmap)}
     * does, where MediaPipe or the model is missing.
     *
     * @param picture the picture, which has to stay unrecycled until this is closed
     * @throws IllegalStateException if neither segmenter is there; see {@link #isAvailable()}
     */
    public ObjectSelector(@NonNull Context context, @NonNull Bitmap picture) {
        this(picture, newPointSource(context, null));
    }

    /**
     * Selects any object, through MediaPipe's interactive segmenter and a model the app
     * downloaded; people only where MediaPipe or the model is missing.
     *
     * @param picture the picture, which has to stay unrecycled until this is closed
     * @throws IllegalStateException if neither segmenter is there; see {@link #isAvailable()}
     */
    public ObjectSelector(@NonNull Context context, @NonNull Bitmap picture,
            @NonNull File model) {
        this(picture, newPointSource(context, model));
    }

    /** Selects with the interactive segmenter when there is one, and people otherwise. */
    @VisibleForTesting
    ObjectSelector(@NonNull Bitmap picture, @Nullable PointSource pointSource) {
        mPicture = picture;
        mPointSource = pointSource;
        mSource = pointSource == null ? newMaskSource() : null;
    }

    /** Selects with both: each object through the point source, the subjects through the mask. */
    @VisibleForTesting
    ObjectSelector(@NonNull Bitmap picture, @NonNull PointSource pointSource,
            @NonNull MaskSource source) {
        mPicture = picture;
        mPointSource = pointSource;
        mSource = source;
    }

    @VisibleForTesting
    ObjectSelector(@NonNull Bitmap picture, @NonNull MaskSource source) {
        mPicture = picture;
        mSource = source;
        mPointSource = null;
    }

    /**
     * Whether MediaPipe's interactive segmenter is in this app, on a device it runs on, so a
     * selector built with a {@link Context} selects any object rather than people. The model is
     * the app's too, and is read when the selector is built.
     */
    public static boolean isInteractiveAvailable() {
        return MediaPipeModels.isAvailable(MediaPipeInteractiveSegmenter.MEDIAPIPE_CLASS);
    }

    /**
     * Whether a segmenter that finds subjects is in this app: ML Kit's selfie segmentation, or
     * its subject segmentation on API 24 and up.
     *
     * <p>Checked by name and without initializing the class, so a missing dependency is a false
     * here rather than a NoClassDefFoundError out of the constructor.</p>
     */
    public static boolean isAvailable() {
        return isSelfieAvailable() || isSubjectSegmentationAvailable();
    }

    /** Whether ML Kit's selfie segmentation is in this app. */
    private static boolean isSelfieAvailable() {
        return isPresent(ML_KIT_CLASS);
    }

    /** Whether ML Kit's subject segmentation is in this app, on a release it runs on. */
    @VisibleForTesting
    static boolean isSubjectSegmentationAvailable() {
        return Build.VERSION.SDK_INT >= 24 && isPresent(ML_KIT_SUBJECT_CLASS);
    }

    /** Whether a class is on the classpath, without initializing it. */
    private static boolean isPresent(@NonNull String name) {
        try {
            Class.forName(name, false, ObjectSelector.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError error) {
            return false;
        }
    }

    /**
     * Picks the object a tap lands on, or the nearest within reach of a finger.
     *
     * @param x where the tap landed, in the picture's pixels
     * @param y where the tap landed, in the picture's pixels
     * @return the object, or null where there is none near the tap or the picture could not be
     *     segmented
     */
    @WorkerThread
    @Nullable
    public synchronized Selection selectAt(float x, float y) {
        if (mPointSource != null) {
            return selectInteractively(x, y, null);
        }
        if (!segment()) {
            return null;
        }
        Grid grid = mGrid;
        int label = SelectionMath.objectAt(mLabels, grid.width, grid.height,
                x * grid.width / mPicture.getWidth(), y * grid.height / mPicture.getHeight());
        if (label == 0) {
            return null;
        }
        return select(SelectionMath.pictureMask(grid.confidence, mLabels, grid.width,
                grid.height, null, label, mPicture.getWidth(), mPicture.getHeight()), true);
    }

    /**
     * Picks every subject in the picture at once, with no tap or loop: the foreground subjects
     * ML Kit's subject segmentation finds where the app has it, or the people the selfie
     * segmenter finds. An app that offers to pick a subject shows these, then picks the one the
     * user taps with {@link #selectAt}.
     *
     * <p>The picture is segmented once for this and for every tap or loop that isn't left to
     * MediaPipe's interactive segmenter.</p>
     *
     * @return every subject as one selection, or null where there is none or the picture could
     *     not be segmented
     */
    @WorkerThread
    @Nullable
    public synchronized Selection selectSubjects() {
        if (mSource == null && mPointSource != null && isAvailable()) {
            try {
                mSource = newMaskSource();
            } catch (IllegalStateException error) {
                Log.w(TAG, "No segmenter to find the subjects with", error);
            }
        }
        if (!segment()) {
            return null;
        }
        Grid grid = mGrid;
        int count = 0;
        for (int label : mLabels) {
            count = Math.max(count, label);
        }
        if (count == 0) {
            return null;
        }
        boolean[] taken = new boolean[count + 1];
        for (int label = 1; label <= count; label++) {
            taken[label] = true;
        }
        return select(SelectionMath.pictureMask(grid.confidence, mLabels, grid.width,
                grid.height, taken, 0, mPicture.getWidth(), mPicture.getHeight()), true);
    }

    /**
     * Picks the objects a loop is drawn around, or, with none inside it, what it encloses.
     *
     * @param loop the loop's points, x then y, in the picture's pixels; it closes from the last
     *     back to the first
     * @return the selection, or null for a loop of fewer than three points, one that encloses
     *     nothing, or a picture that could not be segmented
     */
    @WorkerThread
    @Nullable
    public synchronized Selection selectWithin(@NonNull float[] loop) {
        if (loop.length < 6) {
            return null;
        }
        if (mPointSource != null) {
            float[] centre = SelectionMath.centroid(loop);
            Selection selection = selectInteractively(centre[0], centre[1], loop);
            return selection != null ? selection : selectEnclosed(loop);
        }
        if (!segment()) {
            return null;
        }
        Grid grid = mGrid;
        float[] inGrid = new float[loop.length - loop.length % 2];
        for (int i = 0; i < inGrid.length; i += 2) {
            inGrid[i] = loop[i] * grid.width / mPicture.getWidth();
            inGrid[i + 1] = loop[i + 1] * grid.height / mPicture.getHeight();
        }
        boolean[] taken = SelectionMath.objectsWithin(mLabels, grid.width, grid.height, inGrid);
        if (SelectionMath.anyTaken(taken)) {
            return select(SelectionMath.pictureMask(grid.confidence, mLabels, grid.width,
                    grid.height, taken, 0, mPicture.getWidth(), mPicture.getHeight()), true);
        }
        return selectEnclosed(loop);
    }

    /**
     * Picks the object the interactive segmenter finds at a point: the one under it, or for a
     * loop, the objects it finds mostly inside the loop.
     *
     * @param x the point, in the picture's pixels
     * @param y the point, in the picture's pixels
     * @param loop the loop the point is the middle of, or null for a tap
     * @return the selection, or null where it finds nothing there
     */
    @WorkerThread
    @Nullable
    private Selection selectInteractively(float x, float y, @Nullable float[] loop) {
        Grid grid;
        try {
            grid = mPointSource.segmentAt(interactivePicture(), x / mPicture.getWidth(),
                    y / mPicture.getHeight());
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "The picture could not be segmented", error);
            return null;
        }
        int[] labels = SelectionMath.label(grid.confidence, grid.width, grid.height);
        if (loop == null) {
            int label = SelectionMath.objectAt(labels, grid.width, grid.height,
                    x * grid.width / mPicture.getWidth(), y * grid.height / mPicture.getHeight());
            if (label == 0) {
                return null;
            }
            return select(SelectionMath.pictureMask(grid.confidence, labels, grid.width,
                    grid.height, null, label, mPicture.getWidth(), mPicture.getHeight()), true);
        }
        float[] inGrid = new float[loop.length - loop.length % 2];
        for (int i = 0; i < inGrid.length; i += 2) {
            inGrid[i] = loop[i] * grid.width / mPicture.getWidth();
            inGrid[i + 1] = loop[i + 1] * grid.height / mPicture.getHeight();
        }
        boolean[] taken = SelectionMath.objectsWithin(labels, grid.width, grid.height, inGrid);
        if (!SelectionMath.anyTaken(taken)) {
            return null;
        }
        return select(SelectionMath.pictureMask(grid.confidence, labels, grid.width,
                grid.height, taken, 0, mPicture.getWidth(), mPicture.getHeight()), true);
    }

    /** The picture no longer than the interactive segmenter needs, made once. */
    @NonNull
    private Bitmap interactivePicture() {
        if (mInteractivePicture == null) {
            Bitmap readable = readablePicture();
            int longer = Math.max(readable.getWidth(), readable.getHeight());
            if (longer <= MAX_INTERACTIVE_SIDE) {
                mInteractivePicture = readable;
            } else {
                float scale = (float) MAX_INTERACTIVE_SIDE / longer;
                mInteractivePicture = Bitmap.createScaledBitmap(readable,
                        Math.max(1, Math.round(readable.getWidth() * scale)),
                        Math.max(1, Math.round(readable.getHeight() * scale)), true);
                if (readable != mPicture) {
                    readable.recycle();
                }
            }
        }
        return mInteractivePicture;
    }

    /** Selects exactly what a loop encloses, for a loop with no object inside it. */
    @Nullable
    private Selection selectEnclosed(@NonNull float[] loop) {
        boolean[] enclosed = SelectionMath.fill(loop, mPicture.getWidth(), mPicture.getHeight());
        byte[] alpha = new byte[enclosed.length];
        for (int i = 0; i < enclosed.length; i++) {
            alpha[i] = enclosed[i] ? (byte) 0xFF : 0;
        }
        return select(alpha, false);
    }

    /** Releases the segmenter. */
    @Override
    public synchronized void close() {
        if (mSource != null) {
            mSource.close();
        }
        if (mPointSource != null) {
            mPointSource.close();
        }
        Bitmap interactive = mInteractivePicture;
        mInteractivePicture = null;
        if (interactive != null && interactive != mPicture) {
            interactive.recycle();
        }
    }

    /** Segments the picture once, and labels its objects. */
    @WorkerThread
    private boolean segment() {
        if (mGrid != null) {
            return true;
        }
        MaskSource source = mSource;
        if (source == null) {
            return false;
        }
        try {
            Grid grid = source.segment(mPicture);
            mLabels = grid.labels != null ? grid.labels
                    : SelectionMath.label(grid.confidence, grid.width, grid.height);
            mGrid = grid;
            return true;
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "The picture could not be segmented", error);
            return false;
        }
    }

    /** Builds the selection a mask describes, or null for an empty mask. */
    @Nullable
    private Selection select(@NonNull byte[] alpha, boolean found) {
        int width = mPicture.getWidth();
        int height = mPicture.getHeight();
        int[] box = SelectionMath.bounds(alpha, width, height);
        if (box == null) {
            return null;
        }
        Rect bounds = new Rect(box[0], box[1], box[2], box[3]);

        Bitmap mask = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8);
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                row[x] = (alpha[y * width + x] & 0xFF) << 24;
            }
            mask.setPixels(row, 0, width, 0, y, width, 1);
        }

        Bitmap picture = readablePicture();
        Bitmap cutout = Bitmap.createBitmap(bounds.width(), bounds.height(),
                Bitmap.Config.ARGB_8888);
        int[] pixels = new int[bounds.width()];
        for (int y = bounds.top; y < bounds.bottom; y++) {
            picture.getPixels(pixels, 0, bounds.width(), bounds.left, y, bounds.width(), 1);
            for (int i = 0; i < pixels.length; i++) {
                int a = alpha[y * width + bounds.left + i] & 0xFF;
                int pixelAlpha = pixels[i] >>> 24;
                pixels[i] = ((pixelAlpha * a / 255) << 24) | (pixels[i] & 0x00FFFFFF);
            }
            cutout.setPixels(pixels, 0, bounds.width(), 0, y - bounds.top, bounds.width(), 1);
        }
        if (picture != mPicture) {
            picture.recycle();
        }
        return new Selection(alpha, width, height, bounds, mask, cutout, found);
    }

    /** Whether MediaPipe's interactive segmenter picks the objects, rather than ML Kit's. */
    @VisibleForTesting
    boolean isInteractive() {
        return mPointSource != null;
    }

    /** The picture in a form its pixels can be read from: a hardware bitmap is copied. */
    @NonNull
    private Bitmap readablePicture() {
        if (Build.VERSION.SDK_INT >= 26 && mPicture.getConfig() == Bitmap.Config.HARDWARE) {
            return mPicture.copy(Bitmap.Config.ARGB_8888, false);
        }
        return mPicture;
    }

    /**
     * MediaPipe's interactive segmenter with the app's model, or null, logged, where MediaPipe or
     * the model is missing and people are selected instead.
     */
    @Nullable
    private static PointSource newPointSource(@NonNull Context context, @Nullable File model) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !isInteractiveAvailable()) {
            Log.i(TAG, "MediaPipe's interactive segmenter is not in this app; selecting people");
            return null;
        }
        try (InputStream head = model == null ? context.getAssets().open(DEFAULT_MODEL_ASSET)
                : new FileInputStream(model)) {
            if (isSingleModel(head)) {
                Log.e(TAG, SINGLE_MODEL);
                return null;
            }
        } catch (IOException error) {
            Log.w(TAG, "No interactive segmenter model; selecting people", error);
            return null;
        }
        // MediaPipe reads the model itself, from the file or the assets: one handed over in
        // memory reaches its native side empty.
        try (ParcelFileDescriptor descriptor = model == null ? null
                : ParcelFileDescriptor.open(model, ParcelFileDescriptor.MODE_READ_ONLY)) {
            PointSource source;
            if (descriptor != null) {
                source = MediaPipeInteractiveSegmenter.create(context, descriptor.getFd());
            } else {
                source = MediaPipeInteractiveSegmenter.createFromAsset(context,
                        DEFAULT_MODEL_ASSET);
            }
            Log.i(TAG, "Selecting any object with MediaPipe's interactive segmenter");
            return source;
        } catch (IOException error) {
            Log.w(TAG, "No interactive segmenter model; selecting people", error);
            return null;
        } catch (RuntimeException | LinkageError error) {
            // MediaPipe and a model are both there, so this is a fault for the app to see, not
            // a quiet downgrade to people.
            Log.e(TAG, "MediaPipe would not build the interactive segmenter; selecting people"
                    + " instead", error);
            return null;
        }
    }

    /**
     * Whether a model, read from its start, is a single TensorFlow Lite model such as
     * {@code magic_touch.tflite}, which MediaPipe's interactive segmenter refuses and its legacy
     * one segments nothing with. Anything else is left for MediaPipe to judge.
     */
    @VisibleForTesting
    static boolean isSingleModel(@NonNull InputStream model) throws IOException {
        byte[] head = new byte[TFLITE_IDENTIFIER_OFFSET + TFLITE_IDENTIFIER.length];
        int read = 0;
        while (read < head.length) {
            int count = model.read(head, read, head.length - read);
            if (count < 0) {
                return false;
            }
            read += count;
        }
        return Arrays.equals(Arrays.copyOfRange(head, TFLITE_IDENTIFIER_OFFSET, head.length),
                TFLITE_IDENTIFIER);
    }

    /**
     * ML Kit's subject segmentation where the app has it, with the selfie segmenter standing in
     * until its model is there; the selfie segmenter alone otherwise.
     *
     * @throws IllegalStateException with neither
     */
    @NonNull
    private static MaskSource newMaskSource() {
        if (Build.VERSION.SDK_INT >= 24 && isPresent(ML_KIT_SUBJECT_CLASS)) {
            try {
                MaskSource subjects = new MlKitSubjectSource();
                Log.i(TAG, "Finding subjects with ML Kit's subject segmentation");
                return isSelfieAvailable()
                        ? new FallbackSource(subjects, ObjectSelector::newMlKitSource) : subjects;
            } catch (RuntimeException | LinkageError error) {
                Log.e(TAG, "ML Kit's subject segmentation could not start", error);
            }
        }
        return newMlKitSource();
    }

    @NonNull
    private static MaskSource newMlKitSource() {
        if (!isSelfieAvailable()) {
            throw new IllegalStateException("Selecting objects needs ML Kit's selfie or subject"
                    + " segmentation: add com.google.mlkit:segmentation-selfie or"
                    + " com.google.android.gms:play-services-mlkit-subject-segmentation to the"
                    + " app");
        }
        try {
            return new MlKitSource();
        } catch (RuntimeException | LinkageError error) {
            // Building the client is what reaches for the model, and it throws rather than
            // returning anything when ML Kit was never initialised.
            throw new IllegalStateException("ML Kit's segmentation could not start", error);
        }
    }

    /**
     * ML Kit's selfie segmenter on a still: the same model that replaces a background, in its
     * single-image mode, and at the model's own resolution, which is the grid the selection reads
     * between cells.
     */
    private static final class MlKitSource implements MaskSource {
        /** The model, released by {@link #close}. */
        private final Segmenter mSegmenter = Segmentation.getClient(
                new SelfieSegmenterOptions.Builder()
                        .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                        .enableRawSizeMask()
                        .build());

        @WorkerThread
        @NonNull
        @Override
        public Grid segment(@NonNull Bitmap picture) throws IOException {
            SegmentationMask mask;
            try {
                mask = Tasks.await(mSegmenter.process(InputImage.fromBitmap(picture, 0)));
            } catch (ExecutionException error) {
                throw new IOException("The segmenter failed", error);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while segmenting", error);
            }
            FloatBuffer buffer = mask.getBuffer().duplicate().order(ByteOrder.nativeOrder())
                    .asFloatBuffer();
            float[] confidence = new float[mask.getWidth() * mask.getHeight()];
            buffer.get(confidence);
            return new Grid(confidence, mask.getWidth(), mask.getHeight());
        }

        @Override
        public void close() {
            mSegmenter.close();
        }
    }
}
