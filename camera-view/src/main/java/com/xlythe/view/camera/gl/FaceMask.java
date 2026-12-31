package com.xlythe.view.camera.gl;

import android.graphics.Bitmap;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

import java.io.File;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Paints a texture onto every face the camera sees, following the face as it turns, in the
 * preview, the recording and the pictures. Put it on the camera with
 * {@link com.xlythe.view.camera.CameraView#applyFaceMask}, and on a picture already taken
 * with {@link com.xlythe.view.camera.edit.PictureEdits.Builder#setFaceMask}.
 *
 * <p>The texture is wrapped over a 3D mesh of the face, so it is painted the way MediaPipe's
 * canonical face mesh unwraps a face: the front of the face flat, forehead at the top, chin at
 * the bottom and the subject's right eye on the left, as a camera facing them sees it. MediaPipe
 * publishes that layout as {@code canonical_face_model_uv_visualization.png}; paint over it.
 * Transparent parts of the texture leave the face as it is.</p>
 *
 * <p>Faces are found by MediaPipe's face landmarker, which the app adds:
 * {@code com.google.mediapipe:tasks-vision}, and the model, {@code face_landmarker.task}, which
 * Google publishes with the face landmarker's documentation. Put the model in the app's assets
 * under {@link #DEFAULT_MODEL_ASSET}, or say where it is with {@link #setModel(String)} or
 * {@link #setModel(File)}. Without either, the mask reports itself unavailable rather than
 * starting.</p>
 *
 * <p>Faces are found slower than frames arrive, so the newest faces are drawn with the newest
 * frame, and the mask trails a face that moves quickly. A picture is drawn with the faces found
 * nearest to it instead.</p>
 *
 * <p>A mask can change with the face's expression: {@link #setExpressionTexture} gives a blink,
 * a smile, an open mouth or raised brows a texture of their own, laid out as the mask's is, which
 * fades in over it as far as the face makes that expression.</p>
 *
 * <p>A mask can also put a 3D {@link FaceProp} on each head, as glasses or a hat sit on one:
 * {@link #setProp}. It turns and tilts with the head, and the face hides the parts of it behind
 * the face.</p>
 */
public final class FaceMask implements FrameRenderer {
    /** Where the model is looked for in the app's assets unless {@link #setModel} says. */
    public static final String DEFAULT_MODEL_ASSET = "face_landmarker.task";

    /** The texture is drawn over the face, covering it where it is opaque. */
    public static final int BLEND_NORMAL = 0;
    /**
     * The texture darkens the face by its colour, keeping the face's own light and shade, as
     * face paint or make-up does. White leaves the face as it is.
     */
    public static final int BLEND_MULTIPLY = 1;
    /** The texture lightens the face by its colour, as a glow does. Black leaves it as it is. */
    public static final int BLEND_SCREEN = 2;

    /** How the texture is combined with the face beneath it. */
    @IntDef({BLEND_NORMAL, BLEND_MULTIPLY, BLEND_SCREEN})
    @Retention(RetentionPolicy.SOURCE)
    public @interface BlendMode {}

    /** Both eyes closed. A wink, one eye closed, isn't a blink. */
    public static final int EXPRESSION_BLINK = 0;
    /** A smile, with both corners of the mouth drawn up. */
    public static final int EXPRESSION_SMILE = 1;
    /** The mouth open, the jaw dropped. */
    public static final int EXPRESSION_MOUTH_OPEN = 2;
    /** The eyebrows raised. */
    public static final int EXPRESSION_BROWS_RAISED = 3;

    /** An expression a face makes, which can show a texture of its own. */
    @IntDef({EXPRESSION_BLINK, EXPRESSION_SMILE, EXPRESSION_MOUTH_OPEN, EXPRESSION_BROWS_RAISED})
    @Retention(RetentionPolicy.SOURCE)
    public @interface Expression {}

    /** How many expressions there are, each with a strength in every face found. */
    public static final int EXPRESSION_COUNT = 4;

    /** The tag this logs under. */
    private static final String TAG = "FaceMask";
    /** How many sets of faces are kept for a picture to be drawn with the nearest. */
    private static final int RECENT_FACES = 8;
    /**
     * The furthest faces may be from a frame and still be drawn with it as the nearest; beyond,
     * the newest are.
     */
    private static final long MAX_FACES_GAP_NANOS = 1_000_000_000L;

    /** The bytes in one float. */
    private static final int BYTES_PER_FLOAT = 4;
    /** The bytes in one short. */
    private static final int BYTES_PER_SHORT = 2;
    /** The floats in each vertex: a clip-space x and y, then the texture's s and t. */
    private static final int FLOATS_PER_VERTEX = 4;
    /** The floats in each attribute. */
    private static final int COORDINATES_PER_ATTRIBUTE = 2;

    /** Places each vertex and passes its texture coordinate on. */
    private static final String VERTEX_SHADER =
            "attribute vec4 aPosition;\n"
            + "attribute vec4 aTextureCoordinate;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "void main() {\n"
            + "  gl_Position = aPosition;\n"
            + "  vTextureCoordinate = aTextureCoordinate.xy;\n"
            + "}\n";

    /**
     * Reads the texture, faded into each expression's as far as the face makes it, which the
     * blend function then combines with the frame beneath. The textures are premultiplied, so
     * mixing them fades their colour and coverage together.
     */
    private static final String FRAGMENT_SHADER =
            "precision mediump float;\n"
            + "uniform sampler2D uTexture;\n"
            + "uniform sampler2D uExpression0;\n"
            + "uniform sampler2D uExpression1;\n"
            + "uniform sampler2D uExpression2;\n"
            + "uniform sampler2D uExpression3;\n"
            // how far the face makes each expression that has a texture, from 0 to 1
            + "uniform vec4 uStrengths;\n"
            + "uniform float uOpacity;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "void main() {\n"
            + "  vec2 at = vTextureCoordinate;\n"
            + "  vec4 colour = texture2D(uTexture, at);\n"
            + "  colour = mix(colour, texture2D(uExpression0, at), uStrengths.x);\n"
            + "  colour = mix(colour, texture2D(uExpression1, at), uStrengths.y);\n"
            + "  colour = mix(colour, texture2D(uExpression2, at), uStrengths.z);\n"
            + "  colour = mix(colour, texture2D(uExpression3, at), uStrengths.w);\n"
            + "  gl_FragColor = colour * uOpacity;\n"
            + "}\n";

    /** The texture set, kept so a renderer that starts again uploads it again. */
    @NonNull private volatile Bitmap mTexture;
    /** The newest texture, waiting to be uploaded at the next frame, or null. */
    private final AtomicReference<Bitmap> mPendingTexture = new AtomicReference<>();
    /** Each expression's texture, by {@link Expression}, or null for none. */
    private final AtomicReferenceArray<Bitmap> mExpressionTextures =
            new AtomicReferenceArray<>(EXPRESSION_COUNT);
    /** Each expression's texture that changed since the last frame, kept until it's uploaded. */
    private final AtomicReferenceArray<Bitmap> mPendingExpressions =
            new AtomicReferenceArray<>(EXPRESSION_COUNT);
    /** Each expression whose texture was taken away since the last frame. */
    private final boolean[] mExpressionCleared = new boolean[EXPRESSION_COUNT];
    /** How the texture is combined with the face. */
    @BlendMode private volatile int mBlendMode = BLEND_NORMAL;
    /** The 3D model put on each head, or null for none. */
    @Nullable private volatile FaceProp mProp;
    /** Draws {@link #mProp} on each head, hidden behind the face. Render thread only. */
    private final FacePropRenderer mPropRenderer = new FacePropRenderer();
    /** The model's path in the app's assets, or null when {@link #mModelFile} names it. */
    @Nullable private volatile String mModelAsset = DEFAULT_MODEL_ASSET;
    /** The model's file, or null when {@link #mModelAsset} names it. */
    @Nullable private volatile File mModelFile;
    /**
     * The newest faces, oldest first, guarded by itself: the newest are drawn with each preview
     * frame, and a picture with whichever were found nearest to it.
     */
    private final ArrayDeque<TrackedFaces> mRecentFaces = new ArrayDeque<>();
    /** Whether the camera finds faces for this mask, which pictures then wait on. */
    private volatile boolean mTrackedByCamera;

    /** The compiled program, or 0 before the renderer starts. */
    private int mProgram;
    /** The location of the vertex position attribute. */
    private int mPositionHandle;
    /** The location of the texture coordinate attribute. */
    private int mTextureCoordinateHandle;
    /** The location of the texture sampler. */
    private int mTextureHandle;
    /** The shader's opacity, premultiplied into the texture, as the mask comes and goes. */
    private int mOpacityHandle;
    /** The location of each expression's sampler. */
    private final int[] mExpressionHandles = new int[EXPRESSION_COUNT];
    /** The location of the expressions' strengths. */
    private int mStrengthsHandle;
    /** The 2D texture each expression's texture is uploaded into, or 0 for none. */
    private final int[] mExpressionNames = new int[EXPRESSION_COUNT];
    /** The 2D texture the mask's texture is uploaded into. */
    private int mTextureName;
    /** Whether {@link #mTextureName} holds the texture yet. */
    private boolean mTextureUploaded;
    /** Whether the program failed to build, after which frames go through unchanged. */
    private boolean mFailed;
    /** How the mask comes and goes as faces are found and lost. */
    private final FaceMaskMotion mMotion = new FaceMaskMotion();
    /** The faces last found, which the mask lets go of once they are lost, or null. */
    @Nullable private TrackedFaces mShownFaces;
    /** The system's animator duration scale, which the mask's motion is timed by. */
    private volatile float mDurationScale = 1f;
    /** Each vertex's position and texture coordinate, sized for the mesh last drawn. */
    @Nullable private FloatBuffer mVertices;
    /** The triangles to draw, sized for the mesh last drawn. */
    @Nullable private ShortBuffer mIndices;
    /** Lays each face out, made for the mesh last drawn. Render thread only. */
    @Nullable private FaceMeshGeometry mGeometry;
    /** The mesh {@link #mGeometry} and the buffers were made for. */
    @Nullable private FaceTopology mGeometryTopology;

    /**
     * @param texture what is painted on each face, laid out as MediaPipe's canonical face mesh
     *     is. It is read at the next frame and again whenever the camera reopens, so keep it valid
     *     while it is set; it is never recycled for you.
     */
    public FaceMask(@NonNull Bitmap texture) {
        mTexture = texture;
        mPendingTexture.set(texture);
    }

    /** Replaces what is painted on each face, from the next frame. See {@link #FaceMask}. */
    public void setTexture(@NonNull Bitmap texture) {
        mTexture = texture;
        mPendingTexture.set(texture);
    }

    /** What is painted on each face. */
    @NonNull
    public Bitmap getTexture() {
        return mTexture;
    }

    /**
     * Shows another texture as a face makes an expression, faded in over the mask's own as far
     * as the face makes it: half a smile shows a smile's texture half. Laid out as the mask's
     * texture is, and kept valid while it's set, as that is. Each face is drawn with its own
     * expressions.
     *
     * @param texture the expression's texture, or null to take it away
     */
    public void setExpressionTexture(@Expression int expression, @Nullable Bitmap texture) {
        synchronized (mExpressionCleared) {
            mExpressionTextures.set(expression, texture);
            mPendingExpressions.set(expression, texture);
            mExpressionCleared[expression] = texture == null;
        }
    }

    /** The texture an expression shows, or null for none. */
    @Nullable
    public Bitmap getExpressionTexture(@Expression int expression) {
        return mExpressionTextures.get(expression);
    }

    /**
     * Puts a 3D model on each head, as well as the texture on each face, from the next frame,
     * or takes it off with null. It turns and tilts with the head, and the face hides the parts
     * of it behind the face. See {@link FaceProp} for where it sits.
     *
     * <p>A mask that should show only the prop can be given a transparent texture.</p>
     */
    public void setProp(@Nullable FaceProp prop) {
        mProp = prop;
    }

    /** The 3D model put on each head, or null for none. */
    @Nullable
    public FaceProp getProp() {
        return mProp;
    }

    /** How the texture is combined with the face beneath it, {@link #BLEND_NORMAL} by default. */
    public void setBlendMode(@BlendMode int mode) {
        mBlendMode = mode;
    }

    @BlendMode
    public int getBlendMode() {
        return mBlendMode;
    }

    /**
     * Where the face landmarker's model is in the app's assets, if not at
     * {@link #DEFAULT_MODEL_ASSET}. Read when the mask starts.
     */
    public void setModel(@NonNull String assetPath) {
        mModelAsset = assetPath;
        mModelFile = null;
    }

    /** The face landmarker's model, as a file the app has downloaded. Read when the mask starts. */
    public void setModel(@NonNull File file) {
        mModelFile = file;
        mModelAsset = null;
    }

    /**
     * The model's path in the app's assets, or null when it is a file.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @Nullable
    public String getModelAsset() {
        return mModelAsset;
    }

    /**
     * The model's file, or null when it is in the app's assets.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @Nullable
    public File getModelFile() {
        return mModelFile;
    }

    /**
     * The newest faces, from any thread. They replace any not yet drawn; an empty set takes the
     * mask off until a face is found again.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public void setFaces(@NonNull TrackedFaces faces) {
        synchronized (mRecentFaces) {
            mRecentFaces.addLast(faces);
            while (mRecentFaces.size() > RECENT_FACES) {
                mRecentFaces.removeFirst();
            }
        }
    }

    /**
     * The system's animator duration scale, which the mask's motion is timed by; 0, as with
     * animations off, puts it on and takes it off at once.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public void setDurationScale(float durationScale) {
        mDurationScale = durationScale;
    }

    /**
     * Whether the camera finds faces for this mask, so a picture waits, within a bound, for the
     * faces found at its own moment.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public void setTrackedByCamera(boolean tracked) {
        mTrackedByCamera = tracked;
        if (!tracked) {
            // Faces found on one camera session say nothing of the next.
            synchronized (mRecentFaces) {
                mRecentFaces.clear();
            }
        }
    }

    /**
     * Whether a picture taken at a time can be drawn: once faces found at that moment or after
     * have arrived, since the faces nearest to it are then known; straight away when the camera
     * is not finding faces for this mask.
     */
    boolean hasFacesFor(long timestampNanos) {
        if (!mTrackedByCamera || timestampNanos <= 0) {
            return true;
        }
        synchronized (mRecentFaces) {
            TrackedFaces newest = mRecentFaces.peekLast();
            return newest != null && (newest.getTimestampNanos() == 0
                    || newest.getTimestampNanos() >= timestampNanos);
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
                throw new IllegalStateException("Face mask program would not link: "
                        + GLES20.glGetProgramInfoLog(mProgram));
            }
            GLES20.glDeleteShader(vertexShader);
            GLES20.glDeleteShader(fragmentShader);
            mPositionHandle = GLES20.glGetAttribLocation(mProgram, "aPosition");
            mTextureCoordinateHandle = GLES20.glGetAttribLocation(mProgram, "aTextureCoordinate");
            mTextureHandle = GLES20.glGetUniformLocation(mProgram, "uTexture");
            mOpacityHandle = GLES20.glGetUniformLocation(mProgram, "uOpacity");
            for (int i = 0; i < EXPRESSION_COUNT; i++) {
                mExpressionHandles[i] = GLES20.glGetUniformLocation(mProgram, "uExpression" + i);
            }
            mStrengthsHandle = GLES20.glGetUniformLocation(mProgram, "uStrengths");
            mTextureName = createTexture();
            mPropRenderer.start();
            mFailed = false;
        } catch (RuntimeException error) {
            // The camera has to keep working on a driver that will not compile this.
            Log.w(TAG, "Unable to build the face mask program; frames will go through as they"
                    + " are", error);
            mFailed = true;
        }
    }

    @Override
    public boolean onDrawFrame(@NonNull GlFrame frame) {
        if (mFailed || mProgram == 0) {
            return false;
        }
        frame.drawCameraFrame();
        uploadPendingTexture();
        uploadPendingExpressions();
        TrackedFaces found = facesFor(frame.getTimestampNanos());
        boolean anyFound = found != null && !found.getFaces().isEmpty();
        if (anyFound) {
            mShownFaces = found;
        }
        mMotion.setDurationScale(mDurationScale);
        boolean shown = mMotion.update(anyFound, SystemClock.uptimeMillis());
        TrackedFaces faces = mShownFaces;
        if (!shown) {
            mShownFaces = null;
        }
        if (!mTextureUploaded || !shown || faces == null) {
            return true;
        }
        prepareBuffers(faces.getTopology());
        FaceMeshGeometry geometry = mGeometry;
        FloatBuffer vertices = mVertices;
        ShortBuffer indices = mIndices;
        if (geometry == null || vertices == null || indices == null) {
            return true;
        }

        GLES20.glViewport(0, 0, frame.getWidth(), frame.getHeight());
        GLES20.glUseProgram(mProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mTextureName);
        GLES20.glUniform1i(mTextureHandle, 0);
        for (int i = 0; i < EXPRESSION_COUNT; i++) {
            // An expression with no texture reads the mask's own, which its strength of 0
            // leaves unmixed, so no sampler is left without a texture.
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1 + i);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,
                    mExpressionNames[i] != 0 ? mExpressionNames[i] : mTextureName);
            GLES20.glUniform1i(mExpressionHandles[i], 1 + i);
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glUniform1f(mOpacityHandle, mMotion.getOpacity());
        GLES20.glEnable(GLES20.GL_BLEND);
        applyBlendMode(mBlendMode);

        FaceTopology topology = faces.getTopology();
        List<float[]> expressions = faces.getExpressions();
        for (int f = 0; f < faces.getFaces().size(); f++) {
            float[] face = faces.getFaces().get(f);
            geometry.layOut(faces, face, frame.getWidth(), frame.getHeight());
            if (geometry.getIndexCount() == 0) {
                continue;
            }
            GLES20.glUniform4fv(mStrengthsHandle, 1, strengths(expressions.get(f)), 0);
            fillVertices(vertices, topology, geometry.getPoints(), mMotion.getScale());
            indices.clear();
            indices.put(geometry.getIndices(), 0, geometry.getIndexCount());
            indices.position(0);

            int stride = FLOATS_PER_VERTEX * BYTES_PER_FLOAT;
            vertices.position(0);
            GLES20.glVertexAttribPointer(mPositionHandle, COORDINATES_PER_ATTRIBUTE,
                    GLES20.GL_FLOAT, false, stride, vertices);
            GLES20.glEnableVertexAttribArray(mPositionHandle);
            vertices.position(COORDINATES_PER_ATTRIBUTE);
            GLES20.glVertexAttribPointer(mTextureCoordinateHandle, COORDINATES_PER_ATTRIBUTE,
                    GLES20.GL_FLOAT, false, stride, vertices);
            GLES20.glEnableVertexAttribArray(mTextureCoordinateHandle);
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, geometry.getIndexCount(),
                    GLES20.GL_UNSIGNED_SHORT, indices);
        }

        GLES20.glDisableVertexAttribArray(mPositionHandle);
        GLES20.glDisableVertexAttribArray(mTextureCoordinateHandle);
        GLES20.glDisable(GLES20.GL_BLEND);
        for (int i = EXPRESSION_COUNT; i >= 1; i--) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glUseProgram(0);

        FaceProp prop = mProp;
        if (prop != null) {
            mPropRenderer.draw(frame, faces, prop, mMotion.getOpacity(), mMotion.getScale());
        }
        return true;
    }

    /**
     * How strongly each expression shows on a face: as far as the face makes it, where it has a
     * texture, and not at all where it hasn't.
     */
    @NonNull
    float[] strengths(@NonNull float[] expressions) {
        float[] strengths = new float[EXPRESSION_COUNT];
        for (int i = 0; i < EXPRESSION_COUNT; i++) {
            strengths[i] = mExpressionNames[i] != 0 && i < expressions.length ? expressions[i] : 0f;
        }
        return strengths;
    }

    @Override
    public void onRendererStopped() {
        if (mProgram != 0) {
            GLES20.glDeleteProgram(mProgram);
            mProgram = 0;
        }
        if (mTextureName != 0) {
            GLES20.glDeleteTextures(1, new int[] {mTextureName}, 0);
            mTextureName = 0;
        }
        for (int i = 0; i < EXPRESSION_COUNT; i++) {
            if (mExpressionNames[i] != 0) {
                GLES20.glDeleteTextures(1, new int[] {mExpressionNames[i]}, 0);
                mExpressionNames[i] = 0;
            }
            // Gone with the context: the next renderer uploads each again.
            synchronized (mExpressionCleared) {
                mPendingExpressions.compareAndSet(i, null, mExpressionTextures.get(i));
            }
        }
        mPropRenderer.stop();
        mTextureUploaded = false;
        mVertices = null;
        mIndices = null;
        mGeometry = null;
        mGeometryTopology = null;
        // A renderer that starts again reveals the faces afresh.
        mMotion.reset();
        mShownFaces = null;
        // The texture went with the context; the next renderer uploads it again, unless a newer
        // one has been set since.
        mPendingTexture.compareAndSet(null, mTexture);
    }

    /**
     * The faces to draw a frame with: those found nearest to it. For a preview frame that is the
     * newest, predicted forward across pipeline latency using the previous reading's velocity so
     * masks stay tightly locked to moving faces; for a picture, those nearest its timestamp.
     */
    @Nullable
    private TrackedFaces facesFor(long timestampNanos) {
        TrackedFaces nearest;
        TrackedFaces previous = null;
        synchronized (mRecentFaces) {
            nearest = mRecentFaces.peekLast();
            if (nearest == null || timestampNanos <= 0 || nearest.getTimestampNanos() == 0) {
                return nearest;
            }
            TrackedFaces newest = nearest;
            long distance = Math.abs(nearest.getTimestampNanos() - timestampNanos);
            for (TrackedFaces faces : mRecentFaces) {
                long from = Math.abs(faces.getTimestampNanos() - timestampNanos);
                if (from < distance) {
                    nearest = faces;
                    distance = from;
                }
            }
            // So far from every set that the frame and the faces keep different clocks.
            if (distance > MAX_FACES_GAP_NANOS) {
                nearest = newest;
            }
            if (nearest == newest && mRecentFaces.size() >= 2) {
                int index = 0;
                int target = mRecentFaces.size() - 2;
                for (TrackedFaces faces : mRecentFaces) {
                    if (index++ == target) {
                        previous = faces;
                        break;
                    }
                }
            }
        }
        if (previous != null && timestampNanos > nearest.getTimestampNanos()) {
            return predictFaces(previous, nearest, timestampNanos);
        }
        return nearest;
    }

    /**
     * Extrapolates {@code curr} forward to {@code targetNanos} from {@code prev} with bounded lead
     * and a stillness deadband so live masks track motion tightly without jitter at rest.
     */
    @NonNull
    private static TrackedFaces predictFaces(@NonNull TrackedFaces prev, @NonNull TrackedFaces curr,
            long targetNanos) {
        long dtNanos = curr.getTimestampNanos() - prev.getTimestampNanos();
        long leadNanos = Math.min(targetNanos - curr.getTimestampNanos(), 50_000_000L);
        if (dtNanos < 5_000_000L || dtNanos > 120_000_000L || leadNanos <= 0L
                || prev.getFaces().size() != curr.getFaces().size()
                || curr.getFaces().isEmpty()
                || prev.isMirrored() != curr.isMirrored()) {
            return curr;
        }
        float factor = Math.min(1.25f, (float) leadNanos / (float) dtNanos * 0.78f);
        List<float[]> predictedFaces = new ArrayList<>(curr.getFaces().size());
        List<float[]> predictedTransforms = new ArrayList<>(curr.getTransforms().size());
        for (int f = 0; f < curr.getFaces().size(); f++) {
            float[] pFace = prev.getFaces().get(f);
            float[] cFace = curr.getFaces().get(f);
            float[] pTx = prev.getTransforms().get(f);
            float[] cTx = curr.getTransforms().get(f);
            if (pFace.length != cFace.length || cFace.length < 6) {
                predictedFaces.add(cFace);
                predictedTransforms.add(cTx);
                continue;
            }
            // Use nose tip (landmark 1) displacement to check continuity & stillness deadband.
            float dx = cFace[3] - pFace[3];
            float dy = cFace[4] - pFace[4];
            float move = (float) Math.hypot(dx, dy);
            if (move < 0.002f || move > 0.16f) {
                predictedFaces.add(cFace);
                predictedTransforms.add(cTx);
                continue;
            }
            float[] outFace = new float[cFace.length];
            for (int i = 0; i < cFace.length; i++) {
                outFace[i] = cFace[i] + (cFace[i] - pFace[i]) * factor;
            }
            predictedFaces.add(outFace);
            if (pTx.length == TrackedFaces.MATRIX_SIZE && cTx.length == TrackedFaces.MATRIX_SIZE) {
                float[] outTx = cTx.clone();
                // Extrapolate translation and softly extrapolate rotation, then re-orthonormalize.
                for (int i = 0; i < 12; i++) {
                    if (i % 4 != 3) {
                        outTx[i] = cTx[i] + (cTx[i] - pTx[i]) * factor * 0.65f;
                    }
                }
                orthonormalizeRotation(outTx);
                outTx[12] = cTx[12] + (cTx[12] - pTx[12]) * factor;
                outTx[13] = cTx[13] + (cTx[13] - pTx[13]) * factor;
                outTx[14] = cTx[14] + (cTx[14] - pTx[14]) * factor;
                predictedTransforms.add(outTx);
            } else {
                predictedTransforms.add(cTx);
            }
        }
        return new TrackedFaces(curr.getTopology(), predictedFaces, curr.getExpressions(),
                predictedTransforms, curr.getFrameWidth(), curr.getFrameHeight(),
                curr.isMirrored(), targetNanos);
    }

    /** Keeps the upper-left 3x3 of a column-major 4x4 head-pose matrix a clean rigid rotation. */
    private static void orthonormalizeRotation(@NonNull float[] m) {
        float x0 = m[0], x1 = m[1], x2 = m[2];
        float xLen = (float) Math.sqrt(x0 * x0 + x1 * x1 + x2 * x2);
        if (xLen < 1e-5f) {
            return;
        }
        x0 /= xLen; x1 /= xLen; x2 /= xLen;
        float dot = m[4] * x0 + m[5] * x1 + m[6] * x2;
        float y0 = m[4] - dot * x0, y1 = m[5] - dot * x1, y2 = m[6] - dot * x2;
        float yLen = (float) Math.sqrt(y0 * y0 + y1 * y1 + y2 * y2);
        if (yLen < 1e-5f) {
            return;
        }
        y0 /= yLen; y1 /= yLen; y2 /= yLen;
        float z0 = x1 * y2 - x2 * y1;
        float z1 = x2 * y0 - x0 * y2;
        float z2 = x0 * y1 - x1 * y0;
        m[0] = x0; m[1] = x1; m[2] = x2;
        m[4] = y0; m[5] = y1; m[6] = y2;
        m[8] = z0; m[9] = z1; m[10] = z2;
    }

    /** Makes the buffers and the layout for a mesh, unless they were made for it already. */
    private void prepareBuffers(@NonNull FaceTopology topology) {
        if (topology == mGeometryTopology) {
            return;
        }
        mGeometryTopology = topology;
        mGeometry = new FaceMeshGeometry(topology);
        mVertices = ByteBuffer.allocateDirect(
                        topology.getVertexCount() * FLOATS_PER_VERTEX * BYTES_PER_FLOAT)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        mIndices = ByteBuffer.allocateDirect(topology.getTriangleCount() * 3 * BYTES_PER_SHORT)
                .order(ByteOrder.nativeOrder()).asShortBuffer();
    }

    /**
     * Writes each vertex as a clip-space position and its texture coordinate, scaled about the
     * face's middle as the mask grows onto it or lets go. The texture was uploaded top row first,
     * so its v is the t to read it with.
     */
    @VisibleForTesting
    static void fillVertices(@NonNull FloatBuffer vertices, @NonNull FaceTopology topology,
            @NonNull float[] points, float scale) {
        vertices.clear();
        int count = topology.getVertexCount();
        float middleX = 0f;
        float middleY = 0f;
        for (int v = 0; v < count; v++) {
            middleX += points[v * FaceMeshGeometry.FLOATS_PER_POINT] / count;
            middleY += points[v * FaceMeshGeometry.FLOATS_PER_POINT + 1] / count;
        }
        for (int v = 0; v < count; v++) {
            float x = middleX
                    + (points[v * FaceMeshGeometry.FLOATS_PER_POINT] - middleX) * scale;
            float y = middleY
                    + (points[v * FaceMeshGeometry.FLOATS_PER_POINT + 1] - middleY) * scale;
            // The top of the picture is the top of clip space.
            vertices.put(x * 2f - 1f);
            vertices.put(1f - y * 2f);
            vertices.put(topology.getU(v));
            vertices.put(topology.getV(v));
        }
        vertices.position(0);
    }

    /**
     * Sets the blend function for a mode. The texture is uploaded premultiplied, as a bitmap
     * holds it, so each is its compositing formula with the source already times its alpha.
     */
    private static void applyBlendMode(@BlendMode int mode) {
        switch (mode) {
            case BLEND_MULTIPLY:
                // S * D + D * (1 - Sa): the face times the texture where it is opaque.
                GLES20.glBlendFunc(GLES20.GL_DST_COLOR, GLES20.GL_ONE_MINUS_SRC_ALPHA);
                break;
            case BLEND_SCREEN:
                // S + D * (1 - S): one minus the product of the two inverses.
                GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_COLOR);
                break;
            case BLEND_NORMAL:
            default:
                GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
                break;
        }
    }

    /** Uploads the newest texture, if one arrived since the last frame. */
    private void uploadPendingTexture() {
        Bitmap texture = mPendingTexture.getAndSet(null);
        if (texture == null || texture.isRecycled()) {
            return;
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mTextureName);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, texture, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        mTextureUploaded = true;
    }

    /** Uploads each expression's texture that changed since the last frame, or deletes it. */
    private void uploadPendingExpressions() {
        for (int i = 0; i < EXPRESSION_COUNT; i++) {
            Bitmap texture;
            boolean cleared;
            synchronized (mExpressionCleared) {
                texture = mPendingExpressions.getAndSet(i, null);
                cleared = mExpressionCleared[i];
                mExpressionCleared[i] = false;
            }
            if (cleared && mExpressionNames[i] != 0) {
                GLES20.glDeleteTextures(1, new int[] {mExpressionNames[i]}, 0);
                mExpressionNames[i] = 0;
            }
            if (texture == null || texture.isRecycled()) {
                continue;
            }
            if (mExpressionNames[i] == 0) {
                mExpressionNames[i] = createTexture();
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mExpressionNames[i]);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, texture, 0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        }
    }

    /** A 2D texture clamped and linear. */
    private static int createTexture() {
        int[] names = new int[1];
        GLES20.glGenTextures(1, names, 0);
        if (names[0] == 0) {
            throw new IllegalStateException("GL would not create a texture");
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, names[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        return names[0];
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
            throw new IllegalStateException("Face mask shader would not compile: " + log);
        }
        return shader;
    }

    /** The GL texture an expression's texture is uploaded into, or 0 for none yet. */
    @VisibleForTesting
    int expressionTextureName(@Expression int expression) {
        return mExpressionNames[expression];
    }

    /** The faces kept for pictures, newest last. */
    @VisibleForTesting
    @NonNull
    List<TrackedFaces> recentFaces() {
        synchronized (mRecentFaces) {
            return new ArrayList<>(mRecentFaces);
        }
    }
}
