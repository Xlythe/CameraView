package com.xlythe.view.camera.gl;

import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * The first of a look's two passes when it has halation: the frame's highlights, averaged into a
 * map an eighth of the output's size each way, which {@link LookShader}'s glow then reads in a
 * disc around each pixel. {@link Look#apply} builds the same map from a still.
 *
 * <p>Each texel of the map reads sixteen points of the frame, each between two by two pixels, so
 * it holds the average of its whole square: a light a few pixels across glows on every frame
 * rather than when a sparse read happens to land on it.</p>
 *
 * <p>The program and the map are made the first time a look with halation is drawn, so a
 * renderer whose looks have none builds nothing more. Every method runs on the render thread
 * with the context current.</p>
 */
final class HalationPass {
    /** The tag this logs under. */
    private static final String TAG = "HalationPass";

    /** The bytes in one float of the vertex buffer. */
    private static final int BYTES_PER_FLOAT = 4;
    /** The floats in each attribute: x and y, or s and t. */
    private static final int COORDINATES_PER_ATTRIBUTE = 2;
    /** The floats in each vertex: a position and a texture coordinate. */
    private static final int FLOATS_PER_VERTEX = 4;
    /** The vertices in the quad that covers the map. */
    private static final int VERTEX_COUNT = 4;

    /** Positions the quad and passes on the camera coordinate of each texel's middle. */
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
     * Averages how far past the threshold the frame is over a texel's square: four by four
     * reads, each on the corner between two by two pixels. The program defines
     * {@code highlightSource}, which reads the frame as SDR.
     */
    private static final String AVERAGE =
            // one output pixel across, and one up, in the camera texture's coordinates
            "uniform vec4 uAxes;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "void main() {\n"
            + "  float sum = 0.0;\n"
            + "  for (int i = 0; i < 4; i++) {\n"
            + "    for (int j = 0; j < 4; j++) {\n"
            + "      vec2 pixels = vec2(float(i) * 2.0 - 3.0, float(j) * 2.0 - 3.0);\n"
            + "      vec2 at = vTextureCoordinate + uAxes.xy * pixels.x + uAxes.zw * pixels.y;\n"
            + "      float luma = dot(highlightSource(at), vec3(0.299, 0.587, 0.114));\n"
            + "      sum += max(luma - " + Look.HALATION_THRESHOLD + ", 0.0) / "
            + (1 - Look.HALATION_THRESHOLD) + ";\n"
            + "    }\n"
            + "  }\n"
            + "  gl_FragColor = vec4(sum / 16.0, 0.0, 0.0, 1.0);\n"
            + "}\n";

    /** The highlight map of a camera frame, in the camera's external texture. */
    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
            + LookShader.PRECISION
            + "uniform samplerExternalOES uTexture;\n"
            + "vec3 highlightSource(vec2 at) {\n"
            + "  return texture2D(uTexture, at).rgb;\n"
            + "}\n"
            + AVERAGE;

    /** The same for an HLG frame, a 2D texture, read as an SDR output of it shows it. */
    private static final String FRAGMENT_SHADER_HLG =
            LookShader.PRECISION
            + "uniform sampler2D uTexture;\n"
            + HdrToneMap.TO_SDR
            + "vec3 highlightSource(vec2 at) {\n"
            + "  return hlgToSdr(texture2D(uTexture, at).rgb);\n"
            + "}\n"
            + AVERAGE;

    /** Whether frames are HLG 2D textures rather than the camera's external one. */
    private final boolean mHlg;

    /** The compiled program, or 0 before {@link #start} or after it failed. */
    private int mProgram;
    /** The location of the vertex position attribute. */
    private int mPositionHandle;
    /** The location of the texture coordinate attribute. */
    private int mTextureCoordinateHandle;
    /** The location of the camera texture's transform matrix. */
    private int mTextureMatrixHandle;
    /** The location of the camera texture sampler. */
    private int mTextureHandle;
    /** The location of the pixel steps across and up. */
    private int mAxesHandle;
    /** The quad's positions and texture coordinates, or null before {@link #start}. */
    private FloatBuffer mVertices;
    /** The map's texture, or 0 until the first frame sizes it. */
    private int mMap;
    /** The framebuffer that draws into the map, or 0 until the first frame. */
    private int mFramebuffer;
    /** The map's size, in texels. */
    private int mMapWidth;
    private int mMapHeight;
    /** Whether the pass can't run here, after which looks draw without halation. */
    private boolean mFailed;

    /**
     * @param hlg whether frames are HLG 2D textures rather than the camera's external one
     */
    HalationPass(boolean hlg) {
        mHlg = hlg;
    }

    /** Builds the program. A driver that refuses it leaves looks to draw without halation. */
    private void start() {
        try {
            mProgram = link(VERTEX_SHADER, mHlg ? FRAGMENT_SHADER_HLG : FRAGMENT_SHADER);
            mPositionHandle = GLES20.glGetAttribLocation(mProgram, "aPosition");
            mTextureCoordinateHandle = GLES20.glGetAttribLocation(mProgram, "aTextureCoordinate");
            mTextureMatrixHandle = GLES20.glGetUniformLocation(mProgram, "uTextureMatrix");
            mTextureHandle = GLES20.glGetUniformLocation(mProgram, "uTexture");
            mAxesHandle = GLES20.glGetUniformLocation(mProgram, "uAxes");
            float[] quad = GlMath.fullFrameQuad();
            mVertices = ByteBuffer.allocateDirect(quad.length * BYTES_PER_FLOAT)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            mVertices.put(quad).position(0);
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to build the halation program; looks will draw without it",
                    error);
            mFailed = true;
        }
    }

    /**
     * Draws a frame's highlight map, then puts back the framebuffer and viewport it found.
     *
     * @return the map's texture, or 0 where halation can't be drawn here
     */
    int render(@NonNull GlFrame frame) {
        if (mProgram == 0 && !mFailed) {
            start();
        }
        if (mFailed) {
            return 0;
        }
        int[] bound = new int[1];
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, bound, 0);
        if (!size(Look.mapSize(frame.getWidth()), Look.mapSize(frame.getHeight()))) {
            return 0;
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mFramebuffer);
        GLES20.glViewport(0, 0, mMapWidth, mMapHeight);
        GLES20.glUseProgram(mProgram);
        int target = mHlg ? GLES20.GL_TEXTURE_2D : GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(target, frame.getTextureName());
        GLES20.glUniform1i(mTextureHandle, 0);
        float[] matrix = frame.getTextureMatrix();
        GLES20.glUniformMatrix4fv(mTextureMatrixHandle, 1, false, matrix, 0);
        GLES20.glUniform4fv(mAxesHandle, 1, axes(matrix, frame.getWidth(), frame.getHeight()), 0);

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
        GLES20.glBindTexture(target, 0);
        GLES20.glUseProgram(0);

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bound[0]);
        GLES20.glViewport(0, 0, frame.getWidth(), frame.getHeight());
        return mMap;
    }

    /** Compiles and links a program, or throws. */
    private static int link(@NonNull String vertexSource, @NonNull String fragmentSource) {
        int vertexShader = OesTextureProgram.compile(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fragmentShader = OesTextureProgram.compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertexShader);
        GLES20.glAttachShader(program, fragmentShader);
        GLES20.glLinkProgram(program);
        // Attached shaders are kept alive by the program and are of no further use to us.
        GLES20.glDeleteShader(vertexShader);
        GLES20.glDeleteShader(fragmentShader);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(program);
            GLES20.glDeleteProgram(program);
            throw new IllegalStateException("The halation program would not link: " + log);
        }
        return program;
    }

    /**
     * One output pixel across, then one up, in a camera texture's coordinates: the turn and
     * scale of its transform, over the output's size.
     */
    @VisibleForTesting
    @NonNull
    static float[] axes(@NonNull float[] textureMatrix, int width, int height) {
        return new float[] {textureMatrix[0] / width, textureMatrix[1] / width,
                textureMatrix[4] / height, textureMatrix[5] / height};
    }

    /** Makes the map and its framebuffer at a size, or keeps them if they're that size. */
    private boolean size(int width, int height) {
        if (mMap != 0 && width == mMapWidth && height == mMapHeight) {
            return true;
        }
        releaseMap();
        int[] names = new int[1];
        GLES20.glGenTextures(1, names, 0);
        mMap = names[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mMap);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glGenFramebuffers(1, names, 0);
        mFramebuffer = names[0];
        int[] bound = new int[1];
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, bound, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mFramebuffer);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, mMap, 0);
        int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bound[0]);
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            Log.w(TAG, "The halation map can't be drawn into (" + status
                    + "); looks will draw without it");
            releaseMap();
            mFailed = true;
            return false;
        }
        mMapWidth = width;
        mMapHeight = height;
        return true;
    }

    /** Deletes the program, the map and its framebuffer; the next render builds them again. */
    void stop() {
        if (mProgram != 0) {
            GLES20.glDeleteProgram(mProgram);
            mProgram = 0;
        }
        releaseMap();
        mVertices = null;
        mFailed = false;
    }

    private void releaseMap() {
        if (mFramebuffer != 0) {
            GLES20.glDeleteFramebuffers(1, new int[] {mFramebuffer}, 0);
            mFramebuffer = 0;
        }
        if (mMap != 0) {
            GLES20.glDeleteTextures(1, new int[] {mMap}, 0);
            mMap = 0;
        }
        mMapWidth = 0;
        mMapHeight = 0;
    }
}
