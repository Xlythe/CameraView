package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.media.Image;
import android.util.Size;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Reads text with ML Kit from pixels turned so that ML Kit boxes it where it is.
 *
 * <p>ML Kit reads text running any way, but it boxes words on their ink only where the text runs
 * from a little anticlockwise of across, through down, to a little short of upside down. Running
 * up, or upside down, each word's box starts up to a letter past its first ink and ends past its
 * last, whatever rotation ML Kit is told (measured on ML Kit's Latin model 16.0.1, and reported
 * upstream). So after each read the angle ML Kit gives the text is checked, and where it is
 * outside that range the pixels are turned by quarter turns until it is inside, and read again.
 * A reader of camera frames keeps that turn, so the frames after it are turned before their
 * first read.</p>
 */
@RequiresApi(21)
final class TextReader {
    /**
     * The furthest anticlockwise from across, in degrees, that text is left to run. ML Kit boxes
     * text right to about 30 degrees that way and wrong from 45.
     */
    @VisibleForTesting
    static final float MOST_ANTICLOCKWISE = -20f;

    /**
     * The furthest clockwise from across, in degrees, that text is left to run. ML Kit boxes text
     * right to about 135 degrees that way and wrong from 150.
     */
    @VisibleForTesting
    static final float MOST_CLOCKWISE = 120f;

    /** Runs a continuation where the task before it completed. */
    private static final Executor DIRECT = Runnable::run;

