package com.xlythe.view.camera.gl;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Turns an HLG camera frame into a texture a renderer can sample: the external texture's raw
 * Y'CbCr, converted with the matrix its dataspace names ({@link HdrYuv}), into a 2D RGB10_A2
 * texture of R'G'B' that is still HLG.
 *
 * <p>Laid out exactly as the external texture is, with no transform of its own, so the matrices
 * that place the camera's texture place this one too. Needs an OpenGL ES 3.0 context and
 * GL_EXT_YUV_target; {@link #create} says null where either is missing.</p>
 *
 * <p>Call every method on the thread that owns the context.</p>
 */
@RequiresApi(HdrYuv.MIN_SDK)
final class HdrInput {
    /** Floats per vertex: x, y, s, t. */
    private static final int FLOATS_PER_VERTEX = 4;
    /** The bytes in a float. */
    private static final int BYTES_PER_FLOAT = 4;
    /** The floats in each attribute. */
    private static final int COORDINATES_PER_ATTRIBUTE = 2;
    /** The vertices in the quad. */
    private static final int VERTEX_COUNT = 4;

    /** Covers the target, reading the texture as it is stored. */
    @VisibleForTesting
    static final String VERTEX_SHADER =
            "#version 300 es\n"
            + "in vec4 aPosition;\n"
            + "in vec4 aTextureCoordinate;\n"
            + "out vec2 vTextureCoordinate;\n"
            + "void main() {\n"
            + "  gl_Position = aPosition;\n"
            + "  vTextureCoordinate = aTextureCoordinate.xy;\n"
            + "}\n";

    /** Samples the frame's Y'CbCr and writes its R'G'B'. */
    @VisibleForTesting
    static final String FRAGMENT_SHADER =
            "#version 300 es\n"
            + "#extension GL_EXT_YUV_target : require\n"
            + "precision highp float;\n"
            + HdrYuv.SAMPLE_FUNCTION
            + "in vec2 vTextureCoordinate;\n"
            + "layout(location = 0) out vec4 outColor;\n"
            + "void main() {\n"
            + "  outColor = vec4(sampleHdr(vTextureCoordinate), 1.0);\n"
            + "}\n";

    /** The linked program. */
    private final int mProgram;
    /** The vertex position attribute. */
    private final int mPositionHandle;
    /** The texture coordinate attribute. */
    private final int mTextureCoordinateHandle;
    /** The sampler. */
    private final int mTextureHandle;
    /** The Y'CbCr to R'G'B' matrix. */
    private final int mYuvToRgbHandle;
    /** The Y'CbCr offset. */
    private final int mYuvOffsetHandle;
    /** The quad, in native memory. */
    private final FloatBuffer mVertices;
    /** What the preview frames are converted into, at the input's size. */
    private final ShownCanvas mTarget = new ShownCanvas(true /* tenBit */);
    /**
     * What a still is converted into, at the still's size: apart from {@link #mTarget}, so that
     * neither is resized every time the other is drawn.
     */
    private final ShownCanvas mStillTarget = new ShownCanvas(true /* tenBit */);
    /** The dataspace the matrix was last set for, or -1 before the first frame. */
    private int mDataspace = -1;
    /** The matrix and offset for {@link #mDataspace}. */
    @NonNull private float[] mYuvToRgb = HdrYuv.yuvToRgb(0);

    private HdrInput(int program) {
        mProgram = program;
        mPositionHandle = GLES20.glGetAttribLocation(program, "aPosition");
        mTextureCoordinateHandle = GLES20.glGetAttribLocation(program, "aTextureCoordinate");
        mTextureHandle = GLES20.glGetUniformLocation(program, "uTexture");
        mYuvToRgbHandle = GLES20.glGetUniformLocation(program, "uYuvToRgb");
        mYuvOffsetHandle = GLES20.glGetUniformLocation(program, "uYuvOffset");
        float[] quad = GlMath.fullFrameQuad();
        mVertices = ByteBuffer.allocateDirect(quad.length * BYTES_PER_FLOAT)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        mVertices.put(quad).position(0);
    }

    /**
     * Builds the conversion in the current context, or answers null where it cannot run here:
     * a context older than OpenGL ES 3.0, or a GPU without GL_EXT_YUV_target.
     */
    @Nullable
    static HdrInput create(int glesVersion) {
        if (glesVersion < EglCore.GLES_VERSION_HDR
                || !HdrYuv.canSample(GLES20.glGetString(GLES20.GL_EXTENSIONS))) {
            return null;
        }
        int vertexShader = OesTextureProgram.compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
        int fragmentShader = OesTextureProgram.compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertexShader);
        GLES20.glAttachShader(program, fragmentShader);
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] != GLES20.GL_TRUE) {
            String log = GLES20.glGetProgramInfoLog(program);
            GLES20.glDeleteProgram(program);
            throw new IllegalStateException("The HDR input shader would not link: " + log);
        }
        GLES20.glDeleteShader(vertexShader);
        GLES20.glDeleteShader(fragmentShader);
        return new HdrInput(program);
    }

    /**
     * Converts the frame in an external texture, leaving the framebuffer unbound.
     *
     * @param dataspace the frame's, which says its matrix and range
     * @return the 2D texture holding the frame as HLG R'G'B'
     * @throws IllegalStateException if the driver will not draw into a 10-bit texture this size
     */
    int convert(int externalTexture, int dataspace, @NonNull Size size) {
        return convertInto(mTarget, externalTexture, dataspace, size);
    }

    /** {@link #convert} for a still, into a texture of its own. */
    int convertStill(int externalTexture, int dataspace, @NonNull Size size) {
        return convertInto(mStillTarget, externalTexture, dataspace, size);
    }

    private int convertInto(@NonNull ShownCanvas target, int externalTexture, int dataspace,
            @NonNull Size size) {
        if (dataspace != mDataspace) {
            mYuvToRgb = HdrYuv.yuvToRgb(dataspace);
            mDataspace = dataspace;
        }
        target.bind(size);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        GLES20.glUseProgram(mProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, externalTexture);
        GLES20.glUniform1i(mTextureHandle, 0);
        GLES20.glUniformMatrix3fv(mYuvToRgbHandle, 1, false, mYuvToRgb, 0);
        GLES20.glUniform3fv(mYuvOffsetHandle, 1, mYuvToRgb, 9);

        int stride = FLOATS_PER_VERTEX * BYTES_PER_FLOAT;
        mVertices.position(0);
        GLES20.glVertexAttribPointer(mPositionHandle, COORDINATES_PER_ATTRIBUTE,
                GLES20.GL_FLOAT, false, stride, mVertices);
        GLES20.glEnableVertexAttribArray(mPositionHandle);
        mVertices.position(COORDINATES_PER_ATTRIBUTE);
        GLES20.glVertexAttribPointer(mTextureCoordinateHandle, COORDINATES_PER_ATTRIBUTE,
                GLES20.GL_FLOAT, false, stride, mVertices);
        GLES20.glEnableVertexAttribArray(mTextureCoordinateHandle);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, VERTEX_COUNT);
        GLES20.glDisableVertexAttribArray(mPositionHandle);
        GLES20.glDisableVertexAttribArray(mTextureCoordinateHandle);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
        GLES20.glUseProgram(0);
        target.unbind();
        return target.getTexture();
    }

    /**
     * Gives back the texture a still was converted into, which is the size of a photograph and
     * not worth holding between them.
     */
    void releaseStill() {
        mStillTarget.release();
    }

    /** Gives the program and the texture back. */
    void release() {
        GLES20.glDeleteProgram(mProgram);
        mTarget.release();
        mStillTarget.release();
    }

    /** The internal format the frames are held in, for tests. */
    @VisibleForTesting
    static int internalFormat() {
        return GLES30.GL_RGB10_A2;
    }
}
