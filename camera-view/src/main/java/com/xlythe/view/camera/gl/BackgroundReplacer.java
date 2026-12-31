package com.xlythe.view.camera.gl;

import android.graphics.Bitmap;
import android.opengl.Matrix;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.util.Log;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Keeps the subject and draws a colour or an image behind them, in the preview, the recording and
 * the pictures. {@link com.xlythe.view.camera.CameraView#enterBackgroundReplacement} segments each
 * frame for it; to use a model of your own, set it as the frame renderer and hand it masks with
 * {@link #setMask}.
 *
 * <p>Instead of a colour or an image, the background can be the camera's own, drawn through a
 * {@link Look} with {@link #setBackgroundLook}: grey behind a subject in colour, or a darkened
 * and grainy background behind a clean one.</p>
 *
 * <p>Masks arrive slower than frames, so the newest mask is drawn with the newest frame, and the
 * edge trails a subject that moves quickly. A picture is drawn with the mask made nearest to it
 * instead. Until the first mask arrives, frames are drawn unchanged.</p>
 */
public final class BackgroundReplacer implements HdrFrameRenderer {
    /** The tag this logs under. */
    private static final String TAG = "BackgroundReplacer";
    /**
     * How many masks are kept for a picture to be drawn with the nearest: a second's worth at the
     * rate a model on a phone keeps up with.
     */
    private static final int RECENT_MASKS = 8;
    /**
     * The furthest a mask may be from a frame and still be drawn with it as the nearest; beyond,
     * the newest is.
     */
    private static final long MAX_MASK_GAP_NANOS = 1_000_000_000L;

    /** The bytes in one float of the vertex buffer. */
    private static final int BYTES_PER_FLOAT = 4;
    /** The floats in each attribute: x and y, or s and t. */
    private static final int COORDINATES_PER_ATTRIBUTE = 2;
    /** The floats in each vertex: a position and a texture coordinate. */
    private static final int FLOATS_PER_VERTEX = 4;
    /** The vertices in the quad that covers the output. */
    private static final int VERTEX_COUNT = 4;
    /** The largest value of an 8-bit colour channel. */
    private static final float BYTE_MAX = 255f;
    /** The texture unit a background look's table is read from, after the frame and the mask. */
    private static final int LOOK_TABLE_UNIT = 2;
    /** The texture unit a background look's halation map is read from. */
    private static final int LOOK_GLOW_UNIT = 3;

    /** Positions the quad and passes on the camera, mask and background coordinates. */
    private static final String VERTEX_SHADER =
            "uniform mat4 uTextureMatrix;\n"
            + "uniform mat4 uMaskMatrix;\n"
            + "uniform mat4 uBackgroundMatrix;\n"
            + "attribute vec4 aPosition;\n"
            + "attribute vec4 aTextureCoordinate;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "varying vec2 vMaskCoordinate;\n"
            + "varying vec2 vBackgroundCoordinate;\n"
            + "void main() {\n"
            + "  gl_Position = aPosition;\n"
            + "  vTextureCoordinate = (uTextureMatrix * aTextureCoordinate).xy;\n"
            // The mask and the image are in the frame's orientation as it is shown, not the
            // camera texture's, so they are read from the untransformed coordinate: through a
            // matrix only because each was uploaded top row first, and the mask may be mirrored.
            + "  vMaskCoordinate = (uMaskMatrix * aTextureCoordinate).xy;\n"
            + "  vBackgroundCoordinate = (uBackgroundMatrix * aTextureCoordinate).xy;\n"
            + "}\n";

    /** Mixes the camera frame over the background colour or image by the mask. */
    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float;\n"
            + "uniform samplerExternalOES uTexture;\n"
            + "uniform sampler2D uMask;\n"
            + "uniform sampler2D uBackground;\n"
            + "uniform vec4 uBackgroundColor;\n"
            + "uniform float uHasBackgroundImage;\n"
            + "uniform float uHasMask;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "varying vec2 vMaskCoordinate;\n"
            + "varying vec2 vBackgroundCoordinate;\n"
            + "void main() {\n"
            + "  vec4 camera = texture2D(uTexture, vTextureCoordinate);\n"
            + "  vec4 background = mix(uBackgroundColor,\n"
            + "      texture2D(uBackground, vBackgroundCoordinate), uHasBackgroundImage);\n"
            // Tighten the soft segmentation probability curve so low-confidence background bleed
            // does not leave a translucent halo ("spacesuit") around skin and hair.
            + "  float matte = smoothstep(0.42, 0.78, texture2D(uMask, vMaskCoordinate).a);\n"
            + "  float subject = mix(1.0, matte, uHasMask);\n"
            + "  gl_FragColor = mix(background, camera, subject);\n"
            + "}\n";

    /** Positions the quad and passes on the camera and mask coordinates, and the output's. */
    private static final String LOOK_VERTEX_SHADER =
            "uniform mat4 uTextureMatrix;\n"
            + "uniform mat4 uMaskMatrix;\n"
            + "attribute vec4 aPosition;\n"
            + "attribute vec4 aTextureCoordinate;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "varying vec2 vMaskCoordinate;\n"
            + "varying vec2 vPosition;\n"
            + "void main() {\n"
            + "  gl_Position = aPosition;\n"
            + "  vTextureCoordinate = (uTextureMatrix * aTextureCoordinate).xy;\n"
            + "  vMaskCoordinate = (uMaskMatrix * aTextureCoordinate).xy;\n"
            + "  vPosition = aTextureCoordinate.xy;\n"
            + "}\n";

    /** Mixes the camera frame over itself drawn through the background look, by the mask. */
    private static final String LOOK_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
            + LookShader.PRECISION
            + "uniform samplerExternalOES uTexture;\n"
            + "uniform sampler2D uMask;\n"
            + "uniform float uHasMask;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "varying vec2 vMaskCoordinate;\n"
            + "varying vec2 vPosition;\n"
            + LookShader.FUNCTIONS
            + "void main() {\n"
            + "  vec4 camera = texture2D(uTexture, vTextureCoordinate);\n"
            + "  vec3 background = look(camera.rgb, vPosition);\n"
            + "  float matte = smoothstep(0.42, 0.78, texture2D(uMask, vMaskCoordinate).a);\n"
            + "  float subject = mix(1.0, matte, uHasMask);\n"
            + "  gl_FragColor = vec4(mix(background, camera.rgb, subject), 1.0);\n"
            + "}\n";

    /**
     * The same for an HLG frame, which is a 2D texture of HLG values: the background is the
     * frame shown as SDR, with the tone map an SDR output of it uses, drawn through the look and
     * moved back into HLG, as the plain HLG program moves an SDR colour or image; the subject is
     * kept as it is, highlights and all.
     */
    private static final String LOOK_FRAGMENT_SHADER_HLG =
            LookShader.PRECISION
            + "uniform sampler2D uTexture;\n"
            + "uniform sampler2D uMask;\n"
            + "uniform float uHasMask;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "varying vec2 vMaskCoordinate;\n"
            + "varying vec2 vPosition;\n"
            + LookShader.FUNCTIONS
            + HdrToneMap.TO_SDR
            + "void main() {\n"
            + "  vec4 camera = texture2D(uTexture, vTextureCoordinate);\n"
            + "  vec3 background = extendedSrgbToHlg(look(hlgToSdr(camera.rgb), vPosition));\n"
            + "  float matte = smoothstep(0.42, 0.78, texture2D(uMask, vMaskCoordinate).a);\n"
            + "  float subject = mix(1.0, matte, uHasMask);\n"
            + "  gl_FragColor = vec4(mix(background, camera.rgb, subject), 1.0);\n"
            + "}\n";

    /**
     * The same for an HLG frame, which is a 2D texture of HLG values: the background, which is
     * SDR, is moved into HLG first, so that it is shown as it is on an SDR frame, and the camera
     * frame is kept as it is, highlights and all.
     */
    private static final String FRAGMENT_SHADER_HLG =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
            + "precision highp float;\n"
            + "#else\n"
            + "precision mediump float;\n"
            + "#endif\n"
            + "uniform sampler2D uTexture;\n"
            + "uniform sampler2D uMask;\n"
            + "uniform sampler2D uBackground;\n"
            + "uniform vec4 uBackgroundColor;\n"
            + "uniform float uHasBackgroundImage;\n"
            + "uniform float uHasMask;\n"
            + "varying vec2 vTextureCoordinate;\n"
            + "varying vec2 vMaskCoordinate;\n"
            + "varying vec2 vBackgroundCoordinate;\n"
            + HdrToneMap.EXTENDED_SRGB
            + "void main() {\n"
            + "  vec4 camera = texture2D(uTexture, vTextureCoordinate);\n"
            + "  vec4 background = mix(uBackgroundColor,\n"
            + "      texture2D(uBackground, vBackgroundCoordinate), uHasBackgroundImage);\n"
            + "  background.rgb = extendedSrgbToHlg(background.rgb);\n"
            + "  float matte = smoothstep(0.42, 0.78, texture2D(uMask, vMaskCoordinate).a);\n"
            + "  float subject = mix(1.0, matte, uHasMask);\n"
            + "  gl_FragColor = mix(background, camera, subject);\n"
            + "}\n";

    /** One built background look program, where its inputs are, and its look's table. */
    private static final class LookProgram {
        /** The linked program. */
        final int program;
        /** The vertex position attribute. */
        final int position;
        /** The texture coordinate attribute. */
        final int textureCoordinate;
        /** The camera texture sampler. */
        final int texture;
        /** The camera texture's transform. */
        final int textureMatrix;
        /** The matrix that reads the mask. */
        final int maskMatrix;
        /** The mask sampler. */
        final int mask;
        /** The flag that says a mask has arrived. */
        final int hasMask;
        /** Sets the look's uniforms and uploads its table. */
        final LookShader shader = new LookShader();
        /** Draws the highlight map a look with halation glows from. */
        final HalationPass halation;

        /**
         * @param hlg whether frames are HLG 2D textures rather than the camera's external one
         * @throws IllegalStateException if the shaders will not compile or link
         */
        LookProgram(@NonNull String fragmentShader, boolean hlg) {
            halation = new HalationPass(hlg);
            int vertex = compile(GLES20.GL_VERTEX_SHADER, LOOK_VERTEX_SHADER);
            int fragment = compile(GLES20.GL_FRAGMENT_SHADER, fragmentShader);
            program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, vertex);
            GLES20.glAttachShader(program, fragment);
            GLES20.glLinkProgram(program);
            int[] linked = new int[1];
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
            if (linked[0] == 0) {
                String log = GLES20.glGetProgramInfoLog(program);
                GLES20.glDeleteProgram(program);
                throw new IllegalStateException("Background look program would not link: " + log);
            }
            GLES20.glDeleteShader(vertex);
            GLES20.glDeleteShader(fragment);
            position = GLES20.glGetAttribLocation(program, "aPosition");
            textureCoordinate = GLES20.glGetAttribLocation(program, "aTextureCoordinate");
            texture = GLES20.glGetUniformLocation(program, "uTexture");
            textureMatrix = GLES20.glGetUniformLocation(program, "uTextureMatrix");
            maskMatrix = GLES20.glGetUniformLocation(program, "uMaskMatrix");
            mask = GLES20.glGetUniformLocation(program, "uMask");
            hasMask = GLES20.glGetUniformLocation(program, "uHasMask");
            shader.start(program);
        }

        /** Gives back the program, the table and the halation's map. */
        void release() {
            GLES20.glDeleteProgram(program);
            shader.stop();
            halation.stop();
        }
    }

    /** One built program and where its inputs are. */
    private static final class Program {
        /** The linked program. */
        final int program;
        /** The vertex position attribute. */
        final int position;
        /** The texture coordinate attribute. */
        final int textureCoordinate;
        /** The camera texture sampler. */
        final int texture;
        /** The camera texture's transform. */
        final int textureMatrix;
        /** The matrix that reads the mask. */
        final int maskMatrix;
        /** The matrix that reads the background image. */
        final int backgroundMatrix;
        /** The mask sampler. */
        final int mask;
        /** The background image sampler. */
        final int background;
        /** The background colour. */
        final int backgroundColor;
        /** The flag that says a background image is set. */
        final int hasBackgroundImage;
        /** The flag that says a mask has arrived. */
        final int hasMask;

        /** @throws IllegalStateException if the shaders will not compile or link */
        Program(@NonNull String fragmentShader) {
            int vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
            int fragment = compile(GLES20.GL_FRAGMENT_SHADER, fragmentShader);
            program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, vertex);
            GLES20.glAttachShader(program, fragment);
            GLES20.glLinkProgram(program);
            int[] linked = new int[1];
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
            if (linked[0] == 0) {
                String log = GLES20.glGetProgramInfoLog(program);
                GLES20.glDeleteProgram(program);
                throw new IllegalStateException("Background program would not link: " + log);
            }
            GLES20.glDeleteShader(vertex);
            GLES20.glDeleteShader(fragment);
            position = GLES20.glGetAttribLocation(program, "aPosition");
            textureCoordinate = GLES20.glGetAttribLocation(program, "aTextureCoordinate");
            texture = GLES20.glGetUniformLocation(program, "uTexture");
            textureMatrix = GLES20.glGetUniformLocation(program, "uTextureMatrix");
            maskMatrix = GLES20.glGetUniformLocation(program, "uMaskMatrix");
            backgroundMatrix = GLES20.glGetUniformLocation(program, "uBackgroundMatrix");
            mask = GLES20.glGetUniformLocation(program, "uMask");
            background = GLES20.glGetUniformLocation(program, "uBackground");
            backgroundColor = GLES20.glGetUniformLocation(program, "uBackgroundColor");
            hasBackgroundImage = GLES20.glGetUniformLocation(program, "uHasBackgroundImage");
            hasMask = GLES20.glGetUniformLocation(program, "uHasMask");
        }
    }

    /**
     * The newest masks, oldest first, guarded by itself: the newest is drawn with each preview
     * frame, and a picture with whichever was made nearest to it.
     */
    private final ArrayDeque<SegmentationMask> mRecentMasks = new ArrayDeque<>();
    /** The mask in the mask texture, or null before one is uploaded. Render thread only. */
    @Nullable private SegmentationMask mUploadedMask;
    /** Whether the camera segments its frames for this replacer, which pictures then wait on. */
    private volatile boolean mSegmentedByCamera;
    /** The newest background image, waiting to be uploaded at the next frame, or null. */
    private final AtomicReference<Bitmap> mPendingBackground = new AtomicReference<>();
    /**
     * The background image set, or null for the colour: kept, so a renderer that stops and
     * starts again, as it does when the camera reopens, uploads it again into its new texture.
     */
    @Nullable private volatile Bitmap mBackground;
    /** The background colour as RGBA from 0 to 1, guarded by itself. */
    private final float[] mBackgroundColor = {0f, 0f, 0f, 1f};
    /** The look the camera's own background is drawn through, or null for the colour or image. */
    @Nullable private volatile Look mBackgroundLook;
    /**
     * The shape, width over height, of the part of each output the view shows, which the image
     * fills, or 0 to fill each output whole.
     */
    private volatile float mShownShape;

    /** The program for an SDR frame, or null before the renderer starts. */
    @Nullable private Program mProgram;
    /**
     * The program for an HLG frame, or null until the first HLG frame. Built then rather than on
     * start, so a replacer that is never handed HLG builds nothing more.
     */
    @Nullable private Program mHlgProgram;
    /** Whether the HLG program failed to build, after which HLG frames go through unreplaced. */
    private boolean mHlgFailed;
    /** The 2D texture the mask is uploaded into. */
    private int mMaskTexture;
    /** The 2D texture the background image is uploaded into. */
    private int mBackgroundTexture;
    /** The width of the mask last uploaded, or 0 before any has been. */
    private int mMaskWidth;
    /** The height of the mask last uploaded, or 0 before any has been. */
    private int mMaskHeight;
    /** Logical width/height of the upright frame the mask covers, for aspect-ratio cropping. */
    private int mMaskSourceWidth;
    private int mMaskSourceHeight;
    /** Whether the background texture holds an image, rather than the colour being drawn. */
    private boolean mHasBackgroundImage;
    /** The width of the background image last uploaded, for fitting it to each frame. */
    private int mBackgroundWidth;
    /** The height of the background image last uploaded. */
    private int mBackgroundHeight;
    /** Whether the mask last uploaded was made from a mirrored frame, and is read mirrored. */
    private boolean mMaskMirrored;
    /** Whether the mask last uploaded is cropped to the frame's shape rather than stretched. */
    private boolean mMaskCentred;
    /** The quad's positions and texture coordinates, or null while the renderer is stopped. */
    @Nullable private FloatBuffer mVertices;
    /** Whether the program failed to build, after which frames go through unchanged. */
    private boolean mFailed;
    /** The program that draws a background look, or null before it is built or if it failed. */
    @Nullable private LookProgram mLookProgram;
    /**
     * The program that draws a background look on an HLG frame, or null until the first HLG
     * frame drawn with a look, which builds it.
     */
    @Nullable private LookProgram mHlgLookProgram;
    /** Whether the HLG look program failed to build, after which HLG frames get no look. */
    private boolean mHlgLookFailed;

    /** The colour behind the subject until an image is given. */
    public void setBackgroundColor(@ColorInt int color) {
        synchronized (mBackgroundColor) {
            mBackgroundColor[0] = ((color >> 16) & 0xFF) / BYTE_MAX;
            mBackgroundColor[1] = ((color >> 8) & 0xFF) / BYTE_MAX;
            mBackgroundColor[2] = (color & 0xFF) / BYTE_MAX;
            mBackgroundColor[3] = ((color >>> 24) & 0xFF) / BYTE_MAX;
        }
    }

    /**
     * The image to put behind the subject, or null to go back to the colour. It fills the frame,
     * cropped to the frame's shape rather than stretched. It is read at the next frame and again
     * whenever the camera reopens, so keep it valid while it is set; it is never recycled for
     * you.
     */
    public void setBackgroundImage(@Nullable Bitmap background) {
        mBackground = background;
        mPendingBackground.set(background);
        if (background == null) {
            mHasBackgroundImage = false;
        }
    }

    /**
     * Draws the camera's own background through a look, in place of the colour or image, or
     * goes back to them for null: with {@link ColorMatrix#grayscale()} the subject stays in
     * colour against grey. From any thread; it applies from the next frame. Where the device
     * cannot build the look's shader, the colour or image is drawn instead.
     */
    public void setBackgroundLook(@Nullable Look look) {
        mBackgroundLook = look;
    }

    /** The look the background is drawn through, or null for the colour or image. */
    @Nullable
    public Look getBackgroundLook() {
        return mBackgroundLook;
    }

    /**
     * Has the image fill the middle of each output cut to {@code shape}, width over height,
     * which is the part of it a view of that shape shows, rather than each output whole: so
     * where an output is larger than what the view shows, as a preview can be, the image lands
     * where it does in a capture cut to the view. 0 fills each output whole again. From any
     * thread.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    public void setShownShape(float shape) {
        mShownShape = shape > 0f && !Float.isInfinite(shape) ? shape : 0f;
    }

    /**
     * Whether a still taken at a time waits still for a mask made at its own moment, as the
     * render thread waits for one for this replacer, for a renderer that draws with this one.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    public boolean awaitsMaskFor(long timestampNanos) {
        return !hasMaskFor(timestampNanos);
    }

    /** The newest mask, from any thread. It replaces any mask not yet drawn. */
    public void setMask(@Nullable SegmentationMask mask) {
        if (mask == null) {
            return;
        }
        synchronized (mRecentMasks) {
            mRecentMasks.addLast(mask);
            while (mRecentMasks.size() > RECENT_MASKS) {
                mRecentMasks.removeFirst();
            }
        }
    }

    @Override
    public void onRendererStarted() {
        try {
            mProgram = new Program(FRAGMENT_SHADER);
            mMaskTexture = createTexture();
            mBackgroundTexture = createTexture();

            float[] quad = GlMath.fullFrameQuad();
            mVertices = ByteBuffer.allocateDirect(quad.length * BYTES_PER_FLOAT)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            mVertices.put(quad).position(0);
        } catch (RuntimeException error) {
            // The camera has to keep working on a driver that will not compile this.
            Log.w(TAG, "Unable to build the background program; frames will go through as they"
                    + " are", error);
            mFailed = true;
            return;
        }
        startLookProgram();
    }

    /**
     * Builds the program that draws a background look, apart from the replacing one, so a
     * driver that refuses it still replaces backgrounds with a colour or image.
     */
    private void startLookProgram() {
        try {
            mLookProgram = new LookProgram(LOOK_FRAGMENT_SHADER, false);
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to build the background look program; a look set is drawn as"
                    + " the background colour or image", error);
            mLookProgram = null;
        }
    }

    /**
     * The look program for an HLG frame, built the first time one is drawn with a look, or null
     * if it failed.
     */
    @Nullable
    private LookProgram hlgLookProgram() {
        if (mHlgLookProgram == null && !mHlgLookFailed) {
            try {
                mHlgLookProgram = new LookProgram(LOOK_FRAGMENT_SHADER_HLG, true);
            } catch (RuntimeException error) {
                // HLG frames then draw the colour or image behind the subject, as with no look.
                Log.w(TAG, "Unable to build the HLG background look program", error);
                mHlgLookFailed = true;
            }
        }
        return mHlgLookProgram;
    }

    /** The program for an HLG frame, built the first time one is drawn, or null if it failed. */
    @Nullable
    private Program hlgProgram() {
        if (mHlgProgram == null && !mHlgFailed) {
            try {
                mHlgProgram = new Program(FRAGMENT_SHADER_HLG);
            } catch (RuntimeException error) {
                // An HLG frame then goes through unreplaced, and SDR frames are replaced as before.
                Log.w(TAG, "Unable to build the HLG background program", error);
                mHlgFailed = true;
            }
        }
        return mHlgProgram;
    }

    @Override
    public boolean onDrawFrame(@NonNull GlFrame frame) {
        if (mFailed || mVertices == null) {
            return false;
        }
        boolean hlg = frame.getTextureTarget() == GLES20.GL_TEXTURE_2D;
        Program program = hlg ? hlgProgram() : mProgram;
        if (program == null) {
            return false;
        }
        uploadMask(maskFor(frame.getTimestampNanos()));
        uploadPendingBackground();

        Look look = mBackgroundLook;
        LookProgram lookProgram = look == null ? null : hlg ? hlgLookProgram() : mLookProgram;
        if (look != null && lookProgram != null) {
            drawWithLook(frame, look, lookProgram, hlg);
            return true;
        }

        float[] color = new float[4];
        synchronized (mBackgroundColor) {
            System.arraycopy(mBackgroundColor, 0, color, 0, 4);
        }
        int cameraTarget = hlg ? GLES20.GL_TEXTURE_2D : GLES11Ext.GL_TEXTURE_EXTERNAL_OES;

        GLES20.glViewport(0, 0, frame.getWidth(), frame.getHeight());
        GLES20.glUseProgram(program.program);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(cameraTarget, frame.getTextureName());
        GLES20.glUniform1i(program.texture, 0);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mMaskTexture);
        GLES20.glUniform1i(program.mask, 1);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mBackgroundTexture);
        GLES20.glUniform1i(program.background, 2);

        GLES20.glUniformMatrix4fv(program.textureMatrix, 1, false, frame.getTextureMatrix(), 0);
        GLES20.glUniformMatrix4fv(program.maskMatrix, 1, false, maskMatrix(frame), 0);
        // Never mirrored: a background shows the way it was given, whichever lens is in use.
        GLES20.glUniformMatrix4fv(program.backgroundMatrix, 1, false,
                shownBackgroundMatrix(frame.getWidth(), frame.getHeight(), mBackgroundWidth,
                        mBackgroundHeight, mShownShape), 0);
        GLES20.glUniform4fv(program.backgroundColor, 1, color, 0);
        GLES20.glUniform1f(program.hasBackgroundImage, mHasBackgroundImage ? 1f : 0f);
        GLES20.glUniform1f(program.hasMask, mMaskWidth > 0 ? 1f : 0f);

        int stride = FLOATS_PER_VERTEX * BYTES_PER_FLOAT;
        mVertices.position(0);
        GLES20.glVertexAttribPointer(program.position, COORDINATES_PER_ATTRIBUTE,
                GLES20.GL_FLOAT, false, stride, mVertices);
        GLES20.glEnableVertexAttribArray(program.position);
        mVertices.position(COORDINATES_PER_ATTRIBUTE);
        GLES20.glVertexAttribPointer(program.textureCoordinate, COORDINATES_PER_ATTRIBUTE,
                GLES20.GL_FLOAT, false, stride, mVertices);
        GLES20.glEnableVertexAttribArray(program.textureCoordinate);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, VERTEX_COUNT);

        GLES20.glDisableVertexAttribArray(program.position);
        GLES20.glDisableVertexAttribArray(program.textureCoordinate);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glUseProgram(0);
        return true;
    }

    /**
     * The matrix the mask is read through for a frame: a library mask, made from the frame
     * scaled within the segmenter's bound, is cropped about its centre to the frame's shape, and
     * any other is stretched over it.
     */
    @NonNull
    private float[] maskMatrix(@NonNull GlFrame frame) {
        return mMaskCentred
                ? croppedToFrame(GlMath.topRowFirst(mMaskMirrored), frame.getWidth(),
                        frame.getHeight(), mMaskSourceWidth, mMaskSourceHeight)
                : GlMath.topRowFirst(mMaskMirrored);
    }

    /**
     * Draws a frame over itself drawn through the background look, by the mask.
     *
     * @param hlg whether the frame is a 2D texture of HLG values rather than the camera's
     *     external one
     */
    private void drawWithLook(@NonNull GlFrame frame, @NonNull Look look,
            @NonNull LookProgram program, boolean hlg) {
        int cameraTarget = hlg ? GLES20.GL_TEXTURE_2D : GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
        int glow = look.getHalationAmount() > 0 ? program.halation.render(frame) : 0;
        GLES20.glViewport(0, 0, frame.getWidth(), frame.getHeight());
        GLES20.glUseProgram(program.program);
        program.shader.bind(look, LOOK_TABLE_UNIT, LOOK_GLOW_UNIT, glow, frame.getWidth(),
                frame.getHeight(),
                LookShader.seed(frame.getTimestampNanos()));

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(cameraTarget, frame.getTextureName());
        GLES20.glUniform1i(program.texture, 0);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mMaskTexture);
        GLES20.glUniform1i(program.mask, 1);

        GLES20.glUniformMatrix4fv(program.textureMatrix, 1, false, frame.getTextureMatrix(), 0);
        GLES20.glUniformMatrix4fv(program.maskMatrix, 1, false, maskMatrix(frame), 0);
        GLES20.glUniform1f(program.hasMask, mMaskWidth > 0 ? 1f : 0f);

        int stride = FLOATS_PER_VERTEX * BYTES_PER_FLOAT;
        mVertices.position(0);
        GLES20.glVertexAttribPointer(program.position, COORDINATES_PER_ATTRIBUTE,
                GLES20.GL_FLOAT, false, stride, mVertices);
        GLES20.glEnableVertexAttribArray(program.position);
        mVertices.position(COORDINATES_PER_ATTRIBUTE);
        GLES20.glVertexAttribPointer(program.textureCoordinate, COORDINATES_PER_ATTRIBUTE,
                GLES20.GL_FLOAT, false, stride, mVertices);
        GLES20.glEnableVertexAttribArray(program.textureCoordinate);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, VERTEX_COUNT);

        GLES20.glDisableVertexAttribArray(program.position);
        GLES20.glDisableVertexAttribArray(program.textureCoordinate);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(cameraTarget, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + LOOK_TABLE_UNIT);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + LOOK_GLOW_UNIT);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glUseProgram(0);
    }

    @Override
    public void onRendererStopped() {
        if (mProgram != null) {
            GLES20.glDeleteProgram(mProgram.program);
            mProgram = null;
        }
        if (mLookProgram != null) {
            mLookProgram.release();
            mLookProgram = null;
        }
        if (mHlgLookProgram != null) {
            mHlgLookProgram.release();
            mHlgLookProgram = null;
        }
        mHlgLookFailed = false;

        if (mHlgProgram != null) {
            GLES20.glDeleteProgram(mHlgProgram.program);
            mHlgProgram = null;
        }
        mHlgFailed = false;
        int[] textures = {mMaskTexture, mBackgroundTexture};
        GLES20.glDeleteTextures(textures.length, textures, 0);
        mMaskTexture = 0;
        mBackgroundTexture = 0;
        mMaskWidth = 0;
        mMaskHeight = 0;
        mUploadedMask = null;
        synchronized (mRecentMasks) {
            mRecentMasks.clear();
        }
        mVertices = null;
        // The image went with its texture; the next renderer uploads it again, unless a newer
        // one, or none, has been set since.
        mHasBackgroundImage = false;
        Bitmap background = mBackground;
        if (background != null) {
            mPendingBackground.compareAndSet(null, background);
        }
    }

    /**
     * Whether the camera segments its frames for this replacer, so a picture waits, within a
     * bound, for a mask made at its own moment. The camera sets this; a model of an app's own
     * hands over masks that say nothing of time, and pictures never wait on those.
     *
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    public void setSegmentedByCamera(boolean segmented) {
        mSegmentedByCamera = segmented;
    }

    /**
     * Whether a picture taken at a time can be drawn: once a mask from that moment or after has
     * arrived, since the mask nearest to it is then known; straight away when the camera is not
     * segmenting for this replacer or its masks say nothing of time.
     */
    boolean hasMaskFor(long timestampNanos) {
        if (!mSegmentedByCamera || timestampNanos <= 0) {
            return true;
        }
        synchronized (mRecentMasks) {
            SegmentationMask newest = mRecentMasks.peekLast();
            return newest != null && (newest.getTimestampNanos() == 0
                    || newest.getTimestampNanos() >= timestampNanos);
        }
    }

    /**
     * The mask to draw a frame with: the one made nearest to it. For a preview frame that is the
     * newest, since masks arrive after their frames; for a picture, the one either side of it.
     * Masks that say nothing of time give the newest.
     */
    @Nullable
    private SegmentationMask maskFor(long timestampNanos) {
        synchronized (mRecentMasks) {
            SegmentationMask nearest = mRecentMasks.peekLast();
            if (nearest == null || timestampNanos <= 0 || nearest.getTimestampNanos() == 0) {
                return nearest;
            }
            SegmentationMask newest = nearest;
            long distance = Math.abs(nearest.getTimestampNanos() - timestampNanos);
            for (SegmentationMask mask : mRecentMasks) {
                long from = Math.abs(mask.getTimestampNanos() - timestampNanos);
                if (from < distance) {
                    nearest = mask;
                    distance = from;
                }
            }
            // So far from every mask that the frame and the masks keep different clocks, and
            // the nearest by the numbers could be the oldest.
            return distance <= MAX_MASK_GAP_NANOS ? nearest : newest;
        }
    }

    /** Uploads a mask into the mask texture, unless it is already there. */
    private void uploadMask(@Nullable SegmentationMask mask) {
        if (mask == null || mask == mUploadedMask) {
            return;
        }
        mUploadedMask = mask;
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mMaskTexture);
        MaskTexture.upload(mask);
        mMaskWidth = mask.getWidth();
        mMaskHeight = mask.getHeight();
        mMaskSourceWidth = mask.getSourceWidth();
        mMaskSourceHeight = mask.getSourceHeight();
        mMaskMirrored = mask.isMirrored();
        mMaskCentred = mask.isCentred();
    }

    /** Uploads the newest background image, if one arrived since the last frame. */
    private void uploadPendingBackground() {
        Bitmap background = mPendingBackground.getAndSet(null);
        if (background == null || background.isRecycled()) {
            return;
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mBackgroundTexture);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, background, 0);
        mHasBackgroundImage = true;
        mBackgroundWidth = background.getWidth();
        mBackgroundHeight = background.getHeight();
    }

    /**
     * Where each point of a frame reads the background image, as {@link #backgroundMatrix}
     * reads it, but filling only the middle of the frame cut to {@code shownShape}, width over
     * height, the part a view of that shape shows; or the whole frame for a shape of 0.
     */
    @VisibleForTesting
    @NonNull
    static float[] shownBackgroundMatrix(int frameWidth, int frameHeight, int imageWidth,
            int imageHeight, float shownShape) {
        if (shownShape <= 0f || frameWidth <= 0 || frameHeight <= 0) {
            return backgroundMatrix(frameWidth, frameHeight, imageWidth, imageHeight);
        }
        float frameShape = (float) frameWidth / frameHeight;
        // The share of the frame's width and height the view shows, about its centre.
        float across = Math.min(1f, shownShape / frameShape);
        float down = Math.min(1f, frameShape / shownShape);
        float[] cropped = backgroundMatrix(Math.round(frameWidth * across),
                Math.round(frameHeight * down), imageWidth, imageHeight);
        // A point of the frame onto the shown part, about the same centre, then onto the image.
        float[] toShown = GlMath.identity();
        toShown[0] = 1f / across;
        toShown[5] = 1f / down;
        toShown[12] = 0.5f - 0.5f / across;
        toShown[13] = 0.5f - 0.5f / down;
        float[] matrix = new float[16];
        Matrix.multiplyMM(matrix, 0, cropped, 0, toShown, 0);
        return matrix;
    }

    /**
     * Where each point of a frame reads the background image: top row first, unmirrored, and
     * cropped about its centre to the frame's shape, so it fills the frame without stretching
     * whatever shape the backend's frames are.
     */
    @VisibleForTesting
    @NonNull
    static float[] backgroundMatrix(int frameWidth, int frameHeight, int imageWidth,
            int imageHeight) {
        return croppedToFrame(GlMath.topRowFirst(false), frameWidth, frameHeight, imageWidth,
                imageHeight);
    }

    /**
     * The matrix, reading an image cropped about its centre to the frame's shape rather than
     * stretched over it. Mirroring commutes with the crop, which is about the same centre.
     */
    @VisibleForTesting
    @NonNull
    static float[] croppedToFrame(@NonNull float[] matrix, int frameWidth, int frameHeight,
            int imageWidth, int imageHeight) {
        if (frameWidth <= 0 || frameHeight <= 0 || imageWidth <= 0 || imageHeight <= 0) {
            return matrix;
        }
        float frameShape = (float) frameWidth / frameHeight;
        float imageShape = (float) imageWidth / imageHeight;
        // The share of the image's width and height the frame shows.
        float across = Math.min(1f, frameShape / imageShape);
        float down = Math.min(1f, imageShape / frameShape);
        // Scales the coordinate the flip produced about the centre: s' = 0.5 + (s - 0.5) * k.
        matrix[0] *= across;
        matrix[4] *= across;
        matrix[12] = 0.5f + (matrix[12] - 0.5f) * across;
        matrix[1] *= down;
        matrix[5] *= down;
        matrix[13] = 0.5f + (matrix[13] - 0.5f) * down;
        return matrix;
    }

    /** A 2D texture clamped and linear, which is what both of these want. */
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
            throw new IllegalStateException("Background shader would not compile: " + log);
        }
        return shader;
    }
}
