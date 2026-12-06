package com.xlythe.sample.camera;

import android.opengl.GLES20;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

import com.xlythe.view.camera.ArAnchor;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.GlFrame;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.xlythe.sample.camera.MainActivity.TAG;

/**
 * Stands a pillar of light on every anchor, hidden wherever something real stands in front of it.
 *
 * <p>The pillar is light, not paint: a white-hot core inside a beam of the theme's accent colour,
 * with a soft glow round it and a pool of light on the floor at its foot, all added to the picture
 * rather than drawn over it. The beam is a quad turned about the vertical to face the camera, lit
 * as a cylinder would be - brightest through the middle, where there is most of it to see through
 * - so it reads as round from any side. Slow bands of light climb it and it breathes a little, but
 * where it stands comes from the anchor alone, read again for every frame.</p>
 *
 * <p>What hides it is the depth AR measures: every fragment compares how far away it is with how
 * far away the scene is at the same place in the camera's picture, and fades out over the last
 * few centimetres behind it, so a chair leg passes in front of the light rather than the light
 * being painted over the chair.</p>
 *
 * <p>All of the library's part is three calls on the frame - the projection, the view and the
 * depth texture - and the anchors' model matrices. Everything about how the light looks is
 * here.</p>
 */
final class PillarRenderer implements FrameRenderer {
    /** How tall a pillar stands, in metres. */
    @VisibleForTesting
    static final float HEIGHT_METERS = 2.4f;

    /** The beam's radius, in metres: it is 30 cm across. */
    @VisibleForTesting
    static final float RADIUS_METERS = 0.15f;

    /** How far the glow reaches from the middle of the beam, in beam radii. */
    @VisibleForTesting
    static final float GLOW_RADII = 2.6f;

    /** The radius of the pool of light at the pillar's foot, in metres. */
    @VisibleForTesting
    static final float POOL_RADIUS_METERS = 0.5f;

    /** The nearest anything is drawn, in metres. Nearer than a phone's lens is pointless. */
    @VisibleForTesting
    static final float NEAR_METERS = 0.05f;

    /** The furthest anything is drawn, in metres. */
    @VisibleForTesting
    static final float FAR_METERS = 100f;

    /**
     * How long the light takes to come back to where it started, in seconds: six breaths of
     * 1.6 s, the length of a breath in the library's visual language. Every motion in the shader
     * repeats a whole number of times in it, so wrapping round is seamless.
     */
    @VisibleForTesting
    static final float LOOP_SECONDS = 9.6f;

    /** The least saturation a colour is drawn with, so a muted one still glows. */
    private static final float MIN_SATURATION = 0.7f;

    /** The least value a colour is drawn with, so a dark one still glows. */
    private static final float MIN_VALUE = 0.95f;

    /** Below this saturation a colour counts as grey, and stays grey. */
    private static final float GREY_SATURATION = 0.05f;

    /**
     * Stands the beam or the pool at the anchor, and says how far away each corner is.
     *
     * <p>The beam's corner runs from -1 to 1 across and 0 to 1 up; the pool's from -1 to 1 along
     * both of the floor's axes.</p>
     */
    @VisibleForTesting
    static final String VERTEX_SHADER =
            "uniform mat4 uProjection;\n"
                    + "uniform mat4 uView;\n"
                    + "uniform vec3 uBase;\n"
                    + "uniform vec3 uAcross;\n"
                    + "uniform float uHeight;\n"
                    + "uniform float uPoolRadius;\n"
                    + "uniform float uPool;\n"
                    + "attribute vec2 aCorner;\n"
                    + "varying vec2 vCorner;\n"
                    + "varying vec4 vClip;\n"
                    + "varying float vDistance;\n"
                    + "varying float vRise;\n"
                    + "void main() {\n"
                    + "  vec3 world;\n"
                    + "  if (uPool > 0.5) {\n"
                    + "    world = uBase + vec3(aCorner.x, 0.0, aCorner.y) * uPoolRadius;\n"
                    + "  } else {\n"
                    + "    world = uBase + uAcross * aCorner.x\n"
                    + "        + vec3(0.0, uHeight * aCorner.y, 0.0);\n"
                    + "  }\n"
                    + "  vec4 eye = uView * vec4(world, 1.0);\n"
                    + "  vDistance = -eye.z;\n"
                    + "  vClip = uProjection * eye;\n"
                    + "  vCorner = aCorner;\n"
                    + "  vRise = world.y - uBase.y;\n"
                    + "  gl_Position = vClip;\n"
                    + "}\n";

