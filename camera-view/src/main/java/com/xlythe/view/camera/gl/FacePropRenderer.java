package com.xlythe.view.camera.gl;

import android.graphics.Bitmap;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.List;

/**
 * Draws a {@link FaceProp} on each face for a {@link FaceMask}, hidden where the face is in front
 * of it.
 *
 * <p>The camera's output surfaces have no depth buffer, so the props are drawn into a texture of
 * the frame's size that has one: each face first as depth alone, from the canonical face mesh
 * through the head's pose, then its prop, which the depth test hides behind the face. The
 * texture is then laid over the frame, premultiplied. Everything here runs on the renderer's
 * thread.</p>
 */
final class FacePropRenderer {
    /** The tag this logs under. */
    private static final String TAG = "FaceMask";

    /** The bytes in one float. */
    private static final int BYTES_PER_FLOAT = 4;

    /** The bytes in one short. */
    private static final int BYTES_PER_SHORT = 2;

    /** Places each vertex of a face or a prop through its matrix. */
    private static final String VERTEX_SHADER =
            "attribute vec4 aPosition;\n"
            + "attribute vec2 aTextureCoordinate;\n"
            + "uniform mat4 uMatrix;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "void main() {\n"
            + "  gl_Position = uMatrix * aPosition;\n"
            + "  vTextureCoordinate = aTextureCoordinate;\n"
            + "}\n";

    /** Writes depth only: colour is masked off while the face is drawn. */
    private static final String OCCLUDER_SHADER =
            "precision mediump float;\n"
            + "void main() {\n"
            + "  gl_FragColor = vec4(0.0);\n"
            + "}\n";

    /**
     * Paints the prop with its premultiplied texture, faded as the mask comes and goes. A
     * transparent texel writes no depth, so the prop shows through its own clear parts.
     */
    private static final String PROP_SHADER =
            "precision mediump float;\n"
            + "uniform sampler2D uTexture;\n"
            + "uniform float uOpacity;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "void main() {\n"
            + "  vec4 colour = texture2D(uTexture, vTextureCoordinate);\n"
            + "  if (colour.a < 0.004) {\n"
            + "    discard;\n"
            + "  }\n"
            + "  gl_FragColor = colour * uOpacity;\n"
            + "}\n";

    /** The program that writes the face's depth, or 0 before {@link #start}. */
    private int mOccluderProgram;
    /** Where the occluder's positions go in. */
    private int mOccluderPosition;
    /** Where the occluder's matrix goes in. */
    private int mOccluderMatrix;
    /** The program that paints the prop, or 0 before {@link #start}. */
    private int mPropProgram;
    /** Where the prop's positions go in. */
    private int mPropPosition;
    /** Where the prop's texture coordinates go in. */
    private int mPropTextureCoordinate;
    /** Where the prop's matrix goes in. */
    private int mPropMatrix;
    /** Where the prop's sampler goes in. */
    private int mPropTexture;
    /** Where the prop's opacity goes in. */
    private int mPropOpacity;
    /** Lays the props' texture over the frame. */
    @Nullable private Texture2dProgram mComposite;

    /** The framebuffer the props are drawn into, or 0 before the first. */
    private int mFramebuffer;
    /** The framebuffer's colour texture. */
    private int mColorTexture;
    /** The framebuffer's depth renderbuffer. */
    private int mDepthBuffer;
    /** The framebuffer's width, which follows the frame's. */
    private int mWidth;
    /** The framebuffer's height. */
    private int mHeight;

    /** The texture the prop's texture is uploaded into, or 0 before the first. */
    private int mPropTextureName;
    /** The prop whose buffers and texture are made, or null. */
    @Nullable private FaceProp mPreparedProp;
    /** The prop's positions, in native memory. */
    @Nullable private FloatBuffer mPropPositions;
    /** The prop's texture coordinates, in native memory. */
    @Nullable private FloatBuffer mPropTextureCoordinates;
    /** The prop's triangles, in native memory. */
    @Nullable private ShortBuffer mPropTriangles;

    /** The mesh whose occluder buffers are made, or null. */
    @Nullable private FaceTopology mPreparedTopology;
    /** The canonical face's positions, in native memory. */
    @Nullable private FloatBuffer mFacePositions;
    /** The canonical face's triangles, in native memory. */
    @Nullable private ShortBuffer mFaceTriangles;

    /** Whether something would not build, after which props are left undrawn. */
    private boolean mFailed;

    /** Builds the programs, on the renderer's thread. A driver that refuses them draws no props. */
    void start() {
        try {
            mOccluderProgram = link(VERTEX_SHADER, OCCLUDER_SHADER);
            mOccluderPosition = GLES20.glGetAttribLocation(mOccluderProgram, "aPosition");
            mOccluderMatrix = GLES20.glGetUniformLocation(mOccluderProgram, "uMatrix");
            mPropProgram = link(VERTEX_SHADER, PROP_SHADER);
            mPropPosition = GLES20.glGetAttribLocation(mPropProgram, "aPosition");
            mPropTextureCoordinate =
                    GLES20.glGetAttribLocation(mPropProgram, "aTextureCoordinate");
            mPropMatrix = GLES20.glGetUniformLocation(mPropProgram, "uMatrix");
            mPropTexture = GLES20.glGetUniformLocation(mPropProgram, "uTexture");
            mPropOpacity = GLES20.glGetUniformLocation(mPropProgram, "uOpacity");
            mComposite = new Texture2dProgram();
            mFailed = false;
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to build the face prop programs; props won't be drawn", error);
            mFailed = true;
        }
    }

    /**
     * Draws the prop on each face that has a pose, over what the frame holds now.
     *
     * @param opacity how far the mask has come in, from 0 to 1
     * @param scale how much larger the mask is drawn as it grows onto the face
     */
    void draw(@NonNull GlFrame frame, @NonNull TrackedFaces faces, @NonNull FaceProp prop,
            float opacity, float scale) {
        if (mFailed || mPropProgram == 0 || prop.getTexture().isRecycled()
                || !anyPosed(faces.getTransforms())) {
            return;
        }
        int width = frame.getWidth();
        int height = frame.getHeight();
        int[] bound = new int[1];
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, bound, 0);
        if (!prepareFramebuffer(width, height)) {
            return;
        }
        prepareProp(prop);
        prepareFace(faces.getTopology());

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mFramebuffer);
        GLES20.glViewport(0, 0, width, height);
        GLES20.glClearColor(0f, 0f, 0f, 0f);
        GLES20.glClearDepthf(1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        GLES20.glDepthFunc(GLES20.GL_LEQUAL);
        GLES20.glDisable(GLES20.GL_BLEND);

        List<float[]> transforms = faces.getTransforms();
        for (int f = 0; f < transforms.size(); f++) {
            float[] transform = transforms.get(f);
            if (transform.length != TrackedFaces.MATRIX_SIZE) {
                continue;
            }
            float[] matrix = FacePropGeometry.faceToClip(transform, faces, width, height, scale);
            drawFace(matrix, faces.getTopology());
            drawProp(matrix, prop, opacity);
        }

        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bound[0]);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        Texture2dProgram composite = mComposite;
        if (composite != null) {
            composite.draw(mColorTexture, GlMath.identity(), new int[] {0, 0, width, height});
        }
        GLES20.glDisable(GLES20.GL_BLEND);
    }

