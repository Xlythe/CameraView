package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.os.Build;
import android.os.HandlerThread;
import android.os.Handler;
import android.util.Log;
import android.view.Surface;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * What this device's GPU does with a decoder's 10-bit HLG and PQ frames in an external texture,
 * and whether the shader {@link HdrYuv} supplies turns them into the R'G'B' they were made from.
 *
 * <p>The clips, hdr360/*-equirect.mp4 in the test assets, are flat patches of known code values,
 * HEVC Main 10, BT.2020, limited range: from the top, a band of R'G'B' 0.9 (Y'CbCr 852, 512, 512),
 * then four patches across, centred on a quarter of the width each - at the middle 0.75, 0.2,
 * 0.2 (366, 443, 758), to its right 0.2, 0.75, 0.2 (566, 334, 285), at the edges 0.2, 0.2, 0.75
 * (268, 758, 492), and to its left 0.75, 0.75, 0.2 (692, 266, 532) - and a band of 0.1 (152,
 * 512, 512) at the bottom. They were written as 10-bit frames and encoded with x265 at CRF 10,
 * tagged HLG and PQ.</p>
 *
 * <p>Each frame is drawn three ways into a floating-point framebuffer and read back: sampled
 * raw (GL_EXT_YUV_target), sampled the usual way (whatever the GPU's own conversion does, logged
 * only), and through {@link HdrYuv#SAMPLE_FUNCTION} with the matrix the frame's dataspace
 * picks.</p>
 */
@RunWith(AndroidJUnit4.class)
public class HdrYuvDeviceTest {
    private static final String TAG = "HdrYuvDevice";

    /** The frame read, past the first few a decoder may still be settling. */
    private static final int FRAME = 10;

    /** How far a sampled code value may be from what was encoded, over 1023. */
    private static final float CODE_TOLERANCE = 4f / 1023f;

    /** How far a converted R'G'B' value may be from what the frame was made from. */
    private static final float RGB_TOLERANCE = 0.012f;

    private static final String VERTEX =
            "#version 300 es\n"
            + "uniform mat4 uTexMatrix;\n"
            + "in vec2 aPosition;\n"
            + "out vec2 vTexCoord;\n"
            + "void main() {\n"
            + "  gl_Position = vec4(aPosition, 0.0, 1.0);\n"
            + "  vTexCoord = (uTexMatrix * vec4(aPosition * 0.5 + 0.5, 0.0, 1.0)).xy;\n"
            + "}\n";

    private static final String RAW =
            "#version 300 es\n"
            + "#extension GL_EXT_YUV_target : require\n"
            + "precision highp float;\n"
            + "uniform __samplerExternal2DY2YEXT uTexture;\n"
            + "in vec2 vTexCoord;\n"
            + "out vec4 outColor;\n"
            + "void main() {\n"
            + "  outColor = vec4(texture(uTexture, vTexCoord).xyz, 1.0);\n"
            + "}\n";

    private static final String USUAL =
            "#version 300 es\n"
            + "#extension GL_OES_EGL_image_external_essl3 : require\n"
            + "precision highp float;\n"
            + "uniform samplerExternalOES uTexture;\n"
            + "in vec2 vTexCoord;\n"
            + "out vec4 outColor;\n"
            + "void main() {\n"
            + "  outColor = vec4(texture(uTexture, vTexCoord).rgb, 1.0);\n"
            + "}\n";

    private static final String CONVERTED =
            "#version 300 es\n"
            + "#extension GL_EXT_YUV_target : require\n"
            + "precision highp float;\n"
            + HdrYuv.SAMPLE_FUNCTION
            + "in vec2 vTexCoord;\n"
            + "out vec4 outColor;\n"
            + "void main() {\n"
            + "  outColor = vec4(sampleHdr(vTexCoord), 1.0);\n"
            + "}\n";

    /** Where each patch is read, as fractions of the frame from its top left. */
    private static final float[][] POINTS = {
            {0.5f, 0.125f}, {0.5f, 0.5f}, {0.75f, 0.5f}, {0.02f, 0.5f}, {0.25f, 0.5f},
            {0.5f, 0.875f},
    };
    private static final String[] NAMES = {"top", "ahead", "right", "behind", "left", "bottom"};
    /** The code values each patch was encoded with. */
    private static final int[][] CODES = {
            {852, 512, 512}, {366, 443, 758}, {566, 334, 285}, {268, 758, 492}, {692, 266, 532},
            {152, 512, 512},
    };
    /** The R'G'B' each patch was made from. */
    private static final float[][] RGB = {
            {0.9f, 0.9f, 0.9f}, {0.75f, 0.2f, 0.2f}, {0.2f, 0.75f, 0.2f}, {0.2f, 0.2f, 0.75f},
            {0.75f, 0.75f, 0.2f}, {0.1f, 0.1f, 0.1f},
    };

