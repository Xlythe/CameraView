package com.xlythe.view.camera.edit;

import android.graphics.Bitmap;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.segmentation.subject.Subject;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentationResult;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions;

import java.io.IOException;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;

/**
 * ML Kit's subject segmentation on a still: every foreground subject in the picture, people,
 * pets and things alike, each with a mask of its own. Subjects that touch stay apart, which the
 * selfie segmenter's single mask can't tell.
 */
@RequiresApi(24)
final class MlKitSubjectSource implements ObjectSelector.MaskSource {
    /** Loaded to learn whether ML Kit's subject segmentation is on the classpath. */
    static final String ML_KIT_CLASS =
            "com.google.mlkit.vision.segmentation.subject.SubjectSegmentation";

    /** The longest side of the picture the segmenter is given. */
    @VisibleForTesting
    static final int MAX_SIDE = 1024;

    /** The model, released by {@link #close}. */
    private final SubjectSegmenter mSegmenter;

    MlKitSubjectSource() {
        this(SubjectSegmentation.getClient(new SubjectSegmenterOptions.Builder()
                .enableMultipleSubjects(new SubjectSegmenterOptions.SubjectResultOptions.Builder()
                        .enableConfidenceMask()
                        .build())
                .build()));
    }

    @VisibleForTesting
    MlKitSubjectSource(@NonNull SubjectSegmenter segmenter) {
        mSegmenter = segmenter;
    }

    /**
     * Whether ML Kit's subject segmentation is in this app, on a release it runs on. Checked by
     * name and without initializing the class.
     */
    static boolean isAvailable() {
        if (Build.VERSION.SDK_INT < 24) {
            return false;
        }
        try {
            Class.forName(ML_KIT_CLASS, false, MlKitSubjectSource.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError error) {
            return false;
        }
    }

    @WorkerThread
    @NonNull
    @Override
    public ObjectSelector.Grid segment(@NonNull Bitmap picture) throws IOException {
        Bitmap small = shrink(picture);
        try {
            SubjectSegmentationResult result;
            try {
                result = Tasks.await(mSegmenter.process(InputImage.fromBitmap(small, 0)));
            } catch (ExecutionException error) {
                // Among other things, the model may still be downloading through Play services.
                throw new IOException("Subject segmentation failed", error);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while segmenting", error);
            }
            List<SubjectMask> subjects = new ArrayList<>();
            for (Subject subject : result.getSubjects()) {
                FloatBuffer buffer = subject.getConfidenceMask();
                if (buffer == null) {
                    continue;
                }
                float[] confidence = new float[subject.getWidth() * subject.getHeight()];
                FloatBuffer copy = buffer.duplicate();
                copy.rewind();
                copy.get(confidence);
                subjects.add(new SubjectMask(confidence, subject.getStartX(), subject.getStartY(),
                        subject.getWidth(), subject.getHeight()));
            }
            return grid(subjects, small.getWidth(), small.getHeight());
        } finally {
            if (small != picture) {
                small.recycle();
            }
        }
    }

    @Override
    public void close() {
        mSegmenter.close();
    }

    /** The picture no longer than {@link #MAX_SIDE}, and readable: a hardware bitmap is copied. */
    @NonNull
    private static Bitmap shrink(@NonNull Bitmap picture) {
        int longer = Math.max(picture.getWidth(), picture.getHeight());
        boolean hardware = Build.VERSION.SDK_INT >= 26
                && picture.getConfig() == Bitmap.Config.HARDWARE;
        if (longer <= MAX_SIDE && !hardware) {
            return picture;
        }
        Bitmap readable = hardware ? picture.copy(Bitmap.Config.ARGB_8888, false) : picture;
        if (longer <= MAX_SIDE) {
            return readable;
        }
        float scale = (float) MAX_SIDE / longer;
        Bitmap small = Bitmap.createScaledBitmap(readable,
                Math.max(1, Math.round(picture.getWidth() * scale)),
                Math.max(1, Math.round(picture.getHeight() * scale)), true);
        if (readable != picture) {
            readable.recycle();
        }
        return small;
    }

    /**
     * Lays the subjects' masks over a grid the size of the picture they were found in. Each cell
     * takes the most confident subject's confidence, and that subject's label where it is at
     * least {@link SelectionMath#SUBJECT}; label 0 is the background.
     */
    @VisibleForTesting
    @NonNull
    static ObjectSelector.Grid grid(@NonNull List<SubjectMask> subjects, int width, int height) {
        float[] confidence = new float[width * height];
        int[] labels = new int[width * height];
        for (int s = 0; s < subjects.size(); s++) {
            SubjectMask subject = subjects.get(s);
            for (int y = 0; y < subject.height; y++) {
                int row = subject.startY + y;
                if (row < 0 || row >= height) {
                    continue;
                }
                for (int x = 0; x < subject.width; x++) {
                    int column = subject.startX + x;
                    if (column < 0 || column >= width) {
                        continue;
                    }
                    float value = subject.confidence[y * subject.width + x];
                    int cell = row * width + column;
                    if (value > confidence[cell]) {
                        confidence[cell] = value;
                        labels[cell] = value >= SelectionMath.SUBJECT ? s + 1 : 0;
                    }
                }
            }
        }
        return new ObjectSelector.Grid(confidence, labels, width, height);
    }

    /** One subject's confidence over its bounds, at its place in the picture. */
    @VisibleForTesting
    static final class SubjectMask {
        /** The confidence over the bounds, row major. */
        final float[] confidence;
        /** Where the bounds start in the picture, in its pixels. */
        final int startX;
        final int startY;
        /** The bounds' size, in pixels. */
        final int width;
        final int height;

        SubjectMask(@NonNull float[] confidence, int startX, int startY, int width, int height) {
            this.confidence = confidence;
            this.startX = startX;
            this.startY = startY;
            this.width = width;
            this.height = height;
        }
    }
}