    /** Lets go of everything made in the renderer's context, which is going. */
    void stop() {
        if (mOccluderProgram != 0) {
            GLES20.glDeleteProgram(mOccluderProgram);
            mOccluderProgram = 0;
        }
        if (mPropProgram != 0) {
            GLES20.glDeleteProgram(mPropProgram);
            mPropProgram = 0;
        }
        if (mComposite != null) {
            mComposite.release();
            mComposite = null;
        }
        releaseFramebuffer();
        if (mPropTextureName != 0) {
            GLES20.glDeleteTextures(1, new int[] {mPropTextureName}, 0);
            mPropTextureName = 0;
        }
        mPreparedProp = null;
        mPropPositions = null;
        mPropTextureCoordinates = null;
        mPropTriangles = null;
        mPreparedTopology = null;
        mFacePositions = null;
        mFaceTriangles = null;
    }

    /** Writes the face's depth: the canonical mesh through the head's pose, colour masked off. */
    private void drawFace(@NonNull float[] matrix, @NonNull FaceTopology topology) {
        FloatBuffer positions = mFacePositions;
        ShortBuffer triangles = mFaceTriangles;
        if (positions == null || triangles == null) {
            return;
        }
        GLES20.glColorMask(false, false, false, false);
        GLES20.glUseProgram(mOccluderProgram);
        GLES20.glUniformMatrix4fv(mOccluderMatrix, 1, false, matrix, 0);
        positions.position(0);
        GLES20.glVertexAttribPointer(mOccluderPosition, 3, GLES20.GL_FLOAT, false, 0, positions);
        GLES20.glEnableVertexAttribArray(mOccluderPosition);
        triangles.position(0);
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, topology.getTriangleCount() * 3,
                GLES20.GL_UNSIGNED_SHORT, triangles);
        GLES20.glDisableVertexAttribArray(mOccluderPosition);
        GLES20.glColorMask(true, true, true, true);
    }

    /** Paints the prop through the head's pose, where the face's depth lets it show. */
    private void drawProp(@NonNull float[] matrix, @NonNull FaceProp prop, float opacity) {
        FloatBuffer positions = mPropPositions;
        FloatBuffer coordinates = mPropTextureCoordinates;
        ShortBuffer triangles = mPropTriangles;
        if (positions == null || coordinates == null || triangles == null) {
            return;
        }
        GLES20.glUseProgram(mPropProgram);
        GLES20.glUniformMatrix4fv(mPropMatrix, 1, false, matrix, 0);
        GLES20.glUniform1f(mPropOpacity, opacity);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mPropTextureName);
        GLES20.glUniform1i(mPropTexture, 0);
        positions.position(0);
        GLES20.glVertexAttribPointer(mPropPosition, 3, GLES20.GL_FLOAT, false, 0, positions);
        GLES20.glEnableVertexAttribArray(mPropPosition);
        coordinates.position(0);
        GLES20.glVertexAttribPointer(mPropTextureCoordinate, 2, GLES20.GL_FLOAT, false, 0,
                coordinates);
        GLES20.glEnableVertexAttribArray(mPropTextureCoordinate);
        triangles.position(0);
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, prop.getTriangles().length,
                GLES20.GL_UNSIGNED_SHORT, triangles);
        GLES20.glDisableVertexAttribArray(mPropPosition);
        GLES20.glDisableVertexAttribArray(mPropTextureCoordinate);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glUseProgram(0);
    }

    /**
     * Makes, or remakes at a new size, the framebuffer the props are drawn into: a colour texture
     * and a 16-bit depth buffer, which every GL ES 2 device can attach.
     *
     * @return whether it is complete
     */
    private boolean prepareFramebuffer(int width, int height) {
        if (mFramebuffer != 0 && width == mWidth && height == mHeight) {
            return true;
        }
        releaseFramebuffer();
        int[] names = new int[1];
        GLES20.glGenFramebuffers(1, names, 0);
        mFramebuffer = names[0];
        GLES20.glGenTextures(1, names, 0);
        mColorTexture = names[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mColorTexture);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glGenRenderbuffers(1, names, 0);
        mDepthBuffer = names[0];
        GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, mDepthBuffer);
        GLES20.glRenderbufferStorage(GLES20.GL_RENDERBUFFER, GLES20.GL_DEPTH_COMPONENT16, width,
                height);
        GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, 0);

        int[] bound = new int[1];
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, bound, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mFramebuffer);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, mColorTexture, 0);
        GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_DEPTH_ATTACHMENT,
                GLES20.GL_RENDERBUFFER, mDepthBuffer);
        int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bound[0]);
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            Log.w(TAG, "The face prop framebuffer is incomplete (" + status + "); props won't"
                    + " be drawn");
            releaseFramebuffer();
            mFailed = true;
            return false;
        }
        mWidth = width;
        mHeight = height;
        return true;
    }

    private void releaseFramebuffer() {
        if (mFramebuffer != 0) {
            GLES20.glDeleteFramebuffers(1, new int[] {mFramebuffer}, 0);
            mFramebuffer = 0;
        }
        if (mColorTexture != 0) {
            GLES20.glDeleteTextures(1, new int[] {mColorTexture}, 0);
            mColorTexture = 0;
        }
        if (mDepthBuffer != 0) {
            GLES20.glDeleteRenderbuffers(1, new int[] {mDepthBuffer}, 0);
            mDepthBuffer = 0;
        }
        mWidth = 0;
        mHeight = 0;
    }

    /** Makes the prop's buffers and uploads its texture, unless they were made for it already. */
    private void prepareProp(@NonNull FaceProp prop) {
        if (prop == mPreparedProp) {
            return;
        }
        mPreparedProp = prop;
        mPropPositions = floats(prop.getPositions());
        mPropTextureCoordinates = floats(prop.getTextureCoordinates());
        mPropTriangles = shorts(prop.getTriangles());
        if (mPropTextureName == 0) {
            int[] names = new int[1];
            GLES20.glGenTextures(1, names, 0);
            mPropTextureName = names[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mPropTextureName);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
                    GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
                    GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
                    GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
                    GLES20.GL_CLAMP_TO_EDGE);
        }
        Bitmap texture = prop.getTexture();
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mPropTextureName);
        // Top row first, so a texture coordinate's v, from the top, is the t to read it with.
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, texture, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
    }

    /** Makes the canonical face's buffers, unless they were made for this mesh already. */
    private void prepareFace(@NonNull FaceTopology topology) {
        if (topology == mPreparedTopology) {
            return;
        }
        mPreparedTopology = topology;
        if (!topology.hasPositions()) {
            // Without the face's shape, nothing hides the prop.
            mFacePositions = null;
            mFaceTriangles = null;
            return;
        }
        mFacePositions = floats(topology.getPositions());
        short[] triangles = new short[topology.getTriangleCount() * 3];
        for (int t = 0; t < topology.getTriangleCount(); t++) {
            for (int corner = 0; corner < 3; corner++) {
                triangles[t * 3 + corner] = (short) topology.getVertex(t, corner);
            }
        }
        mFaceTriangles = shorts(triangles);
    }

    /** The prop is drawn into its own framebuffer, which is made once per size. */
    @VisibleForTesting
    int framebuffer() {
        return mFramebuffer;
    }

    private static boolean anyPosed(@NonNull List<float[]> transforms) {
        for (float[] transform : transforms) {
            if (transform.length == TrackedFaces.MATRIX_SIZE) {
                return true;
            }
        }
        return false;
    }

    @NonNull
    private static FloatBuffer floats(@NonNull float[] values) {
        FloatBuffer buffer = ByteBuffer.allocateDirect(values.length * BYTES_PER_FLOAT)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        buffer.put(values).position(0);
        return buffer;
    }

    @NonNull
    private static ShortBuffer shorts(@NonNull short[] values) {
        ShortBuffer buffer = ByteBuffer.allocateDirect(values.length * BYTES_PER_SHORT)
                .order(ByteOrder.nativeOrder()).asShortBuffer();
        buffer.put(values).position(0);
        return buffer;
    }

    /** Compiles and links a program from two shaders. */
    private static int link(@NonNull String vertexSource, @NonNull String fragmentSource) {
        int vertexShader = OesTextureProgram.compile(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fragmentShader = OesTextureProgram.compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES20.glCreateProgram();
        if (program == 0) {
            throw new IllegalStateException("GL would not create a program");
        }
        GLES20.glAttachShader(program, vertexShader);
        GLES20.glAttachShader(program, fragmentShader);
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] != GLES20.GL_TRUE) {
            String log = GLES20.glGetProgramInfoLog(program);
            GLES20.glDeleteProgram(program);
            throw new IllegalStateException("A face prop program would not link: " + log);
        }
        GLES20.glDeleteShader(vertexShader);
        GLES20.glDeleteShader(fragmentShader);
        return program;
    }
}
