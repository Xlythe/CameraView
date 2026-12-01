package com.xlythe.view.camera.gl;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;

/**
 * One camera frame, handed to {@link FrameRenderer#onDrawFrame}.
 *
 * <p>Valid only during that call: the same instance describes the next frame, and the matrix is
 * the library's own array. Read them there, and neither keep nor write to them.</p>
 */
public final class GlFrame {
    // One instance describes every frame for every output, so these change between calls.

    /** Draws the camera frame for {@link #drawCameraFrame}. */
    private final OesTextureProgram mProgram;

    /** Draws an HLG frame, which is a 2D texture, or null where none is drawn. */
    @Nullable private Texture2dProgram mProgram2d;

    /** The texture the camera wrote this frame into. */
    private int mTextureName;

    /** What the texture is bound to: GL_TEXTURE_EXTERNAL_OES, or GL_TEXTURE_2D for HLG. */
    private int mTextureTarget = GLES11Ext.GL_TEXTURE_EXTERNAL_OES;

    /** The frame's colour space: {@link HdrEglSurface#NONE} for SDR, or HLG. */
    @HdrEglSurface.ColorSpace private int mColorSpace = HdrEglSurface.NONE;

    /** Turns the frame's texture coordinates into the ones to sample. */
    private float[] mTextureMatrix = GlMath.identity();

    /** The width of the picture being drawn, the right way up. */
    private int mWidth;

    /** The height of the picture being drawn, the right way up. */
    private int mHeight;

    /** When the camera captured the frame, in monotonic nanoseconds. */
    private long mTimestampNanos;

    /** Where in the output the camera frame goes, as x, y, width and height. */
    private int[] mViewport = {0, 0, 0, 0};

    GlFrame(@NonNull OesTextureProgram program) {
        mProgram = program;
    }

    /** Sets what draws an HLG frame, which is a 2D texture. */
    void setProgram2d(@Nullable Texture2dProgram program) {
        mProgram2d = program;
    }

    /** Describes an SDR frame, in the camera's external texture. */
    void set(int textureName, @NonNull float[] textureMatrix, int width, int height,
            long timestampNanos, @NonNull int[] viewport) {
        setFrame(textureName, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, HdrEglSurface.NONE,
                textureMatrix, width, height, timestampNanos, viewport);
    }

    /** Describes an HLG frame, in a 2D texture. */
    void setHlg(int textureName, @NonNull float[] textureMatrix, int width, int height,
            long timestampNanos, @NonNull int[] viewport) {
        setFrame(textureName, GLES20.GL_TEXTURE_2D, HdrEglSurface.HLG, textureMatrix, width,
                height, timestampNanos, viewport);
    }

    private void setFrame(int textureName, int textureTarget,
            @HdrEglSurface.ColorSpace int colorSpace, @NonNull float[] textureMatrix, int width,
            int height, long timestampNanos, @NonNull int[] viewport) {
        mTextureName = textureName;
        mTextureTarget = textureTarget;
        mColorSpace = colorSpace;
        mTextureMatrix = textureMatrix;
        mWidth = width;
        mHeight = height;
        mTimestampNanos = timestampNanos;
        mViewport = viewport;
    }

    /**
     * The {@code GL_TEXTURE_EXTERNAL_OES} texture the camera wrote this frame into. Bind it to that
     * target, not to {@code GL_TEXTURE_2D}, and sample it with {@code samplerExternalOES}.
     */
    public int getTextureName() {
        return mTextureName;
    }

    /**
     * What {@link #getTextureName()} is bound to: {@code GL_TEXTURE_EXTERNAL_OES}, except for an
     * {@link HdrFrameRenderer}'s HLG frame, which is a {@code GL_TEXTURE_2D}.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public int getTextureTarget() {
        return mTextureTarget;
    }

    /**
     * The frame's colour space: {@link HdrEglSurface#NONE} for SDR, or {@link HdrEglSurface#HLG},
     * which only an {@link HdrFrameRenderer} is handed.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @HdrEglSurface.ColorSpace
    public int getColorSpace() {
        return mColorSpace;
    }

    /**
     * The 4x4 column-major matrix that turns this frame's texture coordinates into the ones to
     * sample, which is where the rotation, the mirror and the crop are.
     *
     * <p>Apply it to a {@code vec4} coordinate in a vertex shader and use the {@code xy} of the
     * result, as {@link #drawCameraFrame} does. Ignoring it draws the raw buffer, which is
     * sideways on most devices and backwards on a front camera.</p>
     */
    @NonNull
    public float[] getTextureMatrix() {
        return mTextureMatrix;
    }

    /** The width in pixels of the picture being drawn, the right way up as it is shown. */
    public int getWidth() {
        return mWidth;
    }

    /** The height in pixels of the picture being drawn, the right way up as it is shown. */
    public int getHeight() {
        return mHeight;
    }

    /**
     * When the camera captured this frame, in monotonic nanoseconds on the clock of
     * {@link android.graphics.SurfaceTexture#getTimestamp}, for lining it up with other sensor
     * readings.
     */
    public long getTimestampNanos() {
        return mTimestampNanos;
    }

    /**
     * Draws the camera frame the right way up, filling the output. An overlay calls this first and
     * then draws on top. It leaves no program or texture bound.
     */
    public void drawCameraFrame() {
        Texture2dProgram program2d = mProgram2d;
        if (mTextureTarget == GLES20.GL_TEXTURE_2D && program2d != null) {
            program2d.draw(mTextureName, mTextureMatrix, mViewport);
            return;
        }
        mProgram.draw(mTextureName, mTextureMatrix, mViewport);
    }
}