    /**
     * Lights the beam as a cylinder of glowing air and the pool as a soft disc, and fades either
     * out wherever the scene is nearer.
     *
     * <p>Across the beam, in radii from its middle: the light of a cylinder seen side on, which is
     * how much of it a ray passes through; a narrow white-hot core; and a glow that reaches well
     * past the edge, dies away before the quad ends, and rises out of the pool rather than
     * stopping at the floor in a line. Up it: brightest at the foot, steady through the lower
     * third, then dissolving to nothing at the top. Bands of light climb it slowly and the whole
     * breathes, by a few percent, never enough to move it.</p>
     *
     * <p>Depth arrives as millimetres split over two bytes, low in luminance and high in alpha,
     * and is sampled where the camera's own picture is: the frame's texture matrix applied to where
     * this fragment lands on the frame.</p>
     */
    @VisibleForTesting
    static final String FRAGMENT_SHADER =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
                    + "precision highp float;\n"
                    + "#else\n"
                    + "precision mediump float;\n"
                    + "#endif\n"
                    + "uniform sampler2D uDepth;\n"
                    + "uniform mat4 uTexMatrix;\n"
                    + "uniform float uHasDepth;\n"
                    + "uniform vec3 uColor;\n"
                    + "uniform float uPool;\n"
                    + "uniform float uGlowRadii;\n"
                    + "uniform float uTime;\n"
                    + "uniform float uLoop;\n"
                    + "varying vec2 vCorner;\n"
                    + "varying vec4 vClip;\n"
                    + "varying float vDistance;\n"
                    + "varying float vRise;\n"
                    + "const float TAU = 6.2831853;\n"
                    + "void main() {\n"
                    + "  float phase = TAU * uTime / uLoop;\n"
                    + "  float breath = 0.94 + 0.06 * cos(phase * 6.0);\n"
                    + "  vec3 bodyColor = mix(uColor, vec3(1.0), 0.4);\n"
                    + "  vec3 hotColor = mix(uColor, vec3(1.0), 0.95);\n"
                    + "  vec3 light;\n"
                    + "  float softness;\n"
                    + "  if (uPool > 0.5) {\n"
                    + "    float d = length(vCorner);\n"
                    + "    float pool = exp(-d * d * 4.0) * (1.0 - smoothstep(0.7, 1.0, d));\n"
                    + "    float spot = exp(-d * d * 60.0);\n"
                    + "    light = (uColor * 0.65 * pool + hotColor * 0.5 * spot) * breath;\n"
                    + "    softness = 0.25;\n"
                    + "  } else {\n"
                    + "    float r = abs(vCorner.x) * uGlowRadii;\n"
                    + "    float body = sqrt(max(1.0 - r * r, 0.0));\n"
                    + "    float core = exp(-r * r * 16.0);\n"
                    + "    float up = vCorner.y;\n"
                    + "    float glow = exp(-r * r * 0.6)\n"
                    + "        * (1.0 - smoothstep(uGlowRadii * 0.75, uGlowRadii, r))\n"
                    + "        * smoothstep(0.0, 0.04, up);\n"
                    + "    float rise = (1.0 - smoothstep(0.35, 1.0, up))\n"
                    + "        * (0.85 + 0.15 * exp(-up * 12.0));\n"
                    + "    float bands = 0.5 + 0.5 * sin(vRise * 5.0 - phase * 2.0\n"
                    + "        + 1.3 * sin(vRise * 1.7 + phase));\n"
                    + "    float shimmer = 0.85 + 0.15 * bands;\n"
                    + "    light = (uColor * 0.32 * glow + bodyColor * 0.55 * body * shimmer\n"
                    + "        + hotColor * 0.9 * core * (0.92 + 0.08 * bands)) * rise * breath;\n"
                    + "    softness = 0.1;\n"
                    + "  }\n"
                    + "  if (uHasDepth > 0.5) {\n"
                    + "    vec2 frame = vClip.xy / vClip.w * 0.5 + 0.5;\n"
                    + "    vec2 camera = (uTexMatrix * vec4(frame, 0.0, 1.0)).xy;\n"
                    + "    vec4 texel = texture2D(uDepth, camera);\n"
                    + "    float scene = dot(texel.ra, vec2(255.0, 65280.0)) / 1000.0;\n"
                    + "    if (scene > 0.0) {\n"
                    + "      light *= clamp((scene - vDistance) / softness + 1.0, 0.0, 1.0);\n"
                    + "    }\n"
                    + "  }\n"
                    + "  gl_FragColor = vec4(light, 0.0);\n"
                    + "}\n";