    @Test
    public void hlgFramesSampleAsTheirCodeValues() throws Exception {
        sample("hdr360/hlg-equirect.mp4", HdrEglSurface.HLG);
    }

    @Test
    public void pqFramesSampleAsTheirCodeValues() throws Exception {
        sample("hdr360/pq-equirect.mp4", HdrEglSurface.PQ);
    }

    private void sample(String asset, @HdrEglSurface.ColorSpace int colorSpace) throws Exception {
        assumeTrue("frames name their dataspace from Android 13", Build.VERSION.SDK_INT >= 33);
        Context context = InstrumentationRegistry.getInstrumentation().getContext();
        Log.i(TAG, asset + ": EGL says HLG " + HdrEglSurface.isSupported(HdrEglSurface.HLG)
                + ", PQ " + HdrEglSurface.isSupported(HdrEglSurface.PQ));

        EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        assertTrue(EGL14.eglInitialize(display, version, 0, version, 1));
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        assertTrue(EGL14.eglChooseConfig(display, new int[] {
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE}, 0, configs, 0, 1,
                count, 0));
        EGLContext eglContext = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
        EGLSurface pbuffer = EGL14.eglCreatePbufferSurface(display, configs[0],
                new int[] {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        assertTrue(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext));
        String extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS);
        Log.i(TAG, "GPU: " + GLES20.glGetString(GLES20.GL_RENDERER) + ", "
                + GLES20.glGetString(GLES20.GL_VERSION));
        assumeTrue("this GPU cannot sample raw Y'CbCr", HdrYuv.canSample(extensions));

        HandlerThread frames = new HandlerThread("frames");
        frames.start();
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        SurfaceTexture texture = null;
        Surface surface = null;
        try {
            int name = texture();
            texture = new SurfaceTexture(name);
            Semaphore available = new Semaphore(0);
            texture.setOnFrameAvailableListener(t -> available.release(),
                    new Handler(frames.getLooper()));
            surface = new Surface(texture);

            try (AssetFileDescriptor fd = context.getAssets().openFd(asset)) {
                extractor.setDataSource(fd.getFileDescriptor(), fd.getStartOffset(),
                        fd.getLength());
            }
            extractor.selectTrack(0);
            MediaFormat format = extractor.getTrackFormat(0);
            int width = format.getInteger(MediaFormat.KEY_WIDTH);
            int height = format.getInteger(MediaFormat.KEY_HEIGHT);
            decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            Log.i(TAG, asset + ": decoder " + decoder.getName() + ", track " + format);
            decoder.configure(format, surface, null, 0);
            decoder.start();
            decodeTo(decoder, extractor, texture, available, FRAME);

            int dataspace = texture.getDataSpace();
            Log.i(TAG, asset + ": frame dataspace 0x" + Integer.toHexString(dataspace)
                    + " (standard " + ((dataspace & HdrYuv.STANDARD_MASK) >> 16)
                    + ", transfer " + ((dataspace & HdrYuv.TRANSFER_MASK) >> 22)
                    + ", range " + ((dataspace & HdrYuv.RANGE_MASK) >> 27) + ")");
            assertEquals("the frames are not in this clip's colour space", colorSpace,
                    HdrYuv.colorSpaceOf(dataspace));
            float[] matrix = new float[16];
            texture.getTransformMatrix(matrix);

            int framebuffer = framebuffer(width, height);
            float[][] raw = draw(RAW, name, matrix, null, width, height);
            float[][] usual = draw(USUAL, name, matrix, null, width, height);
            float[][] converted = draw(CONVERTED, name, matrix, HdrYuv.yuvToRgb(dataspace),
                    width, height);
            GLES20.glDeleteFramebuffers(1, new int[] {framebuffer}, 0);

            StringBuilder failures = new StringBuilder();
            for (int i = 0; i < POINTS.length; i++) {
                Log.i(TAG, String.format(Locale.US, "%s %s: encoded %d %d %d; raw %.4f %.4f %.4f"
                                + " (x1023: %.1f %.1f %.1f); usual sampling %.4f %.4f %.4f;"
                                + " converted %.4f %.4f %.4f, made from %.2f %.2f %.2f",
                        asset, NAMES[i], CODES[i][0], CODES[i][1], CODES[i][2],
                        raw[i][0], raw[i][1], raw[i][2],
                        raw[i][0] * 1023, raw[i][1] * 1023, raw[i][2] * 1023,
                        usual[i][0], usual[i][1], usual[i][2],
                        converted[i][0], converted[i][1], converted[i][2],
                        RGB[i][0], RGB[i][1], RGB[i][2]));
                for (int c = 0; c < 3; c++) {
                    if (Math.abs(raw[i][c] - CODES[i][c] / 1023f) > CODE_TOLERANCE) {
                        failures.append(NAMES[i]).append(" raw channel ").append(c).append('\n');
                    }
                    if (Math.abs(converted[i][c] - RGB[i][c]) > RGB_TOLERANCE) {
                        failures.append(NAMES[i]).append(" converted channel ").append(c)
                                .append('\n');
                    }
                }
            }
            assertEquals(failures.toString(), 0, failures.length());
        } finally {
            if (decoder != null) {
                decoder.stop();
                decoder.release();
            }
            extractor.release();
            if (surface != null) {
                surface.release();
            }
            if (texture != null) {
                texture.release();
            }
            frames.quitSafely();
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
            EGL14.eglDestroySurface(display, pbuffer);
            EGL14.eglDestroyContext(display, eglContext);
            EGL14.eglTerminate(display);
        }
    }