    /** Turns preview frames handed over on the main thread, off it. */
    private static final ExecutorService TURNING = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "CameraView-TextFrames");
        thread.setDaemon(true);
        return thread;
    });

    /** The model. */
    private final com.google.mlkit.vision.text.TextRecognizer mClient;

    /**
     * The clockwise turn, in degrees, past the one that stands a camera frame upright, that its
     * text last needed. Read on the threads frames are read on, and written where ML Kit answers.
     */
    private volatile int mTurn;

    TextReader(@NonNull com.google.mlkit.vision.text.TextRecognizer client) {
        mClient = client;
    }

    /** What ML Kit read, and from which pixels. */
    static final class Read {
        /** What ML Kit read, in the pixels it read. */
        @NonNull final Text text;
        /** How far, clockwise in degrees, those pixels are turned from the upright frame. */
        final int turn;
        /** Their width. */
        final int width;
        /** Their height. */
        final int height;

        Read(@NonNull Text text, int turn, int width, int height) {
            this.text = text;
            this.turn = turn;
            this.width = width;
            this.height = height;
        }
    }

    /**
     * Reads a camera frame. It is copied before this returns, so it can be released as soon as
     * the task is made.
     *
     * @param rotation the clockwise turn that stands the frame upright
     */
    @WorkerThread
    @NonNull
    Task<Read> read(@NonNull Image image, int rotation) {
        int turn = mTurn;
        int total = TransformMath.within360(rotation + turn);
        Size size = TransformMath.rotateSize(new Size(image.getWidth(), image.getHeight()), total);
        Pixels pixels = new Nv21(UprightFrames.toNv21(image, total), size.getWidth(),
                size.getHeight());
        return read(pixels, turn, true /* camera */, false);
    }

    /**
     * Reads a frame stream's frame from its planes, which every frame has, as
     * {@link #read(Image, int)} reads an image.
     */
    @WorkerThread
    @NonNull
    Task<Read> read(@NonNull FrameStream.Frame frame) {
        int turn = mTurn;
        int total = TransformMath.within360(frame.getRotationDegrees() + turn);
        Size size = TransformMath.rotateSize(new Size(frame.getWidth(), frame.getHeight()), total);
        Pixels pixels = new Nv21(UprightFrames.toNv21(frame, total), size.getWidth(),
                size.getHeight());
        return read(pixels, turn, true /* camera */, false);
    }

    /**
     * Reads a camera frame written as NV21, turning it off the calling thread. The bytes are read
     * after this returns, so they have to be left unchanged.
     *
     * @param rotation the clockwise turn that stands the frame upright
     */
    @AnyThread
    @NonNull
    Task<Read> read(@NonNull byte[] nv21, int width, int height, int rotation) {
        int turn = mTurn;
        int total = TransformMath.within360(rotation + turn);
        Size size = TransformMath.rotateSize(new Size(width, height), total);
        return Tasks.call(TURNING, () -> (Pixels) new Nv21(
                        UprightFrames.toNv21(nv21, width, height, total), size.getWidth(),
                        size.getHeight()))
                .onSuccessTask(DIRECT, pixels -> read(pixels, turn, true /* camera */, false));
    }

    /** Reads a picture, which is read as it is first. Leave the bitmap unchanged meanwhile. */
    @AnyThread
    @NonNull
    Task<Read> read(@NonNull Bitmap picture) {
        return read(new Picture(picture), 0, false /* camera */, false);
    }

    @AnyThread
    @NonNull
    private Task<Read> read(@NonNull Pixels pixels, int turn, boolean camera, boolean again) {
        return mClient.process(pixels.image()).onSuccessTask(DIRECT, text -> {
            int more = again ? 0 : turnFor(MlKitText.angle(text));
            if (more == 0) {
                return Tasks.forResult(new Read(text, turn, pixels.width(), pixels.height()));
            }
            int turned = TransformMath.within360(turn + more);
            if (camera) {
                mTurn = turned;
            }
            return read(pixels.turned(more), turned, camera, true);
        });
    }

    /**
     * The clockwise turn, in degrees, that brings text running at an angle within the range ML
     * Kit boxes right: none where it is already, or NaN, and otherwise the least number of
     * quarter turns that does.
     *
     * @param angle the way the text runs, in degrees clockwise from across
     */
    @VisibleForTesting
    static int turnFor(float angle) {
        if (Float.isNaN(angle)) {
            return 0;
        }
        for (int turn = 0; turn < 360; turn += 90) {
            float turned = ((angle + turn) % 360 + 540) % 360 - 180;
            if (turned >= MOST_ANTICLOCKWISE && turned <= MOST_CLOCKWISE) {
                return turn;
            }
        }
        return 0;
    }

    /** Pixels ML Kit can read, and turn. */
    private interface Pixels {
        @NonNull
        InputImage image();

        int width();

        int height();

        /** The same pixels turned clockwise. */
        @NonNull
        Pixels turned(int degrees);
    }

    /** A camera frame copied into NV21. */
    private static final class Nv21 implements Pixels {
        /** Its bytes. */
        private final byte[] mBytes;
        /** Its width. */
        private final int mWidth;
        /** Its height. */
        private final int mHeight;

        Nv21(@NonNull byte[] bytes, int width, int height) {
            mBytes = bytes;
            mWidth = width;
            mHeight = height;
        }

        @NonNull
        @Override
        public InputImage image() {
            return InputImage.fromByteArray(mBytes, mWidth, mHeight, 0,
                    InputImage.IMAGE_FORMAT_NV21);
        }

        @Override
        public int width() {
            return mWidth;
        }

        @Override
        public int height() {
            return mHeight;
        }

        @NonNull
        @Override
        public Pixels turned(int degrees) {
            Size size = TransformMath.rotateSize(new Size(mWidth, mHeight), degrees);
            return new Nv21(UprightFrames.toNv21(mBytes, mWidth, mHeight, degrees),
                    size.getWidth(), size.getHeight());
        }
    }

    /** A picture. */
    private static final class Picture implements Pixels {
        /** Its pixels. */
        private final Bitmap mBitmap;

        Picture(@NonNull Bitmap bitmap) {
            mBitmap = bitmap;
        }

        @NonNull
        @Override
        public InputImage image() {
            return InputImage.fromBitmap(mBitmap, 0);
        }

        @Override
        public int width() {
            return mBitmap.getWidth();
        }

        @Override
        public int height() {
            return mBitmap.getHeight();
        }

        @NonNull
        @Override
        public Pixels turned(int degrees) {
            Matrix turn = new Matrix();
            turn.setRotate(degrees);
            return new Picture(Bitmap.createBitmap(mBitmap, 0, 0, mBitmap.getWidth(),
                    mBitmap.getHeight(), turn, false));
        }
    }
}
