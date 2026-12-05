package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.util.Log;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.gl.LogCurve;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Locale;

/**
 * The log curve's GLSL, as the pipeline compiles it, on this device's GPU: a ramp of HLG values
 * across a row, encoded by {@link LogCurve#TO_LOG}, read back and held to the Java twin the LUT
 * is built from.
 */
public final class LogCurveGpuDeviceTest {
    /** Where the numbers go: {@code adb logcat -s LogVideo}. */
    private static final String TAG = "LogVideo";

    /** How many HLG values the ramp holds, one a pixel. */
    private static final int WIDTH = 256;

    /** How far the GPU's 8-bit answer may be from the Java twin's, in code values. */
    private static final float TOLERANCE = 1.5f / 255;

    private static final String VERTEX_SHADER =
            "attribute vec4 aPosition;\n"
            + "void main() {\n"
            + "  gl_Position = aPosition;\n"
            + "}\n";

    private static final String FRAGMENT_SHADER =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
            + "precision highp float;\n"
            + "#else\n"
            + "precision mediump float;\n"
            + "#endif\n"
            + "uniform float uWidth;\n"
            + LogCurve.TO_LOG
            + "void main() {\n"
            + "  float hlg = floor(gl_FragCoord.x) / (uWidth - 1.0);\n"
            + "  gl_FragColor = vec4(hlgToLog(vec3(hlg)), 1.0);\n"
            + "}\n";

    private EGLDisplay display;
    private EGLContext context;
    private EGLSurface surface;

    @Before
    public void makeAContext() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        assertTrue(EGL14.eglInitialize(display, version, 0, version, 1));
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        assertTrue(EGL14.eglChooseConfig(display, new int[] {
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE,
        }, 0, configs, 0, 1, count, 0));
        assertTrue("an RGBA8 pbuffer config", count[0] > 0);
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        surface = EGL14.eglCreatePbufferSurface(display, configs[0],
                new int[] {EGL14.EGL_WIDTH, WIDTH, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        assertTrue(EGL14.eglMakeCurrent(display, surface, surface, context));
    }

    @After
    public void releaseTheContext() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(display, surface);
        EGL14.eglDestroyContext(display, context);
        EGL14.eglTerminate(display);
    }

    /** Every HLG value of the ramp encodes on the GPU as the Java twin encodes it. */
    @Test
    public void theGpuEncodesTheCurveAsTheJavaTwinDoes() {
        int program = link(VERTEX_SHADER, FRAGMENT_SHADER);
        GLES20.glViewport(0, 0, WIDTH, 1);
        GLES20.glUseProgram(program);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uWidth"), WIDTH);
        FloatBuffer quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        quad.put(new float[] {-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
        int position = GLES20.glGetAttribLocation(program, "aPosition");
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 8, quad);
        GLES20.glEnableVertexAttribArray(position);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        ByteBuffer pixels = ByteBuffer.allocateDirect(WIDTH * 4).order(ByteOrder.nativeOrder());
        GLES20.glReadPixels(0, 0, WIDTH, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels);
        assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError());

        float worst = 0;
        StringBuilder sampled = new StringBuilder();
        for (int x = 0; x < WIDTH; x++) {
            float hlg = x / (WIDTH - 1f);
            float expected = LogCurve.fromHlg(new float[] {hlg, hlg, hlg})[0];
            float red = (pixels.get(x * 4) & 0xFF) / 255f;
            float green = (pixels.get(x * 4 + 1) & 0xFF) / 255f;
            worst = Math.max(worst, Math.abs(red - expected));
            assertEquals("HLG " + hlg, expected, red, TOLERANCE);
            assertEquals("grey stays grey", red, green, 0f);
            if (x % 32 == 0 || x == WIDTH - 1) {
                sampled.append(String.format(Locale.US, " %.3f->%.4f(gpu %.4f)", hlg, expected,
                        red));
            }
        }
        Log.i(TAG, String.format(Locale.US, "GPU log curve, worst %.2f/255 from the Java twin:",
                worst * 255) + sampled);
        GLES20.glDeleteProgram(program);
    }

    private static int link(@NonNull String vertex, @NonNull String fragment) {
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, compile(GLES20.GL_VERTEX_SHADER, vertex));
        GLES20.glAttachShader(program, compile(GLES20.GL_FRAGMENT_SHADER, fragment));
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        assertEquals(GLES20.glGetProgramInfoLog(program), GLES20.GL_TRUE, linked[0]);
        return program;
    }

    private static int compile(int type, @NonNull String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        assertNotEquals(GLES20.glGetShaderInfoLog(shader), 0, compiled[0]);
        return shader;
    }
}
