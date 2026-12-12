package com.xlythe.view.camera.gl;

import android.graphics.Bitmap;
import android.graphics.RectF;
import android.opengl.GLES20;
import android.opengl.GLUtils;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;

import java.util.concurrent.atomic.AtomicReference;

/** One latest frame between independent preview and recording GL contexts. */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class RecordingInset implements FrameRenderer {
    private final RectF bounds;
    private final AtomicReference<Bitmap> pending = new AtomicReference<>();
    private final int[] texture = new int[1];
    private final int[] viewport = new int[4];
    private final float[] transform = new float[16];
    private Texture2dProgram program;
    private int width;
    private int height;
    private volatile boolean visible;

    public RecordingInset(@NonNull RectF bounds) {
        this.bounds = new RectF(bounds);
    }

    public void offer(Bitmap frame) {
        Bitmap old = pending.getAndSet(frame);
        if (old != null) old.recycle();
        visible = frame != null;
    }

    @Override public void onRendererStarted() {
        program = new Texture2dProgram();
        GLES20.glGenTextures(1, texture, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture[0]);
        for (int key : new int[]{GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER}) {
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, key, GLES20.GL_LINEAR);
        }
        for (int key : new int[]{GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T}) {
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, key, GLES20.GL_CLAMP_TO_EDGE);
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        width = 0;
    }

    @Override public boolean onDrawFrame(@NonNull GlFrame frame) {
        frame.drawCameraFrame();
        if (!visible) return true;
        Bitmap next = pending.getAndSet(null);
        if (next != null) {
            try {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture[0]);
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, next, 0);
                width = next.getWidth();
                height = next.getHeight();
            } finally {
                next.recycle();
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
            }
        }
        if (width == 0) return true;
        viewport[0] = Math.round(bounds.left * frame.getWidth());
        viewport[1] = Math.round((1 - bounds.bottom) * frame.getHeight());
        viewport[2] = Math.max(1, Math.round(bounds.width() * frame.getWidth()));
        viewport[3] = Math.max(1, Math.round(bounds.height() * frame.getHeight()));
        float ratio = (float) viewport[2] / viewport[3] * height / width;
        android.opengl.Matrix.setIdentityM(transform, 0);
        transform[0] = Math.min(1, ratio);
        transform[5] = -Math.min(1, 1 / ratio);
        transform[12] = (1 - transform[0]) / 2;
        transform[13] = (1 - transform[5]) / 2;
        program.draw(texture[0], transform, viewport);
        GLES20.glViewport(0, 0, frame.getWidth(), frame.getHeight());
        return true;
    }

    @Override public void onRendererStopped() {
        GLES20.glDeleteTextures(1, texture, 0);
        if (program != null) program.release();
        program = null;
    }
}
