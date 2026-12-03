package com.xlythe.view.camera.gl;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * A {@link FrameRenderer} that puts every pixel through a {@link ColorMatrix}, in the preview, the
 * recording and the pictures alike: black and white, sepia, a warm or cool cast, more or less
 * contrast. It looks at one pixel at a time, so a blur, sharpening or edge detection needs a
 * renderer of your own.
 *
 * <p>The matrix can be changed between frames without restarting anything.</p>
 *
 * <p>Where the camera streams HLG into the effect, for an output that is HDR, the matrix is
 * applied to the frame's colours as sRGB carried on past white, so it does to them what it does
 * to an SDR frame's.</p>
 */
public final class ColorFilter implements HdrFrameRenderer {
    /** The tag this logs under. */
    private static final String TAG = "ColorFilter";

    /** The bytes in one float of the vertex buffer. */
    private static final int BYTES_PER_FLOAT = 4;
    /** The floats in each attribute: x and y, or s and t. */
    private static final int COORDINATES_PER_ATTRIBUTE = 2;
    /** The floats in each vertex: a position and a texture coordinate. */
    private static final int FLOATS_PER_VERTEX = 4;
    /** The vertices in the quad that covers the output. */
    private static final int VERTEX_COUNT = 4;

    /** Positions the quad and transforms the camera texture coordinate. */
    private static final String VERTEX_SHADER =
            "uniform mat4 uTextureMatrix;\n"
            + "attribute vec4 aPosition;\n"
            + "attribute vec4 aTextureCoordinate;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "void main() {\n"
            + "  gl_Position = aPosition;\n"
            + "  vTextureCoordinate = (uTextureMatrix * aTextureCoordinate).xy;\n"
            + "}\n";

    /**
     * Puts each camera pixel through the colour matrix. The extension directive has to be the
     * first line, before the precision qualifier, or the compiler rejects the samplerExternalOES
     * that follows it.
     */
    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float;\n"
            + "uniform samplerExternalOES uTexture;\n"
            + "uniform mat4 uColorMatrix;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "void main() {\n"
            + "  vec4 colour = texture2D(uTexture, vTextureCoordinate);\n"
            // The matrix is applied to straight RGB with alpha carried through, which is what
            // the camera gives us: opaque frames, nothing premultiplied to undo.
            + "  gl_FragColor = clamp(uColorMatrix * vec4(colour.rgb, 1.0), 0.0, 1.0);\n"
            + "}\n";

    /**
     * Puts each pixel of an HLG frame, which is a 2D texture of HLG values, through the colour
     * matrix, leaving it HLG. The matrix is applied to the pixel's sRGB values, as on an SDR
     * frame, carried on past white for highlights: within SDR's range the result is what the SDR
     * program gives, and a highlight stays brighter than white.
     */
    private static final String FRAGMENT_SHADER_HLG =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
            + "precision highp float;\n"
            + "#else\n"
            + "precision mediump float;\n"
            + "#endif\n"
            + "uniform sampler2D uTexture;\n"
            + "uniform mat4 uColorMatrix;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + HdrToneMap.EXTENDED_SRGB
            + "void main() {\n"
            + "  vec3 colour = hlgToExtendedSrgb(texture2D(uTexture, vTextureCoordinate).rgb);\n"
            + "  vec3 filtered = max((uColorMatrix * vec4(colour, 1.0)).rgb, 0.0);\n"
            + "  gl_FragColor = vec4(extendedSrgbToHlg(filtered), 1.0);\n"
            + "}\n";

    /** The colour matrix the next frame is drawn with, guarded by itself. */
    private final float[] mMatrix = ColorMatrix.identity();

    /** The program for an SDR frame in the camera's external texture, or 0 before starting. */
    private int mProgram;
    /** The location of the vertex position attribute. */
    private int mPositionHandle;
    /** The location of the texture coordinate attribute. */
    private int mTextureCoordinateHandle;
    /** The location of the camera texture's transform matrix. */
    private int mTextureMatrixHandle;
    /** The location of the colour matrix. */
    private int mColorMatrixHandle;
    /**
     * The program for an HLG frame in a 2D texture, or 0 until the first HLG frame. Built then
     * rather than on start, so a filter that is never handed HLG builds nothing more.
     */
    private int mHlgProgram;
    /** Whether the HLG program failed to build, after which HLG frames go through unfiltered. */
    private boolean mHlgFailed;
    /** The HLG program's vertex position attribute. */
    private int mHlgPositionHandle;
    /** The HLG program's texture coordinate attribute. */
    private int mHlgTextureCoordinateHandle;
    /** The HLG program's texture transform. */
    private int mHlgTextureMatrixHandle;
    /** The HLG program's colour matrix. */
    private int mHlgColorMatrixHandle;
    /** The quad's positions and texture coordinates, or null while the renderer is stopped. */
    @Nullable private FloatBuffer mVertices;
    /** Whether the program failed to build, after which frames go through unchanged. */
    private boolean mFailed;

    /** A filter that changes nothing until it is given a matrix. */
    public ColorFilter() {}

    /** A filter that starts with the given matrix. */
    public ColorFilter(@NonNull float[] matrix) {
        setMatrix(matrix);
    }

    /**
     * Changes what the filter does, from any thread. The array is copied, so changing it afterwards
     * changes nothing.
     */
    public void setMatrix(@NonNull float[] matrix) {
        if (matrix.length != ColorMatrix.SIZE) {
            throw new IllegalArgumentException("A colour matrix is " + ColorMatrix.SIZE
                    + " floats, not " + matrix.length);
        }
        synchronized (mMatrix) {
            System.arraycopy(matrix, 0, mMatrix, 0, ColorMatrix.SIZE);
        }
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
                        "Filter program would not link: " + GLES20.glGetProgramInfoLog(mProgram));
            }
            // Attached shaders are kept alive by the program and are of no further use to us.
            GLES20.glDeleteShader(vertexShader);
            GLES20.glDeleteShader(fragmentShader);

            mPositionHandle = GLES20.glGetAttribLocation(mProgram, "aPosition");
            mTextureCoordinateHandle = GLES20.glGetAttribLocation(mProgram, "aTextureCoordinate");
            mTextureMatrixHandle = GLES20.glGetUniformLocation(mProgram, "uTextureMatrix");
            mColorMatrixHandle = GLES20.glGetUniformLocation(mProgram, "uColorMatrix");

            float[] quad = GlMath.fullFrameQuad();
            mVertices = ByteBuffer.allocateDirect(quad.length * BYTES_PER_FLOAT)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            mVertices.put(quad).position(0);
        } catch (RuntimeException error) {
            // A driver that will not compile this is a driver the camera still has to work on.
            // The frame is drawn unfiltered rather than not at all.
            Log.w(TAG, "Unable to build the filter program; frames will go through unfiltered",
                    error);
            mFailed = true;
        }
    }

    /**
     * Builds the program for an HLG frame beside the SDR one, once. A driver that refuses it still
     * filters SDR; an HLG frame then goes through unfiltered.
     */
    private void startHlgProgram() {
        if (mHlgProgram != 0 || mHlgFailed) {
            return;
        }
        try {
            int vertexShader = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
            int fragmentShader = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER_HLG);
            int program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, vertexShader);
            GLES20.glAttachShader(program, fragmentShader);
            GLES20.glLinkProgram(program);
            int[] linked = new int[1];
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
            if (linked[0] == 0) {
                String log = GLES20.glGetProgramInfoLog(program);
                GLES20.glDeleteProgram(program);
                throw new IllegalStateException("HLG filter program would not link: " + log);
            }
            GLES20.glDeleteShader(vertexShader);
            GLES20.glDeleteShader(fragmentShader);
            mHlgPositionHandle = GLES20.glGetAttribLocation(program, "aPosition");
            mHlgTextureCoordinateHandle =
                    GLES20.glGetAttribLocation(program, "aTextureCoordinate");
            mHlgTextureMatrixHandle = GLES20.glGetUniformLocation(program, "uTextureMatrix");
            mHlgColorMatrixHandle = GLES20.glGetUniformLocation(program, "uColorMatrix");
            mHlgProgram = program;
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to build the HLG filter program; HDR frames go through unfiltered",
                    error);
            mHlgProgram = 0;
            mHlgFailed = true;
        }
    }

    @Override
    public boolean onDrawFrame(@NonNull GlFrame frame) {
        if (mFailed || mVertices == null) {
            return false;
        }
        boolean hlg = frame.getTextureTarget() == GLES20.GL_TEXTURE_2D;
        if (hlg) {
            startHlgProgram();
            if (mHlgProgram == 0) {
                return false;
            }
        }
        float[] colorMatrix = new float[ColorMatrix.SIZE];
        synchronized (mMatrix) {
            System.arraycopy(mMatrix, 0, colorMatrix, 0, ColorMatrix.SIZE);
        }
        int target = hlg ? GLES20.GL_TEXTURE_2D : GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
        int positionHandle = hlg ? mHlgPositionHandle : mPositionHandle;
        int textureCoordinateHandle = hlg ? mHlgTextureCoordinateHandle : mTextureCoordinateHandle;

        GLES20.glViewport(0, 0, frame.getWidth(), frame.getHeight());
        GLES20.glUseProgram(hlg ? mHlgProgram : mProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(target, frame.getTextureName());
        GLES20.glUniformMatrix4fv(hlg ? mHlgTextureMatrixHandle : mTextureMatrixHandle, 1, false,
                frame.getTextureMatrix(), 0);
        GLES20.glUniformMatrix4fv(hlg ? mHlgColorMatrixHandle : mColorMatrixHandle, 1, false,
                colorMatrix, 0);

        int stride = FLOATS_PER_VERTEX * BYTES_PER_FLOAT;
        mVertices.position(0);
        GLES20.glVertexAttribPointer(positionHandle, COORDINATES_PER_ATTRIBUTE,
                GLES20.GL_FLOAT, false, stride, mVertices);
        GLES20.glEnableVertexAttribArray(positionHandle);
        mVertices.position(COORDINATES_PER_ATTRIBUTE);
        GLES20.glVertexAttribPointer(textureCoordinateHandle, COORDINATES_PER_ATTRIBUTE,
                GLES20.GL_FLOAT, false, stride, mVertices);
        GLES20.glEnableVertexAttribArray(textureCoordinateHandle);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, VERTEX_COUNT);

        GLES20.glDisableVertexAttribArray(positionHandle);
        GLES20.glDisableVertexAttribArray(textureCoordinateHandle);
        GLES20.glBindTexture(target, 0);
        GLES20.glUseProgram(0);
        return true;
    }

    @Override
    public void onRendererStopped() {
        if (mProgram != 0) {
            GLES20.glDeleteProgram(mProgram);
            mProgram = 0;
        }
        if (mHlgProgram != 0) {
            GLES20.glDeleteProgram(mHlgProgram);
            mHlgProgram = 0;
        }
        mHlgFailed = false;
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
            throw new IllegalStateException("Filter shader would not compile: " + log);
        }
        return shader;
    }
}
