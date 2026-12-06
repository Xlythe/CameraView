package com.xlythe.sample.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;
import java.util.List;

/**
 * The pillar drawn by a real GPU, as the AR screen draws it, and measured: its size in the room,
 * how its light falls off, that it adds to the picture rather than covering it, that it shimmers
 * without moving, and that depth hides it.
 *
 * <p>The camera stands 1.4 m up looking a little down at a pillar 3.5 m ahead, through a lens
 * like a phone's. Each picture is kept in the app's files, under {@code pillar-render}, where the
 * light can be looked at as well as measured.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class PillarRenderTest {
    /** The tag every measurement is logged under. */
    private static final String TAG = "PillarRenderTest";

    /** The picture's width: half a phone screen's. */
    private static final int WIDTH = 540;

    /** The picture's height: half a phone screen's. */
    private static final int HEIGHT = 1200;

    /** The lens's vertical angle of view, in degrees, about a phone's main camera's. */
    private static final float FIELD_OF_VIEW = 64f;

    /** Where the pillar stands: metres ahead of the camera, on the floor. */
    private static final float DISTANCE = 3.5f;

    /** How high the camera is held, in metres. */
    private static final float EYE_HEIGHT = 1.4f;

    /** How far it looks down, in degrees. */
    private static final float PITCH = 12f;

    /** A grey to draw over, for seeing the light add to a picture. */
    private static final float GREY = 0.3f;

    /** One step of an 8-bit channel, which is as close as two pictures can agree. */
    private static final int CHANNEL_STEP = 2;

    /** The display the pictures are drawn on. */
    private EGLDisplay mDisplay;

    /** The context they are drawn in. */
    private EGLContext mContext;

    /** The offscreen surface they are drawn into. */
    private EGLSurface mSurface;

    /** What draws the pillar. */
    private PillarRenderer mRenderer;

    /** The camera's projection. */
    private final float[] mProjection = new float[16];

    /** The camera's view of the room. */
    private final float[] mView = new float[16];

    /** Where the pillar stands, as an anchor's model matrix. */
    private final float[] mModel = new float[16];

    @Before
    public void setUp() {
        mDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        assertTrue(EGL14.eglInitialize(mDisplay, version, 0, version, 1));
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        assertTrue(EGL14.eglChooseConfig(mDisplay, new int[] {
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE}, 0, configs, 0, 1, count, 0));
        assertEquals(1, count[0]);
        mContext = EGL14.eglCreateContext(mDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        mSurface = EGL14.eglCreatePbufferSurface(mDisplay, configs[0],
                new int[] {EGL14.EGL_WIDTH, WIDTH, EGL14.EGL_HEIGHT, HEIGHT, EGL14.EGL_NONE}, 0);
        assertTrue(EGL14.eglMakeCurrent(mDisplay, mSurface, mSurface, mContext));
        GLES20.glViewport(0, 0, WIDTH, HEIGHT);

        mRenderer = new PillarRenderer();
        mRenderer.setColor(0xFF388E3C);
        mRenderer.onRendererStarted();

        Matrix.perspectiveM(mProjection, 0, FIELD_OF_VIEW, (float) WIDTH / HEIGHT,
                PillarRenderer.NEAR_METERS, PillarRenderer.FAR_METERS);
        float[] pose = new float[16];
        Matrix.setIdentityM(pose, 0);
        Matrix.translateM(pose, 0, 0f, EYE_HEIGHT, 0f);
        Matrix.rotateM(pose, 0, -PITCH, 1f, 0f, 0f);
        Matrix.invertM(mView, 0, pose, 0);
        Matrix.setIdentityM(mModel, 0);
        Matrix.translateM(mModel, 0, 0f, 0f, -DISTANCE);
    }

    @After
    public void tearDown() {
        mRenderer.onRendererStopped();
        EGL14.eglMakeCurrent(mDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(mDisplay, mSurface);
        EGL14.eglDestroyContext(mDisplay, mContext);
        EGL14.eglTerminate(mDisplay);
    }

    /**
     * Thirty centimetres across and 2.4 m tall in the room: a white-hot core, a coloured beam
     * round it, and a glow that falls away to nothing within the quad, over a pool of light on
     * the floor.
     */
    @Test
    public void thePillarIsABeamOfLightTheSizeOfTheRoom() throws Exception {
        Picture picture = draw(0f, 0f, 0);
        keep(picture, "pillar-black");

        // Mid-way up the lower third, where the beam is at its steadiest.
        float rise = 0.6f;
        int[] middle = project(0f, rise, -DISTANCE);
        float metre = project(1f, rise, -DISTANCE)[0] - middle[0];
        Log.i(TAG, "a metre at the pillar is " + metre + "px; the middle is " + middle[0] + ","
                + middle[1]);

        int[] core = picture.rgb(middle[0], middle[1]);
        assertTrue("the core is white-hot: " + rgb(core),
                core[0] > 230 && core[1] > 240 && core[2] > 230);

        // Out from the middle, in beam radii: the beam, its edge, the glow, and past the glow.
        float radius = PillarRenderer.RADIUS_METERS * metre;
        int[] inBeam = picture.rgb(Math.round(middle[0] + 0.5f * radius), middle[1]);
        int[] edge = picture.rgb(Math.round(middle[0] + 1.2f * radius), middle[1]);
        int[] glow = picture.rgb(Math.round(middle[0] + 1.8f * radius), middle[1]);
        int[] past = picture.rgb(Math.round(middle[0]
                + (PillarRenderer.GLOW_RADII + 0.3f) * radius), middle[1]);
        Log.i(TAG, "across: core " + rgb(core) + ", half a radius " + rgb(inBeam) + ", 1.2 radii "
                + rgb(edge) + ", 1.8 radii " + rgb(glow) + ", past the glow " + rgb(past));
        assertTrue("the beam is the accent, green above red and blue: " + rgb(inBeam),
                inBeam[1] > 100 && inBeam[1] > inBeam[0] + 40 && inBeam[1] > inBeam[2] + 40);
        assertTrue("brighter in the beam than at its edge",
                sum(inBeam) > 2 * sum(edge));
        assertTrue("the glow reaches past the edge: " + rgb(glow), glow[1] > 4);
        assertTrue("and fades as it goes", sum(edge) > sum(glow));
        assertEquals("nothing is drawn past the glow: " + rgb(past), 0, sum(past));

        // The beam is 30 cm across: its bright body, at a third of the core's light or more.
        int left = middle[0];
        while (left > 0 && picture.rgb(left - 1, middle[1])[1] * 3 > core[1]) {
            left--;
        }
        int right = middle[0];
        while (right < WIDTH - 1 && picture.rgb(right + 1, middle[1])[1] * 3 > core[1]) {
            right++;
        }
        float across = (right - left + 1) / metre;
        Log.i(TAG, "the beam's body is " + across * 100f + "cm across");
        assertTrue("the beam's body is " + across * 100f + "cm across, not about 30",
                across > 0.2f && across < 0.36f);

        // Up the beam: lit nearly to 2.4 m, and nothing above.
        int[] high = project(0f, 0.92f * PillarRenderer.HEIGHT_METERS, -DISTANCE);
        int[] above = project(0f, PillarRenderer.HEIGHT_METERS + 0.1f, -DISTANCE);
        Log.i(TAG, "at 2.2m " + rgb(picture.rgb(high[0], high[1])) + ", above the top "
                + rgb(picture.rgb(above[0], above[1])) + "; the pillar is "
                + (project(0f, 0f, -DISTANCE)[1] - above[1]) + "px tall");
        assertTrue("the beam still glows at 2.2m", picture.rgb(high[0], high[1])[1] > 8);
        assertEquals("nothing above the top", 0, sum(picture.rgb(above[0], above[1])));

        // The pool round the foot, out to half a metre.
        int[] foot = project(0f, 0f, -DISTANCE);
        int[] pool = project(0.3f, 0f, -DISTANCE + 0.1f);
        int[] floor = project(0.7f, 0f, -DISTANCE);
        Log.i(TAG, "the foot " + rgb(picture.rgb(foot[0], foot[1])) + ", the pool at 30cm "
                + rgb(picture.rgb(pool[0], pool[1])) + ", the floor at 70cm "
                + rgb(picture.rgb(floor[0], floor[1])));
        assertTrue("the foot is bright", picture.rgb(foot[0], foot[1])[1] > 200);
        assertTrue("the pool lights the floor round it", picture.rgb(pool[0], pool[1])[1] > 12);
        assertEquals("but not beyond half a metre", 0, sum(picture.rgb(floor[0], floor[1])));
    }

    /** Light added to a picture never darkens it, and adds the same wherever it is drawn. */
    @Test
    public void theLightAddsToThePicture() throws Exception {
        Picture alone = draw(0f, 0f, 0);
        Picture over = draw(GREY, 0f, 0);
        keep(over, "pillar-grey");
        int grey = Math.round(GREY * 255);
        for (int y = 0; y < HEIGHT; y += 7) {
            for (int x = 0; x < WIDTH; x += 5) {
                int[] a = alone.rgb(x, y);
                int[] b = over.rgb(x, y);
                for (int c = 0; c < 3; c++) {
                    int expected = Math.min(255, grey + a[c]);
                    assertTrue("at " + x + "," + y + " the light over grey is " + rgb(b)
                            + " where it alone is " + rgb(a),
                            Math.abs(b[c] - expected) <= CHANNEL_STEP);
                }
            }
        }
    }

    /**
     * The light shimmers, but the pillar stays where it is: two moments apart differ in
     * brightness, and not by a pixel in where the beam stands.
     */
    @Test
    public void theLightShimmersWithoutMoving() throws Exception {
        Picture first = draw(0f, 0f, 0);
        Picture later = draw(0f, 2.4f, 0);
        keep(later, "pillar-later");
        int changed = 0;
        int lit = 0;
        for (int y = 0; y < HEIGHT; y += 3) {
            for (int x = 0; x < WIDTH; x += 3) {
                int a = sum(first.rgb(x, y));
                int b = sum(later.rgb(x, y));
                if (a > 0 || b > 0) {
                    lit++;
                }
                if (Math.abs(a - b) > 3 * CHANNEL_STEP) {
                    changed++;
                }
            }
        }
        Log.i(TAG, changed + " of " + lit + " lit samples changed");
        assertTrue("the light is alive: only " + changed + " of " + lit + " changed",
                changed > lit / 10);
        for (float rise : new float[] {0.3f, 0.8f, 1.5f}) {
            int row = project(0f, rise, -DISTANCE)[1];
            float a = first.centreOfLight(row);
            float b = later.centreOfLight(row);
            assertEquals("the beam at " + rise + "m moved from " + a + " to " + b, a, b, 0.5f);
        }
    }

    /**
     * The scene hides the pillar where it is nearer than the pillar, and leaves it where it is
     * further: here the left half of the picture is two metres away, in front of it, and the
     * right half five, behind it.
     */
    @Test
    public void depthHidesThePillarBehindTheScene() throws Exception {
        Picture open = draw(0f, 0f, 0);
        int depth = depthTexture(2000, 5000);
        Picture hidden = draw(0f, 0f, depth);
        keep(hidden, "pillar-depth");
        GLES20.glDeleteTextures(1, new int[] {depth}, 0);
        int[] middle = project(0f, 0.6f, -DISTANCE);
        for (int y = 0; y < HEIGHT; y += 4) {
            for (int x = 0; x < WIDTH; x += 2) {
                int seen = sum(hidden.rgb(x, y));
                if (x < middle[0] - 2) {
                    assertEquals("behind the nearer half, at " + x + "," + y, 0, seen);
                } else if (x > middle[0] + 2) {
                    assertTrue("in front of the further half, at " + x + "," + y,
                            Math.abs(seen - sum(open.rgb(x, y))) <= 3 * CHANNEL_STEP);
                }
            }
        }
    }

    /**
     * Draws the pillar over a plain background.
     *
     * @param background the grey to draw over, from 0 to 1
     * @param seconds how far through its loop the light is
     * @param depthTexture the scene's depth, or 0 for none
     */
    @NonNull
    private Picture draw(float background, float seconds, int depthTexture) {
        GLES20.glClearColor(background, background, background, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        float[] identity = new float[16];
        Matrix.setIdentityM(identity, 0);
        List<float[]> models = Collections.singletonList(mModel);
        mRenderer.draw(mProjection, mView, identity, depthTexture, seconds, models);
        ByteBuffer pixels = ByteBuffer.allocateDirect(WIDTH * HEIGHT * 4)
                .order(ByteOrder.nativeOrder());
        GLES20.glReadPixels(0, 0, WIDTH, HEIGHT, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE,
                pixels);
        assertEquals("GL failed drawing the pillar", GLES20.GL_NO_ERROR, GLES20.glGetError());
        return new Picture(pixels);
    }

    /**
     * A depth texture as AR hands one over - millimetres over two bytes, low in luminance and
     * high in alpha - that is one distance on the left half and another on the right.
     */
    private static int depthTexture(int leftMillimetres, int rightMillimetres) {
        int width = 2;
        ByteBuffer texels = ByteBuffer.allocateDirect(width * 2).order(ByteOrder.nativeOrder());
        for (int millimetres : new int[] {leftMillimetres, rightMillimetres}) {
            texels.put((byte) (millimetres & 0xff)).put((byte) ((millimetres >> 8) & 0xff));
        }
        texels.position(0);
        int[] name = new int[1];
        GLES20.glGenTextures(1, name, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, name[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 2);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA, width, 1, 0,
                GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, texels);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        return name[0];
    }

    /** Where a point in the room lands in the picture, in pixels from its top left. */
    @NonNull
    private int[] project(float x, float y, float z) {
        float[] viewProjection = new float[16];
        Matrix.multiplyMM(viewProjection, 0, mProjection, 0, mView, 0);
        float[] clip = new float[4];
        Matrix.multiplyMV(clip, 0, viewProjection, 0, new float[] {x, y, z, 1f}, 0);
        float ndcX = clip[0] / clip[3];
        float ndcY = clip[1] / clip[3];
        return new int[] {
                Math.round((ndcX * 0.5f + 0.5f) * WIDTH),
                Math.round((0.5f - ndcY * 0.5f) * HEIGHT)};
    }

    /** Keeps a picture in the app's files, for looking at. */
    private static void keep(@NonNull Picture picture, @NonNull String name) throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File folder = new File(context.getFilesDir(), "pillar-render");
        if (!folder.isDirectory() && !folder.mkdirs()) {
            Log.w(TAG, "Could not make " + folder);
            return;
        }
        File file = new File(folder, name + ".png");
        try (OutputStream out = new FileOutputStream(file)) {
            picture.toBitmap().compress(Bitmap.CompressFormat.PNG, 100, out);
        }
        Log.i(TAG, "kept " + file);
    }

    private static int sum(@NonNull int[] rgb) {
        return rgb[0] + rgb[1] + rgb[2];
    }

    @NonNull
    private static String rgb(@NonNull int[] rgb) {
        return rgb[0] + "," + rgb[1] + "," + rgb[2];
    }

    /** What was drawn, read back. */
    private static final class Picture {
        /** RGBA, bottom row first, as GL reads it back. */
        private final ByteBuffer mPixels;

        Picture(@NonNull ByteBuffer pixels) {
            mPixels = pixels;
        }

        /** The red, green and blue at a pixel, counted from the top left. */
        @NonNull
        int[] rgb(int x, int y) {
            assertTrue("measured outside the picture, at " + x + "," + y,
                    x >= 0 && x < WIDTH && y >= 0 && y < HEIGHT);
            int index = ((HEIGHT - 1 - y) * WIDTH + x) * 4;
            return new int[] {
                    mPixels.get(index) & 0xff,
                    mPixels.get(index + 1) & 0xff,
                    mPixels.get(index + 2) & 0xff};
        }

        /** Where the light along a row is centred, weighted by how bright it is. */
        float centreOfLight(int y) {
            double weighted = 0;
            double total = 0;
            for (int x = 0; x < WIDTH; x++) {
                int light = sum(rgb(x, y));
                weighted += (double) light * x;
                total += light;
            }
            return total == 0 ? Float.NaN : (float) (weighted / total);
        }

        @NonNull
        Bitmap toBitmap() {
            int[] argb = new int[WIDTH * HEIGHT];
            for (int y = 0; y < HEIGHT; y++) {
                for (int x = 0; x < WIDTH; x++) {
                    int[] c = rgb(x, y);
                    argb[y * WIDTH + x] = 0xff000000 | (c[0] << 16) | (c[1] << 8) | c[2];
                }
            }
            return Bitmap.createBitmap(argb, WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        }
    }
}
