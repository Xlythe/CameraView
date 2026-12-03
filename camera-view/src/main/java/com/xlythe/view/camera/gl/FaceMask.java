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

    /** Reads the texture, which the blend function then combines with the frame beneath. */
    private static final String FRAGMENT_SHADER =
            "precision mediump float;\n"
            + "uniform sampler2D uTexture;\n"
            + "uniform float uOpacity;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "void main() {\n"
            + "  gl_FragColor = texture2D(uTexture, vTextureCoordinate) * uOpacity;\n"
            + "}\n";

    /** The texture set, kept so a renderer that starts again uploads it again. */
    @NonNull private volatile Bitmap mTexture;
    /** The newest texture, waiting to be uploaded at the next frame, or null. */
    private final AtomicReference<Bitmap> mPendingTexture = new AtomicReference<>();
    /** How the texture is combined with the face. */
    @BlendMode private volatile int mBlendMode = BLEND_NORMAL;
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
            mTextureName = createTexture();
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
        GLES20.glUniform1f(mOpacityHandle, mMotion.getOpacity());
        GLES20.glEnable(GLES20.GL_BLEND);
        applyBlendMode(mBlendMode);

        FaceTopology topology = faces.getTopology();
        for (float[] face : faces.getFaces()) {
            geometry.layOut(faces, face, frame.getWidth(), frame.getHeight());
            if (geometry.getIndexCount() == 0) {
                continue;
            }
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
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glUseProgram(0);
        return true;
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
     * newest, since faces are found after their frames; for a picture, those either side of it.
     */
    @Nullable
    private TrackedFaces facesFor(long timestampNanos) {
        synchronized (mRecentFaces) {
            TrackedFaces nearest = mRecentFaces.peekLast();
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
            return distance <= MAX_FACES_GAP_NANOS ? nearest : newest;
        }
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

    /** The faces kept for pictures, newest last. */
    @VisibleForTesting
    @NonNull
    List<TrackedFaces> recentFaces() {
        synchronized (mRecentFaces) {
            return new ArrayList<>(mRecentFaces);
        }
    }
}
