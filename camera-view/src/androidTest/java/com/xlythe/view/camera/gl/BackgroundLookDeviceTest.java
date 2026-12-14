package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Where a background look puts the edge between the subject and the background, on a real GPU,
 * for a library mask of another shape from the frame: the same place as the plain background,
 * the mask cropped about its centre to the frame's shape. And an HLG frame, which comes as a 2D
 * texture, drawn through the look as well, with its subject kept as it is.
 *
 * <p>The mask is 4 by 3 over a square frame, subject in its left column only. Cropped, the frame
 * shows the mask's middle three quarters across, so the edge falls a sixth of the way across the
 * frame; stretched, as the look drew it before, a quarter of the way.</p>
 */
@RunWith(AndroidJUnit4.class)
public class BackgroundLookDeviceTest {
    private static final String TAG = "BackgroundLookDevice";
    /** The frame's width and height, in pixels. */
    private static final int SIZE = 96;
    /** When the frame and the mask were taken, so the mask is the one drawn. */
    private static final long TIMESTAMP_NANOS = 1_000L;
    /** Where a cropped mask's edge falls across the frame, in pixels. */
    private static final float CROPPED_EDGE = SIZE * (0.25f - 0.125f) / 0.75f;
    /** Where a stretched one's would. */
    private static final float STRETCHED_EDGE = SIZE * 0.25f;
    /** How far the edges found may be from each other and from where they belong, in pixels. */
    private static final float EDGE_TOLERANCE = 1.5f;

    private EGLDisplay mDisplay;
    private EGLContext mContext;
    private EGLSurface mSurface;
    private BackgroundReplacer mReplacer;

    @Before
    public void makeAContext() {
        mDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        assertTrue(EGL14.eglInitialize(mDisplay, version, 0, version, 1));
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        assertTrue(EGL14.eglChooseConfig(mDisplay, new int[] {
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE}, 0, configs, 0, 1,
                count, 0));
        mContext = EGL14.eglCreateContext(mDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        mSurface = EGL14.eglCreatePbufferSurface(mDisplay, configs[0],
                new int[] {EGL14.EGL_WIDTH, SIZE, EGL14.EGL_HEIGHT, SIZE, EGL14.EGL_NONE}, 0);
        assertTrue(EGL14.eglMakeCurrent(mDisplay, mSurface, mSurface, mContext));
        Log.i(TAG, "GPU: " + GLES20.glGetString(GLES20.GL_RENDERER));

        mReplacer = new BackgroundReplacer();
        mReplacer.onRendererStarted();
        mReplacer.setBackgroundColor(Color.BLACK);
        mReplacer.setMask(subjectInTheLeftColumn());
    }

    @After
    public void releaseTheContext() {
        mReplacer.onRendererStopped();
        EGL14.eglMakeCurrent(mDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(mDisplay, mSurface);
        EGL14.eglDestroyContext(mDisplay, mContext);
    }

    /** The camera's frame, through the look, has its edge where the plain background's is. */
    @Test
    public void aLookCropsALibraryMaskAsThePlainBackgroundDoes() throws Exception {
        HandlerThread frames = new HandlerThread("frames");
        frames.start();
        int name = texture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES);
        SurfaceTexture texture = new SurfaceTexture(name);
        Surface surface = new Surface(texture);
        try {
            texture.setDefaultBufferSize(SIZE, SIZE);
            Semaphore available = new Semaphore(0);
            texture.setOnFrameAvailableListener(t -> available.release(),
                    new Handler(frames.getLooper()));
            Canvas canvas = surface.lockCanvas(null);
            canvas.drawColor(Color.RED);
            surface.unlockCanvasAndPost(canvas);
            assertTrue("the frame never arrived", available.tryAcquire(5, TimeUnit.SECONDS));
            texture.updateTexImage();
            float[] matrix = new float[16];
            texture.getTransformMatrix(matrix);
            GlFrame frame = new GlFrame(new OesTextureProgram());
            frame.set(name, matrix, GlMath.identity(), null, SIZE, SIZE, TIMESTAMP_NANOS,
                    new int[] {0, 0, SIZE, SIZE});

            int[] plain = draw(frame);
            mReplacer.setBackgroundLook(
                    new Look.Builder().setColorMatrix(ColorMatrix.grayscale()).build());
            int[] looked = draw(frame);

            Log.i(TAG, "plain row " + Arrays.toString(plain));
            Log.i(TAG, "look row " + Arrays.toString(looked));
            assertEdges(plain, looked);
            int background = looked[SIZE - 1];
            assertEquals("the background is grey", Color.red(background), Color.green(background),
                    2);
            // The camera's own red, as the plain background shows it: a frame drawn through a
            // surface comes back a little off full red on some GPUs.
            assertEquals("the subject is the camera's", Color.red(plain[0]), Color.red(looked[0]),
                    2);

            // The middle row is the subject only at the left. If GL pads these three-byte
            // rows, the middle row begins with a background pixel instead.
            ByteBuffer confidence = ByteBuffer.allocateDirect(9 * Float.BYTES)
                    .order(ByteOrder.nativeOrder());
            for (int i = 0; i < 9; i++) {
                confidence.putFloat(i % 3 == 0 ? 1f : 0f);
            }
            confidence.position(0);
            mReplacer.setBackgroundLook(null);
            mReplacer.setMask(new SegmentationMask(confidence, 3, 3, false, TIMESTAMP_NANOS));
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 8);
            int[] odd = draw(frame);
            // The earlier 4:3 mask is cropped and interpolated at the first pixel.
            // Check the two ends of this square mask directly against their own colors.
            assertTrue("left column is the red subject", Color.red(odd[0]) > 240);
            assertEquals("right column is the black background", 0, Color.red(odd[SIZE - 1]), 2);
            int[] alignment = new int[1];
            GLES20.glGetIntegerv(GLES20.GL_UNPACK_ALIGNMENT, alignment, 0);
            assertEquals("preserve the caller's unpack alignment", 8, alignment[0]);
        } finally {
            surface.release();
            texture.release();
            frames.quitSafely();
            GLES20.glDeleteTextures(1, new int[] {name}, 0);
        }
    }

