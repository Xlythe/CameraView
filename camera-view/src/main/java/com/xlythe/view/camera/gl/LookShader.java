package com.xlythe.view.camera.gl;

import android.opengl.GLES20;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import java.nio.ByteBuffer;

/**
 * The part of a fragment shader that draws a {@link Look}, and the uniforms and textures it
 * reads, shared by {@link LookFilter} and {@link BackgroundReplacer}: the baked grade's table,
 * and for halation, the highlight map {@link HalationPass} draws.
 *
 * <p>GLES 2.0 has no 3D textures, so the baked grade is uploaded as its blue slices side by side,
 * {@value Look#TABLE_SIZE} squares in a row, and read as two bilinear lookups in neighbouring
 * slices mixed by blue: trilinear, as {@link Look#apply} reads the same table on the CPU.</p>
 *
 * <p>Every method that calls GL runs on the render thread with the context current.</p>
 */
final class LookShader {
    /**
     * The shader functions: {@code look(colour, position)} takes a colour from 0 to 1 and where
     * it is, from 0 to 1 across the output, and returns the colour with the look applied, its
     * halation included. The texture units and the uniforms are set by {@link #bind}. A program
     * that uses this declares {@code precision highp float} where the device has it: a table
     * 1089 texels wide is read to the half texel, finer than mediump resolves.
     */
    static final String FUNCTIONS =
            "uniform sampler2D uLookTable;\n"
            // the highlight map halation glows from
            + "uniform sampler2D uLookGlow;\n"
            // width, height, grain seed, and whether there is a table
            + "uniform vec4 uLookShape;\n"
            // vignette amount, vignette start, grain amount, grain size in pixels
            + "uniform vec4 uLookTexture;\n"
            // halation amount, its radius across and up as shares of the output, and unused
            + "uniform vec4 uLookHalation;\n"
            // the glow at a point: the highlight map read in a disc on a golden-angle spiral,
            // weighted towards the middle, as Look#disc reads it
            + "float lookGlow(vec2 position) {\n"
            + "  float sum = 0.0;\n"
            + "  float total = 0.0;\n"
            + "  for (int i = 0; i < " + Look.HALATION_TAPS + "; i++) {\n"
            + "    float r = sqrt((float(i) + 0.5) / " + Look.HALATION_TAPS + ".0);\n"
            + "    float angle = float(i) * " + (float) (Math.PI * (3 - Math.sqrt(5))) + ";\n"
            + "    float weight = 1.0 - 0.75 * r * r;\n"
            + "    vec2 tap = position + vec2(cos(angle), sin(angle)) * r * uLookHalation.yz;\n"
            + "    sum += weight * texture2D(uLookGlow, tap).r;\n"
            + "    total += weight;\n"
            + "  }\n"
            + "  return sum / total;\n"
            + "}\n"
            + "vec3 lookUpTable(vec3 colour) {\n"
            + "  float size = " + Look.TABLE_SIZE + ".0;\n"
            + "  vec3 c = clamp(colour, 0.0, 1.0) * (size - 1.0);\n"
            + "  float slice = floor(c.b);\n"
            + "  float next = min(slice + 1.0, size - 1.0);\n"
            + "  float x = (c.r + 0.5) / (size * size);\n"
            + "  float y = (c.g + 0.5) / size;\n"
            + "  vec3 low = texture2D(uLookTable, vec2(x + slice / size, y)).rgb;\n"
            + "  vec3 high = texture2D(uLookTable, vec2(x + next / size, y)).rgb;\n"
            + "  return mix(low, high, c.b - slice);\n"
            + "}\n"
            + "float lookHash(vec2 cell) {\n"
            + "  float value = sin(dot(cell, vec2(12.9898, 78.233)) + uLookShape.z) * 43758.5453;\n"
            + "  return fract(value) * 2.0 - 1.0;\n"
            + "}\n"
            + "float lookNoise(vec2 pixel) {\n"
            + "  vec2 cells = pixel / uLookTexture.w;\n"
            + "  vec2 cell = floor(cells);\n"
            + "  vec2 f = cells - cell;\n"
            + "  vec2 s = f * f * (3.0 - 2.0 * f);\n"
            + "  float upper = mix(lookHash(cell), lookHash(cell + vec2(1.0, 0.0)), s.x);\n"
            + "  float lower = mix(lookHash(cell + vec2(0.0, 1.0)),\n"
            + "      lookHash(cell + vec2(1.0, 1.0)), s.x);\n"
            + "  return mix(upper, lower, s.y);\n"
            + "}\n"
            + "vec3 look(vec3 colour, vec2 position) {\n"
            + "  if (uLookHalation.x > 0.0) {\n"
            + "    colour += lookGlow(position) * uLookHalation.x * vec3("
            + Look.HALATION_TINT[0] + ", " + Look.HALATION_TINT[1] + ", "
            + Look.HALATION_TINT[2] + ");\n"
            + "  }\n"
            + "  if (uLookShape.w > 0.5) {\n"
            + "    colour = lookUpTable(colour);\n"
            + "  }\n"
            + "  vec2 pixel = position * uLookShape.xy;\n"
            + "  float corner = length(uLookShape.xy) * 0.5;\n"
            + "  float distance = length(pixel - uLookShape.xy * 0.5) / corner;\n"
            + "  colour *= 1.0 - uLookTexture.x * smoothstep(uLookTexture.y, 1.0, distance);\n"
            + "  if (uLookTexture.z > 0.0) {\n"
            + "    float midTone = 2.0 * dot(colour, vec3(0.299, 0.587, 0.114)) - 1.0;\n"
            + "    float grain = uLookTexture.z * " + Look.GRAIN_STRENGTH + " * lookNoise(pixel);\n"
            + "    colour += grain * (1.0 - midTone * midTone);\n"
            + "  }\n"
            + "  return clamp(colour, 0.0, 1.0);\n"
            + "}\n";