    /** The beam's corners: across from -1 to 1, up from 0 to 1, as a strip. */
    private static final float[] BEAM_CORNERS = {-1f, 0f, 1f, 0f, -1f, 1f, 1f, 1f};

    /** The pool's corners, from -1 to 1 along both of the floor's axes, as a strip. */
    private static final float[] POOL_CORNERS = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};

    /** The anchors to stand pillars on. Added on the main thread, read on the render thread. */
    private final List<ArAnchor> mAnchors = new CopyOnWriteArrayList<>();

    /** The beam, in native memory as GL reads it. */
    private final FloatBuffer mBeam = corners(BEAM_CORNERS);

    /** The pool, in native memory as GL reads it. */
    private final FloatBuffer mPool = corners(POOL_CORNERS);

    /** The frame's projection, filled for each output. */
    private final float[] mProjection = new float[16];

    /** The frame's view, filled for each output. */
    private final float[] mView = new float[16];

    /** The anchors' model matrices for the frame being drawn. Render thread only. */
    private final List<float[]> mModels = new ArrayList<>();

    /** Spare model matrices, kept between frames so drawing allocates nothing. */
    private final List<float[]> mSpareModels = new ArrayList<>();

    /** The light's colour, as red, green and blue from 0 to 1. Set from the main thread. */
    private volatile float[] mColor = vivid(0xFF388E3C);

    /**
     * How much slower than normal the light moves, from the system's animator duration scale. 0
     * holds it still. Set from the main thread.
     */
    private volatile float mDurationScale = 1f;

    /** When the light started moving, on the uptime clock. */
    private final long mStartMillis = SystemClock.uptimeMillis();

    /** The pillar's program, or 0 before the renderer starts. */
    private int mProgram;

    /** Where the program reads the frame's projection. */
    private int mProjectionLocation;
    /** Where it reads the frame's view. */
    private int mViewLocation;
    /** Where it reads the pillar's foot, in the world. */
    private int mBaseLocation;
    /** Where it reads half the beam's quad, level and square to the camera. */
    private int mAcrossLocation;
    /** Where it reads the pillar's height. */
    private int mHeightLocation;
    /** Where it reads the pool's radius. */
    private int mPoolRadiusLocation;
    /** Where it reads whether it draws the pool or the beam. */
    private int mPoolLocation;
    /** Where it reads each corner of the quad. */
    private int mCornerLocation;
    /** Where it reads the depth texture's unit. */
    private int mDepthLocation;
    /** Where it reads the frame's texture matrix, which places the depth. */
    private int mTexMatrixLocation;
    /** Where it reads whether there is depth to hide behind. */
    private int mHasDepthLocation;
    /** Where it reads the light's colour. */
    private int mColorLocation;
    /** Where it reads how far the glow reaches, in beam radii. */
    private int mGlowRadiiLocation;
    /** Where it reads how far through its loop the light is, in seconds. */
    private int mTimeLocation;
    /** Where it reads how long the loop is. */
    private int mLoopLocation;

    /** Stands a pillar on an anchor. */
    void add(@NonNull ArAnchor anchor) {
        mAnchors.add(anchor);
    }

    /** Takes every pillar down. */
    void clear() {
        for (ArAnchor anchor : mAnchors) {
            anchor.detach();
        }
        mAnchors.clear();
    }

    /** Colours the light, from the theme: drawn vivid, as every light in the library is. */
    void setColor(@ColorInt int color) {
        mColor = vivid(color);
    }

    /**
     * Slows the light's motion as the system slows animations, and holds it still when they are
     * off.
     */
    void setDurationScale(float scale) {
        mDurationScale = scale;
    }

    @Override
    public void onRendererStarted() {
        mProgram = link(VERTEX_SHADER, FRAGMENT_SHADER);
        mProjectionLocation = GLES20.glGetUniformLocation(mProgram, "uProjection");
        mViewLocation = GLES20.glGetUniformLocation(mProgram, "uView");
        mBaseLocation = GLES20.glGetUniformLocation(mProgram, "uBase");
        mAcrossLocation = GLES20.glGetUniformLocation(mProgram, "uAcross");
        mHeightLocation = GLES20.glGetUniformLocation(mProgram, "uHeight");
        mPoolRadiusLocation = GLES20.glGetUniformLocation(mProgram, "uPoolRadius");
        mPoolLocation = GLES20.glGetUniformLocation(mProgram, "uPool");
        mCornerLocation = GLES20.glGetAttribLocation(mProgram, "aCorner");
        mDepthLocation = GLES20.glGetUniformLocation(mProgram, "uDepth");
        mTexMatrixLocation = GLES20.glGetUniformLocation(mProgram, "uTexMatrix");
        mHasDepthLocation = GLES20.glGetUniformLocation(mProgram, "uHasDepth");
        mColorLocation = GLES20.glGetUniformLocation(mProgram, "uColor");
        mGlowRadiiLocation = GLES20.glGetUniformLocation(mProgram, "uGlowRadii");
        mTimeLocation = GLES20.glGetUniformLocation(mProgram, "uTime");
        mLoopLocation = GLES20.glGetUniformLocation(mProgram, "uLoop");
    }

    @Override
    public void onRendererStopped() {
        if (mProgram != 0) {
            GLES20.glDeleteProgram(mProgram);
            mProgram = 0;
        }
    }

    @Override
    public boolean onDrawFrame(@NonNull GlFrame frame) {
        frame.drawCameraFrame();
        if (mProgram == 0 || mAnchors.isEmpty()
                || !frame.getProjectionMatrix(mProjection, NEAR_METERS, FAR_METERS)
                || !frame.getViewMatrix(mView)) {
            return true;
        }
        // Each anchor where AR has it for this frame, read now rather than kept from an earlier
        // one: the view is this frame's, and the two have to agree.
        mSpareModels.addAll(mModels);
        mModels.clear();
        for (ArAnchor anchor : mAnchors) {
            float[] model = mSpareModels.isEmpty()
                    ? new float[16] : mSpareModels.remove(mSpareModels.size() - 1);
            if (anchor.getModelMatrix(model)) {
                mModels.add(model);
            } else {
                mSpareModels.add(model);
            }
        }
        draw(mProjection, mView, frame.getTextureMatrix(), frame.getDepthTextureName(),
                loopSeconds(SystemClock.uptimeMillis() - mStartMillis, mDurationScale), mModels);
        return true;
    }

    /**
     * Draws a pillar at each model matrix's origin, over whatever is drawn already.
     *
     * @param textureMatrix the frame's, which says where the depth for each point of it is
     * @param depthTexture the frame's depth, or 0 for none
     * @param seconds how far through its loop the light is
     */
    @VisibleForTesting
    void draw(@NonNull float[] projection, @NonNull float[] view, @NonNull float[] textureMatrix,
            int depthTexture, float seconds, @NonNull List<float[]> models) {
        if (mProgram == 0 || models.isEmpty()) {
            return;
        }
        // Where the camera stands, which each beam turns to face: the view matrix's inverse
        // translation.
        float cameraX = -(view[0] * view[12] + view[1] * view[13] + view[2] * view[14]);
        float cameraZ = -(view[8] * view[12] + view[9] * view[13] + view[10] * view[14]);
        float halfWidth = RADIUS_METERS * GLOW_RADII;

        GLES20.glUseProgram(mProgram);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE);
        GLES20.glUniformMatrix4fv(mProjectionLocation, 1, false, projection, 0);
        GLES20.glUniformMatrix4fv(mViewLocation, 1, false, view, 0);
        GLES20.glUniformMatrix4fv(mTexMatrixLocation, 1, false, textureMatrix, 0);
        GLES20.glUniform1f(mHeightLocation, HEIGHT_METERS);
        GLES20.glUniform1f(mPoolRadiusLocation, POOL_RADIUS_METERS);
        GLES20.glUniform1f(mGlowRadiiLocation, GLOW_RADII);
        GLES20.glUniform1f(mTimeLocation, seconds);
        GLES20.glUniform1f(mLoopLocation, LOOP_SECONDS);
        GLES20.glUniform3fv(mColorLocation, 1, mColor, 0);
        GLES20.glUniform1f(mHasDepthLocation, depthTexture == 0 ? 0f : 1f);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, depthTexture);
        GLES20.glUniform1i(mDepthLocation, 0);
        GLES20.glEnableVertexAttribArray(mCornerLocation);

        for (float[] model : models) {
            float baseX = model[12];
            float baseY = model[13];
            float baseZ = model[14];
            GLES20.glUniform3f(mBaseLocation, baseX, baseY, baseZ);

            // The pool first, so the beam's foot rises out of it.
            GLES20.glUniform1f(mPoolLocation, 1f);
            mPool.position(0);
            GLES20.glVertexAttribPointer(mCornerLocation, 2, GLES20.GL_FLOAT, false, 0, mPool);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

            float towardX = cameraX - baseX;
            float towardZ = cameraZ - baseZ;
            float length = (float) Math.hypot(towardX, towardZ);
            if (length < 1e-3f) {
                // Straight overhead, where a beam seen end on is the pool's spot already.
                continue;
            }
            // Across the beam is level and square to the line to the camera.
            GLES20.glUniform1f(mPoolLocation, 0f);
            GLES20.glUniform3f(mAcrossLocation, towardZ / length * halfWidth, 0f,
                    -towardX / length * halfWidth);
            mBeam.position(0);
            GLES20.glVertexAttribPointer(mCornerLocation, 2, GLES20.GL_FLOAT, false, 0, mBeam);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }

        GLES20.glDisableVertexAttribArray(mCornerLocation);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glUseProgram(0);
    }

    /**
     * How far through its loop the light is, in seconds, after it has been moving for a while:
     * slowed as the system slows animations, and held at the start when they are off.
     */
    @VisibleForTesting
    static float loopSeconds(long elapsedMillis, float durationScale) {
        if (!(durationScale > 0f)) {
            return 0f;
        }
        double seconds = elapsedMillis / 1000.0 / durationScale;
        return (float) (seconds % LOOP_SECONDS);
    }

    /**
     * A colour as the library draws light: its hue kept, with at least {@link #MIN_SATURATION}
     * and {@link #MIN_VALUE}, so a theme's muted colour still glows. A grey stays grey, only
     * brighter.
     *
     * @return red, green and blue, from 0 to 1
     */
    @VisibleForTesting
    @NonNull
    static float[] vivid(@ColorInt int color) {
        float r = ((color >> 16) & 0xff) / 255f;
        float g = ((color >> 8) & 0xff) / 255f;
        float b = (color & 0xff) / 255f;
        float max = Math.max(r, Math.max(g, b));
        float min = Math.min(r, Math.min(g, b));
        float chroma = max - min;
        float saturation = max == 0f ? 0f : chroma / max;
        float value = Math.max(max, MIN_VALUE);
        if (saturation < GREY_SATURATION) {
            return new float[] {value, value, value};
        }
        float hue;
        if (max == r) {
            hue = ((g - b) / chroma + 6f) % 6f;
        } else if (max == g) {
            hue = (b - r) / chroma + 2f;
        } else {
            hue = (r - g) / chroma + 4f;
        }
        saturation = Math.max(saturation, MIN_SATURATION);
        // Back from hue, saturation and value, with the hue in sixths of a turn.
        float c = value * saturation;
        float x = c * (1f - Math.abs(hue % 2f - 1f));
        float m = value - c;
        float[] rgb;
        switch ((int) hue) {
            case 0:
                rgb = new float[] {c, x, 0f};
                break;
            case 1:
                rgb = new float[] {x, c, 0f};
                break;
            case 2:
                rgb = new float[] {0f, c, x};
                break;
            case 3:
                rgb = new float[] {0f, x, c};
                break;
            case 4:
                rgb = new float[] {x, 0f, c};
                break;
            default:
                rgb = new float[] {c, 0f, x};
                break;
        }
        return new float[] {rgb[0] + m, rgb[1] + m, rgb[2] + m};
    }

    @NonNull
    private static FloatBuffer corners(@NonNull float[] corners) {
        FloatBuffer buffer = ByteBuffer.allocateDirect(corners.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        buffer.put(corners).position(0);
        return buffer;
    }

    private static int link(@NonNull String vertexSource, @NonNull String fragmentSource) {
        int vertex = compile(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fragment = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertex);
        GLES20.glAttachShader(program, fragment);
        GLES20.glLinkProgram(program);
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) {
            Log.e(TAG, "The pillar would not link: " + GLES20.glGetProgramInfoLog(program));
            GLES20.glDeleteProgram(program);
            return 0;
        }
        return program;
    }

    private static int compile(int type, @NonNull String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            Log.e(TAG, "The pillar would not compile: " + GLES20.glGetShaderInfoLog(shader));
        }
        return shader;
    }
}