    /**
     * An HLG frame, a 2D texture of HLG values, is drawn through the look too, with its edge in
     * the same place and its subject untouched.
     */
    @Test
    public void anHlgFrameIsDrawnThroughTheLook() {
        int name = texture(GLES20.GL_TEXTURE_2D);
        try {
            ByteBuffer pixels = ByteBuffer.allocateDirect(SIZE * SIZE * 4)
                    .order(ByteOrder.nativeOrder());
            for (int i = 0; i < SIZE * SIZE; i++) {
                pixels.put((byte) 191).put((byte) 51).put((byte) 51).put((byte) 255);
            }
            pixels.position(0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, name);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, SIZE, SIZE, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
            float[] identity = new float[16];
            Matrix.setIdentityM(identity, 0);
            GlFrame frame = new GlFrame(new OesTextureProgram());
            frame.setHlg(name, identity, GlMath.identity(), null, SIZE, SIZE, TIMESTAMP_NANOS,
                    new int[] {0, 0, SIZE, SIZE});

            int[] plain = draw(frame);
            mReplacer.setBackgroundLook(
                    new Look.Builder().setColorMatrix(ColorMatrix.grayscale()).build());
            int[] looked = draw(frame);

            Log.i(TAG, "HLG plain row " + Arrays.toString(plain));
            Log.i(TAG, "HLG look row " + Arrays.toString(looked));
            assertEdges(plain, looked);
            int background = looked[SIZE - 1];
            assertNotEquals("the background is drawn through the look", plain[SIZE - 1],
                    background);
            assertEquals("the background is grey", Color.red(background), Color.green(background),
                    2);
            assertEquals("the subject keeps its HLG", 191, Color.red(looked[0]), 2);
            assertEquals(51, Color.green(looked[0]), 2);
        } finally {
            GLES20.glDeleteTextures(1, new int[] {name}, 0);
        }
    }

    /** Both edges fall where a cropped mask's does, and not where a stretched one's would. */
    private static void assertEdges(@NonNull int[] plain, @NonNull int[] looked) {
        float plainEdge = edge(plain);
        float lookEdge = edge(looked);
        Log.i(TAG, "edges: plain " + plainEdge + ", look " + lookEdge + "; cropped "
                + CROPPED_EDGE + ", stretched " + STRETCHED_EDGE);
        assertEquals("the plain background's edge", CROPPED_EDGE, plainEdge, EDGE_TOLERANCE);
        assertEquals("the look's edge is the plain background's", plainEdge, lookEdge,
                EDGE_TOLERANCE);
    }

    /**
     * Where along a row the red falls halfway from the subject's, at the left, to the
     * background's, at the right, in pixels from the left edge.
     */
    private static float edge(@NonNull int[] row) {
        float subject = Color.red(row[0]);
        float background = Color.red(row[row.length - 1]);
        float half = (subject + background) / 2;
        for (int x = 1; x < row.length; x++) {
            float before = Color.red(row[x - 1]);
            float after = Color.red(row[x]);
            if ((before - half) * (after - half) <= 0 && before != after) {
                // Pixel centres are half a pixel in.
                return x - 0.5f + (before - half) / (before - after);
            }
        }
        return -1;
    }

    /** Draws the frame and reads back the middle row, as colour ints. */
    @NonNull
    private int[] draw(@NonNull GlFrame frame) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glClearColor(0f, 0f, 1f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        assertTrue("the replacer drew nothing", mReplacer.onDrawFrame(frame));
        ByteBuffer read = ByteBuffer.allocateDirect(SIZE * 4).order(ByteOrder.nativeOrder());
        GLES20.glReadPixels(0, SIZE / 2, SIZE, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, read);
        assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError());
        int[] row = new int[SIZE];
        for (int x = 0; x < SIZE; x++) {
            row[x] = Color.argb(read.get(x * 4 + 3) & 0xFF, read.get(x * 4) & 0xFF,
                    read.get(x * 4 + 1) & 0xFF, read.get(x * 4 + 2) & 0xFF);
        }
        return row;
    }

    /** A library mask, 4 by 3, with the subject in its left column. */
    @NonNull
    private static SegmentationMask subjectInTheLeftColumn() {
        float[] confidences = {
                1f, 0f, 0f, 0f,
                1f, 0f, 0f, 0f,
                1f, 0f, 0f, 0f,
        };
        ByteBuffer buffer = ByteBuffer.allocateDirect(confidences.length * Float.BYTES)
                .order(ByteOrder.nativeOrder());
        for (float confidence : confidences) {
            buffer.putFloat(confidence);
        }
        buffer.position(0);
        return new SegmentationMask(buffer, 4, 3, false, TIMESTAMP_NANOS);
    }

    /** A texture of the target, filtered linearly and clamped. */
    private static int texture(int target) {
        int[] names = new int[1];
        GLES20.glGenTextures(1, names, 0);
        GLES20.glBindTexture(target, names[0]);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindTexture(target, 0);
        return names[0];
    }
}