    /** The precision a look's program declares: high where the device has it. */
    static final String PRECISION =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
            + "precision highp float;\n"
            + "#else\n"
            + "precision mediump float;\n"
            + "#endif\n";

    /** The location of the table sampler. */
    private int mTableHandle;
    /** The location of the output's shape, the grain's seed and whether there is a table. */
    private int mShapeHandle;
    /** The location of the vignette and grain. */
    private int mTextureHandle;
    /** The location of the highlight map sampler. */
    private int mGlowHandle;
    /** The location of the halation's amount and radius. */
    private int mHalationHandle;
    /** The 2D texture the table is uploaded into, or 0 before {@link #start}. */
    private int mTable;
    /** The look whose table is uploaded, or null before one is. */
    @Nullable private Look mUploaded;

    /** Finds the uniforms in a linked program that includes {@link #FUNCTIONS}. */
    void start(int program) {
        mTableHandle = GLES20.glGetUniformLocation(program, "uLookTable");
        mShapeHandle = GLES20.glGetUniformLocation(program, "uLookShape");
        mTextureHandle = GLES20.glGetUniformLocation(program, "uLookTexture");
        mGlowHandle = GLES20.glGetUniformLocation(program, "uLookGlow");
        mHalationHandle = GLES20.glGetUniformLocation(program, "uLookHalation");
        int[] names = new int[1];
        GLES20.glGenTextures(1, names, 0);
        if (names[0] == 0) {
            throw new IllegalStateException("GL would not create a texture");
        }
        mTable = names[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mTable);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        mUploaded = null;
    }

    /**
     * Sets the uniforms for a frame, uploading the look's table to a texture unit first if it is
     * not the one there.
     *
     * @param unit the texture unit to read the table from, such as 1 for GL_TEXTURE1
     * @param glowUnit the texture unit to read the highlight map from, which is bound even with
     *     no map, so the sampler never shares a unit with the camera's external texture
     * @param glow the highlight map {@link HalationPass} drew, or 0 to draw without halation
     * @param seed which grain pattern to draw; a new one each frame makes the grain move
     */
    void bind(@NonNull Look look, int unit, int glowUnit, int glow, int width, int height,
            float seed) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + glowUnit);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, glow);
        GLES20.glUniform1i(mGlowHandle, glowUnit);
        float[] radius = look.halationRadius(width, height);
        GLES20.glUniform4fv(mHalationHandle, 1, new float[] {
                glow == 0 ? 0f : look.getHalationAmount(), radius[0], radius[1], 0f}, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mTable);
        boolean graded = look.hasGrade();
        if (graded && look != mUploaded) {
            ByteBuffer pixels = ByteBuffer.allocateDirect(Look.TABLE_SIZE * Look.TABLE_SIZE
                    * Look.TABLE_SIZE * 4);
            pixels.put(texels(look.table())).position(0);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                    Look.TABLE_SIZE * Look.TABLE_SIZE, Look.TABLE_SIZE, 0, GLES20.GL_RGBA,
                    GLES20.GL_UNSIGNED_BYTE, pixels);
            mUploaded = look;
        }
        GLES20.glUniform1i(mTableHandle, unit);
        GLES20.glUniform4fv(mShapeHandle, 1,
                new float[] {width, height, seed, graded ? 1f : 0f}, 0);
        GLES20.glUniform4fv(mTextureHandle, 1, new float[] {look.getVignetteAmount(),
                look.getVignetteStart(), look.getGrainAmount(),
                look.cellSize(width, height)}, 0);
    }

    /** Deletes the table texture. */
    void stop() {
        if (mTable != 0) {
            GLES20.glDeleteTextures(1, new int[] {mTable}, 0);
            mTable = 0;
        }
        mUploaded = null;
    }

    /**
     * A baked table as RGBA texels, its blue slices side by side: the texel at column
     * {@code blue * size + red} and row {@code green} is that sample.
     */
    @VisibleForTesting
    @NonNull
    static byte[] texels(@NonNull float[] table) {
        int size = Look.TABLE_SIZE;
        int width = size * size;
        byte[] texels = new byte[width * size * 4];
        for (int blue = 0; blue < size; blue++) {
            for (int green = 0; green < size; green++) {
                for (int red = 0; red < size; red++) {
                    int from = ColorLut.index(size, red, green, blue);
                    int to = (green * width + blue * size + red) * 4;
                    for (int channel = 0; channel < 3; channel++) {
                        texels[to + channel] = (byte) Math.round(table[from + channel] * 255);
                    }
                    texels[to + 3] = (byte) 255;
                }
            }
        }
        return texels;
    }

    /**
     * A grain pattern for a frame: a different one for each frame, so the grain moves as film's
     * does, kept small so the shader's sine keeps its precision.
     */
    static float seed(long timestampNanos) {
        return (timestampNanos / 1_000_000L) % 1000 / 10f;
    }
}
