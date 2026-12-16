package com.xlythe.view.camera.gl;

import android.graphics.Bitmap;
import android.graphics.RectF;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.opengl.Matrix;
import android.view.TextureView;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Draws the camera's frame, and over it the latest picture of another camera's preview, into a
 * part of the frame. CameraView reads the other preview on the main thread and hands it over
 * here; the GL thread uploads the latest one as it draws, so a slow read never holds a frame
 * back, and a picture already uploaded is drawn again from its texture.
 *
 * <p>Part of CameraView's recording inset; not for apps, which set one with
 * {@code CameraView.setRecordingInset}.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public final class RecordingInset implements FrameRenderer {
    /**
     * The longest side the other preview is read at, in pixels: an inset is a fraction of the
     * frame, and a larger read costs the main thread more.
     */
    private static final int MAX_READ_SIDE = 480;

    /** Where the inset is drawn, as fractions of the upright frame from its top left. */
    private final RectF mBounds;
    /**
     * The latest picture read and not yet uploaded, owned by whichever side takes it out: the GL
     * thread uploads and recycles it, a newer picture recycles the one it replaces.
     */
    private final AtomicReference<Bitmap> mPending = new AtomicReference<>();
    /** The texture the pictures are uploaded to, on the GL thread. */
    private final int[] mTexture = new int[1];
    /** The part of the frame the inset is drawn into, in pixels from the bottom left. */
    private final int[] mViewport = new int[4];
    /** Crops the picture to the inset's shape and turns its rows the way GL reads them. */
    private final float[] mTransform = new float[16];
    /** Draws the texture, on the GL thread; null until the renderer starts. */
    @Nullable private Texture2dProgram mProgram;
    /** The uploaded picture's width, or 0 before one is uploaded. GL thread only. */
    private int mWidth;
    /** The uploaded picture's height. GL thread only. */
    private int mHeight;
    /** Whether the other preview is showing, so the inset is drawn. */
    private volatile boolean mVisible;
    /** How many pictures were read from the other preview, for measuring. Main thread only. */
    private volatile int mReads;
    /** How long reading them took the main thread altogether, in nanoseconds. */
    private volatile long mReadNanos;
    /** The longest one read took, in nanoseconds. */
    private volatile long mLongestReadNanos;
    /** How many pictures the GL thread uploaded, which is how often the inset changed. */
    private volatile int mUploads;

    /** @param bounds where to draw, as fractions of the upright frame from its top left */
    public RecordingInset(@NonNull RectF bounds) {
        mBounds = new RectF(bounds);
    }

    /** Where the inset is drawn, as fractions of the upright frame from its top left. */
    @AnyThread
    @NonNull
    public RectF getBounds() {
        return new RectF(mBounds);
    }

    /**
     * Reads the other camera's preview as it is shown, scaled down to at most
     * {@link #MAX_READ_SIDE} on its longer side, and hands it to the GL thread; or hides the inset
     * where the preview has nothing to show.
     */
    @MainThread
    public void read(@NonNull TextureView preview) {
        int width = preview.getWidth();
        int height = preview.getHeight();
        if (!preview.isAvailable() || width <= 0 || height <= 0) {
            offer(null);
            return;
        }
        float scale = Math.min(1f, (float) MAX_READ_SIDE / Math.max(width, height));
        long start = System.nanoTime();
        Bitmap picture = preview.getBitmap(Math.max(1, Math.round(width * scale)),
                Math.max(1, Math.round(height * scale)));
        long took = System.nanoTime() - start;
        mReads++;
        mReadNanos += took;
        mLongestReadNanos = Math.max(mLongestReadNanos, took);
        offer(picture);
    }

    /** Hands over the latest picture to draw, or hides the inset with null. */
    @AnyThread
    public void offer(@Nullable Bitmap picture) {
        Bitmap replaced = mPending.getAndSet(picture);
        if (replaced != null) {
            replaced.recycle();
        }
        mVisible = picture != null;
    }

    /** Whether a picture is waiting to be drawn. */
    @VisibleForTesting
    @AnyThread
    public boolean hasPendingPicture() {
        return mPending.get() != null;
    }

    /** How many pictures were read from the other preview. */
    @VisibleForTesting
    @AnyThread
    public int getReads() {
        return mReads;
    }

    /** How long reading them took the main thread altogether, in nanoseconds. */
    @VisibleForTesting
    @AnyThread
    public long getReadNanos() {
        return mReadNanos;
    }

    /** The longest one read took, in nanoseconds. */
    @VisibleForTesting
    @AnyThread
    public long getLongestReadNanos() {
        return mLongestReadNanos;
    }

    /** How many pictures were uploaded to be drawn. */
    @VisibleForTesting
    @AnyThread
    public int getUploads() {
        return mUploads;
    }

    @WorkerThread
    @Override
    public void onRendererStarted() {
        mProgram = new Texture2dProgram();
        GLES20.glGenTextures(1, mTexture, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mTexture[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        // A new context has none of the last one's texture.
        mWidth = 0;
    }

    @WorkerThread
    @Override
    public boolean onDrawFrame(@NonNull GlFrame frame) {
        frame.drawCameraFrame();
        drawOver(frame.getWidth(), frame.getHeight(), mBounds);
        return true;
    }

    /**
     * Draws the latest picture of the other preview over whatever a {@code width} x
     * {@code height} frame holds already, into {@code bounds}, fractions of the upright frame
     * from its top left, for a renderer of the library's own that draws the frame itself first.
     * Draws nothing while the other preview isn't showing.
     */
    @WorkerThread
    public void drawOver(int width, int height, @NonNull RectF bounds) {
        Texture2dProgram program = mProgram;
        if (!mVisible || program == null) {
            return;
        }
        Bitmap next = mPending.getAndSet(null);
        if (next != null) {
            try {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mTexture[0]);
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, next, 0);
                mWidth = next.getWidth();
                mHeight = next.getHeight();
                mUploads++;
            } finally {
                next.recycle();
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
            }
        }
        if (mWidth == 0) {
            return;
        }
        mViewport[0] = Math.round(bounds.left * width);
        mViewport[1] = Math.round((1 - bounds.bottom) * height);
        mViewport[2] = Math.max(1, Math.round(bounds.width() * width));
        mViewport[3] = Math.max(1, Math.round(bounds.height() * height));
        // Fills the inset, cropping the picture's longer side about its centre. A bitmap's first
        // row is its top, where GL's first is its bottom, so the rows are flipped.
        float ratio = (float) mViewport[2] / mViewport[3] * mHeight / mWidth;
        float sx = Math.min(1f, ratio);
        float sy = Math.min(1f, 1f / ratio);
        Matrix.setIdentityM(mTransform, 0);
        mTransform[0] = sx;
        mTransform[5] = -sy;
        mTransform[12] = (1f - sx) / 2f;
        mTransform[13] = (1f + sy) / 2f;
        program.draw(mTexture[0], mTransform, mViewport);
        GLES20.glViewport(0, 0, width, height);
    }

    @WorkerThread
    @Override
    public void onRendererStopped() {
        GLES20.glDeleteTextures(1, mTexture, 0);
        Texture2dProgram program = mProgram;
        mProgram = null;
        if (program != null) {
            program.release();
        }
        mWidth = 0;
    }
}
