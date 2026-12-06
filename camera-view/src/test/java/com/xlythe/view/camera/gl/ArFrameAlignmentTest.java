package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.SurfaceTexture;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.ArAnchor;
import com.xlythe.view.camera.ar.ArMath;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowRecordingEglExt;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

/**
 * Something anchored in the room is drawn exactly where the camera picture it is drawn over shows
 * that place, frame after frame, while the camera moves.
 *
 * <p>A scripted tracker stands in for ARCore: every frame it advances to has its own camera pose,
 * its own place for the anchor, and a texture holding that frame's picture, described the way
 * ARCore describes it - by where the texture's corners land in its camera image, with the image's
 * own intrinsics. The camera turns four degrees and moves five centimetres between frames, so a
 * pose, a view or an anchor read from any frame but the one whose picture is drawn lands well
 * away from where the picture shows its place. The renderer works out both, for points at the
 * foot and the top of something two metres tall, through the render thread's own outputs: the
 * preview held the way {@code ArCaptureSession} holds it, turned for the screen or not, and a
 * picture taken off the stream.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowFrameSurfaceTexture.class,
        ShadowRecordingGles20.class,
        ShadowRecordingEglExt.class})
public class ArFrameAlignmentTest {
    /** How far a point may land from where the picture shows it, as a fraction of the picture. */
    private static final float TOLERANCE = 1e-4f;

    /**
     * How far the same point lands, at the least, from where the picture of the frame before
     * shows it: far enough that a frame's worth of lag could never pass for rounding.
     */
    private static final float ONE_FRAME_APART = 0.02f;

    /** The time between frames, which is how a frame is told from its timestamp. */
    private static final long FRAME_NANOS = 33_000_000L;

    /** How many frames each case draws. */
    private static final int FRAMES = 12;

    /** The width of the camera image ARCore tracks with, which its intrinsics are for. */
    private static final int IMAGE_WIDTH = 640;

    /** The height of that image. */
    private static final int IMAGE_HEIGHT = 480;

    // The image's intrinsics, in its pixels: square-ish but not quite, and off the middle, so a
    // mirror or a swapped axis anywhere moves a point.

    /** The focal length across the image. */
    private static final float FOCAL_X = 500f;

    /** The focal length down the image. */
    private static final float FOCAL_Y = 505f;

    /** Where the optical axis meets the image, from its left. */
    private static final float PRINCIPAL_X = 331f;

    /** Where the optical axis meets the image, from its top. */
    private static final float PRINCIPAL_Y = 236f;

    /** A texture that is the whole image, held as the image is read out. */
    private static final float[] WHOLE_IMAGE = {0f, 0f, 1f, 0f, 0f, 1f};

    /** A wide texture that is the middle band of a 4:3 image. */
    private static final float[] MIDDLE_BAND = {0f, 0.125f, 1f, 0.125f, 0f, 0.875f};

    /** Points in the anchor's space: its foot, and two metres up it. */
    private static final float[][] POINTS = {{0f, 0f, 0f}, {0f, 2f, 0f}};

    /** Every thread a test started, so none outlives it. */
    private final List<FrameRenderThread> mThreads = new ArrayList<>();

    @Before
    public void setUp() {
        ShadowFrameSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
        ShadowRecordingEglExt.reset();
    }

    @After
    public void tearDown() {
        for (FrameRenderThread thread : mThreads) {
            thread.stop();
        }
    }

    /** A phone held upright, its sensor a quarter turn round, the preview turned to be shown. */
    @Test
    public void anAnchorStaysOnItsPlaceInAnUprightPreview() {
        assertAligned(drawPreview(90, 90, WHOLE_IMAGE));
    }

    /** A phone held on its side, so the preview is shown as the sensor reads out. */
    @Test
    public void anAnchorStaysOnItsPlaceInASidewaysPreview() {
        assertAligned(drawPreview(90, 0, WHOLE_IMAGE));
    }

    /** A sensor turned the other way, and a wide texture that is part of a 4:3 image. */
    @Test
    public void anAnchorStaysOnItsPlaceInAWideTextureFromTheOtherSensor() {
        assertAligned(drawPreview(270, 270, MIDDLE_BAND));
    }

    /** A picture taken off the stream, drawn upright for the file, puts the anchor there too. */
    @Test
    public void anAnchorStaysOnItsPlaceInAPicture() {
        ScriptedTracker tracker = new ScriptedTracker(90, WHOLE_IMAGE);
        AligningRenderer renderer = new AligningRenderer(tracker);
        FrameRenderThread thread = start(tracker, renderer, 90);
        Size size = new Size(IMAGE_HEIGHT, IMAGE_WIDTH);
        for (int i = 0; i < 3; i++) {
            nextFrame(thread);
        }
        assertTrue(thread.drawNextFrameInto(newSurface(), size, GlMath.ScaleType.FILL_CENTER,
                (surfaceTextureMatrix, into) -> System.arraycopy(
                        GlMath.uprightMatrix(surfaceTextureMatrix, 90, false), 0, into, 0,
                        into.length),
                () -> {}));
        nextFrame(thread);

        List<Sample> samples = renderer.samples();
        int last = samples.get(samples.size() - 1).frame;
        int drawnInLast = 0;
        for (Sample sample : samples) {
            if (sample.frame == last) {
                drawnInLast++;
            }
        }
        assertEquals("the last frame was drawn into the preview and into the picture",
                2 * POINTS.length, drawnInLast);
        assertAligned(samples);
    }

    /** Draws frames into the preview the way the AR session holds it, and returns what landed. */
    @NonNull
    private List<Sample> drawPreview(int sensorOrientation, int shownOrientation,
            @NonNull float[] corners) {
        ScriptedTracker tracker = new ScriptedTracker(sensorOrientation, corners);
        AligningRenderer renderer = new AligningRenderer(tracker);
        FrameRenderThread thread = start(tracker, renderer, shownOrientation);
        for (int i = 0; i < FRAMES; i++) {
            nextFrame(thread);
        }
        return renderer.samples();
    }

    /** A render thread drawing the tracker's frames into a preview held as AR holds it. */
    @NonNull
    private FrameRenderThread start(@NonNull ScriptedTracker tracker,
            @NonNull FrameRenderer renderer, int shownOrientation) {
        FrameRenderThread thread = new FrameRenderThread("ArFrameAlignmentTest");
        mThreads.add(thread);
        thread.setExternalCameraTexture(tracker);
        thread.setGeometrySource(tracker);
        thread.setFrameRenderer(renderer);
        assertTrue(thread.start());
        Size size = ScriptedTracker.TEXTURE_SIZE;
        thread.setInputBufferSize(size);
        thread.setShownOrientation(shownOrientation, false);
        thread.addOutput("preview", newSurface(), size, size, GlMath.ScaleType.FILL_CENTER,
                (surfaceTextureMatrix, into) ->
                        System.arraycopy(surfaceTextureMatrix, 0, into, 0, into.length));
        return thread;
    }

    private static void nextFrame(@NonNull FrameRenderThread thread) {
        thread.requestFrame();
        ShadowFrameSurfaceTexture.flush(thread.getHandler());
    }

    private static void assertAligned(@NonNull List<Sample> samples) {
        assertTrue("only " + samples.size() + " points were drawn",
                samples.size() >= 2 * 3);
        for (Sample sample : samples) {
            String where = "frame " + sample.frame + " (" + sample.width + "x" + sample.height
                    + ") drew a point at " + sample.drawn[0] + ", " + sample.drawn[1]
                    + " that its picture shows at " + sample.shown[0] + ", " + sample.shown[1];
            assertEquals(where, sample.shown[0], sample.drawn[0], TOLERANCE);
            assertEquals(where, sample.shown[1], sample.drawn[1], TOLERANCE);
            if (sample.shownTheFrameBefore != null) {
                assertTrue("the picture of the frame before puts the point only "
                                + distance(sample.drawn, sample.shownTheFrameBefore)
                                + " away, too little to tell the frames apart",
                        distance(sample.drawn, sample.shownTheFrameBefore) > ONE_FRAME_APART);
            }
        }
    }

    private static float distance(@NonNull float[] a, @NonNull float[] b) {
        return (float) Math.hypot(a[0] - b[0], a[1] - b[1]);
    }

    private static Surface newSurface() {
        return new Surface(new SurfaceTexture(0));
    }

    /**
     * Where the camera is for a frame, camera-to-world: 1.4 m up, walking along x and turning
     * left as it goes, looking down at the floor, and rolled a quarter turn as a phone held
     * upright holds its sensor.
     */
    @NonNull
    static float[] cameraPose(int frame) {
        float[] pose = GlMath.multiply(rotationY(4f * frame),
                GlMath.multiply(rotationX(-25f), rotationZ(90f)));
        pose[12] = 0.05f * frame;
        pose[13] = 1.4f;
        pose[14] = 0f;
        return pose;
    }

    /**
     * Where ARCore places the anchor for a frame: on the floor 2.5 m ahead, refined by a
     * millimetre a frame as ARCore learns more, and turned a little about the vertical.
     */
    @NonNull
    static float[] anchorPose(int frame) {
        float[] pose = rotationY(10f + 0.1f * frame);
        pose[12] = 0.3f + 0.001f * frame;
        pose[13] = 0f;
        pose[14] = -2.5f;
        return pose;
    }

    @NonNull
    private static float[] rotationX(float degrees) {
        double r = Math.toRadians(degrees);
        float[] m = GlMath.identity();
        m[5] = (float) Math.cos(r);
        m[6] = (float) Math.sin(r);
        m[9] = (float) -Math.sin(r);
        m[10] = (float) Math.cos(r);
        return m;
    }

    @NonNull
    private static float[] rotationY(float degrees) {
        double r = Math.toRadians(degrees);
        float[] m = GlMath.identity();
        m[0] = (float) Math.cos(r);
        m[2] = (float) -Math.sin(r);
        m[8] = (float) Math.sin(r);
        m[10] = (float) Math.cos(r);
        return m;
    }

    @NonNull
    private static float[] rotationZ(float degrees) {
        double r = Math.toRadians(degrees);
        float[] m = GlMath.identity();
        m[0] = (float) Math.cos(r);
        m[1] = (float) Math.sin(r);
        m[4] = (float) -Math.sin(r);
        m[5] = (float) Math.cos(r);
        return m;
    }

    /** A 4x4 column-major matrix applied to a point. */
    @NonNull
    static float[] transform(@NonNull float[] m, float x, float y, float z) {
        return new float[] {
                m[0] * x + m[4] * y + m[8] * z + m[12],
                m[1] * x + m[5] * y + m[9] * z + m[13],
                m[2] * x + m[6] * y + m[10] * z + m[14],
                m[3] * x + m[7] * y + m[11] * z + m[15]};
    }

    /**
     * Follows a scripted camera through the room as ARCore would, handing the render thread each
     * frame's texture, pose and anchor together on {@link #advance}, the way
     * {@code ArCoreSession} does.
     */
    private static final class ScriptedTracker implements FrameRenderThread.ExternalCameraTexture,
            FrameRenderThread.GeometrySource {
        /** The size of the texture the frames are copied into. */
        static final Size TEXTURE_SIZE = new Size(IMAGE_WIDTH, IMAGE_HEIGHT);

        /** The texture's name. */
        private static final int TEXTURE_NAME = 9;

        /** Where the texture's corners land in the image, as ARCore reports them. */
        final float[] mCorners;

        /** The matrix the texture is sampled with, built as {@code ArCoreSession} builds it. */
        private final float[] mTextureMatrix;

        /** The buffer's intrinsics, built as {@code ArCoreSession} builds them. */
        private final float[] mIntrinsics;

        /** The anchor ARCore keeps placing, which the renderer reads. */
        final ArAnchor mAnchor = new ArAnchor();

        /** The frame the texture holds, or -1 before the first. Render thread only. */
        private int mFrame = -1;

        /** The frame's view. Render thread only. */
        private float[] mView = GlMath.identity();

        ScriptedTracker(int sensorOrientation, @NonNull float[] corners) {
            mCorners = corners;
            mTextureMatrix = GlMath.multiply(ArMath.bufferToTexture(corners),
                    GlMath.cameraRequest(sensorOrientation, false));
            mIntrinsics = ArMath.bufferIntrinsics(FOCAL_X, FOCAL_Y, PRINCIPAL_X, PRINCIPAL_Y,
                    IMAGE_WIDTH, IMAGE_HEIGHT, ArMath.textureBounds(corners));
        }

        @Override
        public int onCreateCameraTexture() {
            return TEXTURE_NAME;
        }

        @Override
        public boolean advance() {
            mFrame++;
            mView = ArMath.invertRigid(cameraPose(mFrame));
            mAnchor.onPose(anchorPose(mFrame));
            return true;
        }

        @Override
        public void getTransformMatrix(@NonNull float[] into) {
            System.arraycopy(mTextureMatrix, 0, into, 0, GlMath.MATRIX_SIZE);
        }

        @Override
        public long getTimestampNanos() {
            return (mFrame + 1) * FRAME_NANOS;
        }

        @Override
        public void onReleaseCameraTexture(int textureName) {}

        @Override
        public void onFrameGeometry(@NonNull FrameGeometry geometry, @Nullable Size bufferSize) {
            geometry.setNormalizedIntrinsics(mIntrinsics);
            geometry.setViewMatrix(mView);
        }

        /**
         * Where a frame's picture shows a place in the room, in the drawn picture's coordinates
         * from 0 to 1, given the matrix the picture samples the texture with: through the
         * frame's camera into its image, from the image to the texture by the corners, and from
         * the texture back to the picture.
         */
        @NonNull
        float[] shownAt(int frame, @NonNull float[] world, @NonNull float[] pictureToTexture) {
            float[] eye = transform(ArMath.invertRigid(cameraPose(frame)),
                    world[0], world[1], world[2]);
            float u = (PRINCIPAL_X + FOCAL_X * eye[0] / -eye[2]) / IMAGE_WIDTH;
            float v = (PRINCIPAL_Y - FOCAL_Y * eye[1] / -eye[2]) / IMAGE_HEIGHT;
            // Image = c0 + s (c1 - c0) + t (c2 - c0), solved for the texture's s and t.
            float ax = mCorners[2] - mCorners[0];
            float ay = mCorners[3] - mCorners[1];
            float bx = mCorners[4] - mCorners[0];
            float by = mCorners[5] - mCorners[1];
            float dx = u - mCorners[0];
            float dy = v - mCorners[1];
            float det = ax * by - bx * ay;
            float s = (dx * by - bx * dy) / det;
            float t = (ax * dy - dx * ay) / det;
            float[] picture = transform(GlMath.invertAffine(pictureToTexture), s, t, 0f);
            return new float[] {picture[0], picture[1]};
        }
    }

    /** One point drawn in one frame: where it landed, and where the picture shows it. */
    private static final class Sample {
        /** The frame whose picture was drawn. */
        final int frame;
        /** The picture's width. */
        final int width;
        /** The picture's height. */
        final int height;
        /** Where the frame's matrices put the point, from 0 to 1 across the picture. */
        final float[] drawn;
        /** Where the frame's picture shows it. */
        final float[] shown;
        /** Where the picture of the frame before would show it, or null for the first frame. */
        @Nullable final float[] shownTheFrameBefore;

        Sample(int frame, int width, int height, @NonNull float[] drawn, @NonNull float[] shown,
                @Nullable float[] shownTheFrameBefore) {
            this.frame = frame;
            this.width = width;
            this.height = height;
            this.drawn = drawn;
            this.shown = shown;
            this.shownTheFrameBefore = shownTheFrameBefore;
        }
    }

    /**
     * Draws as an app would - the frame's projection, the frame's view and the anchor's model
     * matrix, all read while the frame is drawn - and records where each point landed beside where
     * the picture shows it.
     */
    private static final class AligningRenderer implements FrameRenderer {
        /** The tracker whose frames are drawn, which knows where each picture shows a place. */
        private final ScriptedTracker mTracker;

        /** Every point drawn, guarded by itself. */
        private final List<Sample> mSamples = new ArrayList<>();

        AligningRenderer(@NonNull ScriptedTracker tracker) {
            mTracker = tracker;
        }

        @Override
        public void onRendererStarted() {}

        @Override
        public void onRendererStopped() {}

        @Override
        public boolean onDrawFrame(@NonNull GlFrame frame) {
            float[] projection = new float[16];
            float[] view = new float[16];
            float[] model = new float[16];
            assertTrue(frame.getProjectionMatrix(projection, 0.05f, 100f));
            assertTrue(frame.getViewMatrix(view));
            assertTrue(mTracker.mAnchor.getModelMatrix(model));
            assertFalse("a frame has a timestamp", frame.getTimestampNanos() == 0);
            int index = (int) (frame.getTimestampNanos() / FRAME_NANOS) - 1;
            float[] viewProjection = GlMath.multiply(projection, view);
            float[] textureMatrix = frame.getTextureMatrix().clone();
            for (float[] point : POINTS) {
                float[] world = transform(model, point[0], point[1], point[2]);
                float[] clip = transform(viewProjection, world[0], world[1], world[2]);
                float[] drawn = {
                        clip[0] / clip[3] * 0.5f + 0.5f, clip[1] / clip[3] * 0.5f + 0.5f};
                float[] shown = mTracker.shownAt(index, world, textureMatrix);
                float[] before = index == 0 ? null : mTracker.shownAt(index - 1,
                        transform(anchorPose(index - 1), point[0], point[1], point[2]),
                        textureMatrix);
                synchronized (mSamples) {
                    mSamples.add(new Sample(index, frame.getWidth(), frame.getHeight(), drawn,
                            shown, before));
                }
            }
            return true;
        }

        @NonNull
        List<Sample> samples() {
            synchronized (mSamples) {
                return new ArrayList<>(mSamples);
            }
        }
    }
}