    /** Decodes frames onto the texture, latching each, until the one asked for is latched. */
    private static void decodeTo(MediaCodec decoder, MediaExtractor extractor,
            SurfaceTexture texture, Semaphore available, int frame) throws Exception {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        int latched = 0;
        long deadline = System.currentTimeMillis() + 10_000;
        while (latched <= frame) {
            assertTrue("decoding timed out", System.currentTimeMillis() < deadline);
            if (!inputDone) {
                int input = decoder.dequeueInputBuffer(10_000);
                if (input >= 0) {
                    ByteBuffer buffer = decoder.getInputBuffer(input);
                    assertNotNull(buffer);
                    int size = extractor.readSampleData(buffer, 0);
                    if (size < 0) {
                        decoder.queueInputBuffer(input, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        decoder.queueInputBuffer(input, 0, size, extractor.getSampleTime(), 0);
                        extractor.advance();
                    }
                }
            }
            int output = decoder.dequeueOutputBuffer(info, 10_000);
            if (output >= 0) {
                boolean render = info.size > 0;
                decoder.releaseOutputBuffer(output, render);
                if (render) {
                    assertTrue("no frame arrived", available.tryAcquire(2, TimeUnit.SECONDS));
                    texture.updateTexImage();
                    latched++;
                }
            }
        }
    }

    private static int texture() {
        int[] names = new int[1];
        GLES20.glGenTextures(1, names, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, names[0]);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_NEAREST);
        return names[0];
    }

    /** A half-float framebuffer the frame's size, bound. */
    private static int framebuffer(int width, int height) {
        int[] names = new int[1];
        GLES20.glGenTextures(1, names, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, names[0]);
        GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, GLES30.GL_RGBA16F, width, height);
        int[] framebuffer = new int[1];
        GLES20.glGenFramebuffers(1, framebuffer, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, names[0], 0);
        assertEquals("the half-float framebuffer is incomplete",
                GLES20.GL_FRAMEBUFFER_COMPLETE,
                GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER));
        return framebuffer[0];
    }

    /** Draws the frame with a fragment shader and reads back each point. */
    private static float[][] draw(String fragment, int texture, float[] texMatrix,
            float[] yuvToRgb, int width, int height) {
        int program = link(VERTEX, fragment);
        GLES20.glViewport(0, 0, width, height);
        GLES20.glUseProgram(program);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTexMatrix"), 1, false,
                texMatrix, 0);
        if (yuvToRgb != null) {
            GLES20.glUniformMatrix3fv(GLES20.glGetUniformLocation(program, "uYuvToRgb"), 1,
                    false, yuvToRgb, 0);
            GLES20.glUniform3fv(GLES20.glGetUniformLocation(program, "uYuvOffset"), 1,
                    yuvToRgb, 9);
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTexture"), 0);
        FloatBuffer quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
                .asFloatBuffer().put(new float[] {-1, -1, 1, -1, -1, 1, 1, 1});
        quad.position(0);
        int position = GLES20.glGetAttribLocation(program, "aPosition");
        GLES20.glEnableVertexAttribArray(position);
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 8, quad);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(position);
        assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError());
        float[][] values = new float[POINTS.length][];
        ByteBuffer pixel = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder());
        for (int i = 0; i < POINTS.length; i++) {
            int x = (int) (POINTS[i][0] * width);
            // The framebuffer counts rows from the bottom, the frame from its top.
            int y = height - 1 - (int) (POINTS[i][1] * height);
            pixel.position(0);
            GLES20.glReadPixels(x, y, 1, 1, GLES20.GL_RGBA, GLES20.GL_FLOAT, pixel);
            FloatBuffer floats = pixel.asFloatBuffer();
            values[i] = new float[] {floats.get(0), floats.get(1), floats.get(2)};
        }
        GLES20.glDeleteProgram(program);
        return values;
    }

    private static int link(String vertex, String fragment) {
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, compile(GLES20.GL_VERTEX_SHADER, vertex));
        GLES20.glAttachShader(program, compile(GLES20.GL_FRAGMENT_SHADER, fragment));
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        assertEquals(GLES20.glGetProgramInfoLog(program), 1, linked[0]);
        return program;
    }

    private static int compile(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        assertEquals(GLES20.glGetShaderInfoLog(shader), 1, compiled[0]);
        return shader;
    }
}
