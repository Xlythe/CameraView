package com.xlythe.view.camera.gl;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * A {@link FrameRenderer} that draws every frame through a {@link Look}, in the preview, the
 * recording and the pictures alike: halation, a colour grade from a matrix, curves and a
 * {@code .cube} table, a vignette and film grain. The grain moves from frame to frame, as film's
 * does. A look with halation takes a second, small pass first, for the frame's highlights.
 *
 * <p>The look can be changed between frames without restarting anything.</p>
 */
public final class LookFilter implements FrameRenderer {
    /** The tag this logs under. */
    private static final String TAG = "LookFilter";

    /** The bytes in one float of the vertex buffer. */
    private static final int BYTES_PER_FLOAT = 4;
    /** The floats in each attribute: x and y, or s and t. */
    private static final int COORDINATES_PER_ATTRIBUTE = 2;
    /** The floats in each vertex: a position and a texture coordinate. */
    private static final int FLOATS_PER_VERTEX = 4;
    /** The vertices in the quad that covers the output. */
    private static final int VERTEX_COUNT = 4;
    /** The texture unit the look's table is read from; the camera frame is on unit 0. */
    private static final int TABLE_UNIT = 1;
    /** The texture unit the halation's highlight map is read from. */
    private static final int GLOW_UNIT = 2;

    /** Positions the quad, and passes on the camera coordinate and where in the output it is. */
    private static final String VERTEX_SHADER =
            "uniform mat4 uTextureMatrix;\n"
            + "attribute vec4 aPosition;\n"
            + "attribute vec4 aTextureCoordinate;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "varying vec2 vPosition;\n"
            + "void main() {\n"
            + "  gl_Position = aPosition;\n"
            + "  vTextureCoordinate = (uTextureMatrix * aTextureCoordinate).xy;\n"
            // The untransformed coordinate is where the point is in the output, from 0 to 1.
            + "  vPosition = aTextureCoordinate.xy;\n"
            + "}\n";

    /**
     * Draws each camera pixel through the look. The extension directive has to be the first
     * line, before the precision qualifier, or the compiler rejects the samplerExternalOES that
     * follows it.
     */
    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
            + LookShader.PRECISION
            + "uniform samplerExternalOES uTexture;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "varying vec2 vPosition;\n"
            + LookShader.FUNCTIONS
            + "void main() {\n"
            + "  vec4 colour = texture2D(uTexture, vTextureCoordinate);\n"
            + "  gl_FragColor = vec4(look(colour.rgb, vPosition), 1.0);\n"
            + "}\n";

    /** Draws the look's uniforms and table. */
    private final LookShader mShader = new LookShader();
    /** Draws the highlight map a look with halation glows from. */
    private final HalationPass mHalation = new HalationPass(false);
    /** The look the next frame is drawn with, or null to draw frames unchanged. */
    @Nullable private volatile Look mLook;

    /** The compiled program, or 0 before the renderer starts. */
    private int mProgram;
    /** The location of the vertex position attribute. */
    private int mPositionHandle;
    /** The location of the texture coordinate attribute. */
    private int mTextureCoordinateHandle;
    /** The location of the camera texture's transform matrix. */
    private int mTextureMatrixHandle;
    /** The location of the camera texture sampler. */
    private int mTextureHandle;
    /** The quad's positions and texture coordinates, or null while the renderer is stopped. */
    @Nullable private FloatBuffer mVertices;
    /** Whether the program failed to build, after which frames go through unchanged. */
    private boolean mFailed;

    /** A filter that changes nothing until it is given a look. */
    public LookFilter() {}

    /** A filter that starts with the given look. */
    public LookFilter(@Nullable Look look) {
        mLook = look;
    }

    /** Changes what the filter does, from any thread, or draws frames unchanged for null. */
    @AnyThread
    public void setLook(@Nullable Look look) {
        mLook = look;
    }

    /** The look frames are drawn with, or null for none. */
    @AnyThread
    @Nullable
    public Look getLook() {
        return mLook;
    }

    @Override
    public void onRendererStarted() {
        try {
            int vertexShader = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
            int fragmentShader = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
            mProgram = GLES20.glCreateProgram();
            GLES20.glAttachShader(mProgram, vertexShader);
            GLES20.glAttachShader(mProgram, fragmentShader);
            GLES20.glLinkProgram(mProgram);
            int[] linked = new int[1];
            GLES20.glGetProgramiv(mProgram, GLES20.GL_LINK_STATUS, linked, 0);
            if (linked[0] == 0) {
                throw new IllegalStateException(
                        "Look program would not link: " + GLES20.glGetProgramInfoLog(mProgram));
            }
            // Attached shaders are kept alive by the program and are of no further use to us.
            GLES20.glDeleteShader(vertexShader);
            GLES20.glDeleteShader(fragmentShader);

            mPositionHandle = GLES20.glGetAttribLocation(mProgram, "aPosition");
            mTextureCoordinateHandle = GLES20.glGetAttribLocation(mProgram, "aTextureCoordinate");
            mTextureMatrixHandle = GLES20.glGetUniformLocation(mProgram, "uTextureMatrix");
            mTextureHandle = GLES20.glGetUniformLocation(mProgram, "uTexture");
            mShader.start(mProgram);

            float[] quad = GlMath.fullFrameQuad();
            mVertices = ByteBuffer.allocateDirect(quad.length * BYTES_PER_FLOAT)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            mVertices.put(quad).position(0);
        } catch (RuntimeException error) {
            // A driver that will not compile this is a driver the camera still has to work on.
            // The frame is drawn unfiltered rather than not at all.
            Log.w(TAG, "Unable to build the look program; frames will go through unfiltered",
                    error);
            mFailed = true;
        }
    }

    @Override
    public boolean onDrawFrame(@NonNull GlFrame frame) {
        Look look = mLook;
        if (look == null || mFailed || mVertices == null) {
            return false;
        }

        int glow = look.getHalationAmount() > 0 ? mHalation.render(frame) : 0;
        GLES20.glViewport(0, 0, frame.getWidth(), frame.getHeight());
        GLES20.glUseProgram(mProgram);
        mShader.bind(look, TABLE_UNIT, GLOW_UNIT, glow, frame.getWidth(), frame.getHeight(),
                LookShader.seed(frame.getTimestampNanos()));
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, frame.getTextureName());
        GLES20.glUniform1i(mTextureHandle, 0);
        GLES20.glUniformMatrix4fv(mTextureMatrixHandle, 1, false, frame.getTextureMatrix(), 0);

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
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + TABLE_UNIT);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + GLOW_UNIT);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glUseProgram(0);
        return true;
    }

    @Override
    public void onRendererStopped() {
        if (mProgram != 0) {
            GLES20.glDeleteProgram(mProgram);
            mProgram = 0;
        }
        mShader.stop();
        mHalation.stop();
        mVertices = null;
    }

    private static int compile(int type, @NonNull String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IllegalStateException("Look shader would not compile: " + log);
        }
        return shader;
    }
}
