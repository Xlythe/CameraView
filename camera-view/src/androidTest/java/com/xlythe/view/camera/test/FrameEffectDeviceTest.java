package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.os.Debug;
import android.opengl.GLES20;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.gl.BackgroundReplacer;
import com.xlythe.view.camera.gl.ColorFilter;
import com.xlythe.view.camera.gl.ColorMatrix;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.gl.SegmentationMask;
import com.xlythe.view.camera.gl.GlFrame;
import com.xlythe.view.camera.gl.Look;
import com.xlythe.view.camera.gl.LookFilter;
import com.xlythe.view.camera.gl.ToneCurve;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Whether a frame renderer reaches the files the camera writes.
 *
 * <p>Everything else about the GL pipeline can be reasoned about or shadowed; this cannot. There is
 * no GPU off a device, so a shader that does not compile, an EGL config a driver refuses, or a
 * transform that leaves the frame somewhere other than the output all look exactly like working
 * code until a photograph comes back. The only honest test is to draw a colour no camera produces
 * and then read the saved file back.</p>
 *
 * <p>Magenta is the colour because nothing in a room is that: a frame that arrives unaltered, or
 * half-drawn, or from the wrong texture, fails this rather than passing by luck.</p>
 */
@RunWith(Parameterized.class)
public final class FrameEffectDeviceTest {
    /**
     * Both backends that put frames through GL.
     *
     * <p>CameraX has a seam for it and always did. Camera2 did not: its frames went to the
     * surfaces in its session, and the session is now built so that those surfaces are the
     * renderer's. Running the same assertions against both is the point - a filter that
     * reaches the preview and not the photograph is a bug, and only an end-to-end check on
     * each backend says which one it reached.</p>
     */
    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(
                CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X, CameraView.Backend.LEGACY);
    }

    @Parameterized.Parameter
    public CameraView.Backend backend;

    private static final long TIMEOUT_SECONDS = 30;
    /** How far a channel may stray, which is a JPEG quantising a flat field and nothing more. */
    private static final int TOLERANCE = 24;
    /** How far the three channels of a grey pixel may differ after JPEG. */
    private static final int GREY_TOLERANCE = 12;
    /** How far apart they must be before a scene counts as having colour. */
    private static final int COLOUR_SPREAD = 30;
    /** How near to 255 a clamped channel has to land, allowing for JPEG. */
    private static final int WHITE_FLOOR = 243;
    /**
     * The luma a look's halation glows from, as its shader takes it: only what is brighter spreads
     * a glow, and what is no brighter has the room to be warmed by one.
     */
    private static final float HALATION_THRESHOLD = 0.8f;
    /**
     * How far round a highlight its glow is looked for, as a share of the picture's shorter side:
     * the near part of the halation asked for, which spreads 0.05 of it.
     */
    private static final float HALATION_BAND = 0.02f;
    /**
     * The least the band round the highlights has to warm, in 8-bit levels of red over blue: above
     * the 7 that two pictures of the emulators' scenes differ by with no glow, below the 20 the
     * glow adds.
     */
    private static final float MIN_HALATION_WARMTH = 10f;
    /**
     * How long the camera runs before each halation picture. Taken as soon as it opens, one of
     * the two can come out brighter than the other while the exposure settles, which moves the
     * highlights the glow is measured round.
     */
    private static final long HALATION_SETTLE_MILLIS = 1_500;
    /** How far apart two aspect ratios may be and still count as one crop, after rounding. */
    private static final float ASPECT_TOLERANCE = 0.01f;
    private static final String FILTER_TAG = "FrameEffect";
    /** Where burst rates are logged, for {@code adb logcat -s BurstRate}. */
    private static final String BURST_TAG = "BurstRate";
    /** How many pictures the drawn burst takes: enough to see each one drawn, and a rate. */
    private static final int DRAWN_BURST_COUNT = 5;
    /** How long the preview is given to show what the renderer drew, once the camera is open. */
    private static final long PREVIEW_WAIT_MILLIS = 10_000;
    /** How often the screen is looked at while waiting for it. */
    private static final long PREVIEW_POLL_MILLIS = 250;
    /** Brighter than any channel of the dark window that shows before the first frame. */
    private static final int UNDRAWN_CEILING = 64;
    /** Where a drawn recording's frame timing is logged: {@code adb logcat -s RecordingCadence}. */
    private static final String CADENCE_TAG = "RecordingCadence";
    /** How long the recording whose frame timing is checked runs. */
    private static final long CADENCE_RECORDING_MILLIS = 5_000;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
    );

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void useTheBackendUnderTest() {
        DeviceState.assumeATestableCamera();
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** A renderer that paints the whole frame, so the output cannot be mistaken for the camera's. */
    private static final class FloodFill implements FrameRenderer {
        private final AtomicInteger frames = new AtomicInteger();

        @Override public boolean onDrawFrame(@NonNull GlFrame frame) {
            GLES20.glClearColor(1f, 0f, 1f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            frames.incrementAndGet();
            return true;
        }
    }

    /**
     * Paints each quarter of the camera's buffer a colour of its own, so every frame carries a mark
     * that turns and mirrors exactly as the scene does, whatever the camera is pointed at.
     *
     * <p>The colour is chosen by where the frame's matrix reads the camera texture, not by where
     * the pixel is in the output. Every output then shows the same four quarters, each turned and
     * mirrored by its own matrix - so an output that shows them differently from the preview is
     * one whose matrix is wrong. Red marks the right half of the buffer and green the half the
     * texture coordinate counts up to; blue is there so that no quarter is black, which is what a
     * frame that drew nothing looks like.</p>
     */
    private static final class Quarters implements FrameRenderer {
        private static final String VERTEX_SHADER =
                "uniform mat4 uTextureMatrix;\n"
                + "attribute vec4 aPosition;\n"
                + "attribute vec4 aTextureCoordinate;\n"
                + "varying vec2 vCameraCoordinate;\n"
                + "void main() {\n"
                + "  gl_Position = aPosition;\n"
                + "  vCameraCoordinate = (uTextureMatrix * aTextureCoordinate).xy;\n"
                + "}\n";

        private static final String FRAGMENT_SHADER =
                "precision mediump float;\n"
                + "varying vec2 vCameraCoordinate;\n"
                + "void main() {\n"
                + "  gl_FragColor = vec4(step(0.5, vCameraCoordinate.x),"
                + " step(0.5, vCameraCoordinate.y), 1.0, 1.0);\n"
                + "}\n";

        /** All of clip space, read across the whole texture, as x, y, s, t. */
        private static final float[] QUAD = {
                -1f, -1f, 0f, 0f,
                1f, -1f, 1f, 0f,
                -1f, 1f, 0f, 1f,
                1f, 1f, 1f, 1f,
        };

        private final FloatBuffer vertices = ByteBuffer.allocateDirect(QUAD.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        private int program;

        @Override public void onRendererStarted() {
            program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER));
            GLES20.glAttachShader(program, compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER));
            GLES20.glLinkProgram(program);
            vertices.put(QUAD).position(0);
        }

        @Override public boolean onDrawFrame(@NonNull GlFrame frame) {
            GLES20.glUseProgram(program);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTextureMatrix"),
                    1, false, frame.getTextureMatrix(), 0);
            int position = GLES20.glGetAttribLocation(program, "aPosition");
            int coordinate = GLES20.glGetAttribLocation(program, "aTextureCoordinate");
            vertices.position(0);
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 16, vertices);
            GLES20.glEnableVertexAttribArray(position);
            vertices.position(2);
            GLES20.glVertexAttribPointer(coordinate, 2, GLES20.GL_FLOAT, false, 16, vertices);
            GLES20.glEnableVertexAttribArray(coordinate);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(position);
            GLES20.glDisableVertexAttribArray(coordinate);
            GLES20.glUseProgram(0);
            return true;
        }

        @Override public void onRendererStopped() {
            GLES20.glDeleteProgram(program);
        }

        private static int compile(int type, @NonNull String source) {
            int shader = GLES20.glCreateShader(type);
            GLES20.glShaderSource(shader, source);
            GLES20.glCompileShader(shader);
            return shader;
        }
    }

    /**
     * A recording drawn through an effect is shown the way its preview was, from either lens: the
     * same way up, and mirrored at the front.
     *
     * <p>The recording is stored in the sensor's orientation and tagged with the turn that shows
     * it upright, while the preview is drawn upright, so the two are drawn with different matrices
     * - and a recording drawn with the preview's matrix is turned twice. {@link Quarters} makes
     * that visible on any scene.</p>
     */
    @Test
    public void aRecordingThroughAnEffectIsShownAsItsPreviewWas() throws Exception {
        for (CameraView.LensFacing lensFacing : CameraView.LensFacing.values()) {
            File file = temporaryFile(".mp4");
            CountDownLatch finished = new CountDownLatch(1);
            AtomicReference<File> recorded = new AtomicReference<>();
            AtomicReference<Bitmap> preview = new AtomicReference<>();

            boolean opened = withOpenCamera(new Quarters(), lensFacing, camera -> {
                onMain(() -> {
                    camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                        @Override public void onVideoConfirmation() {}

                        @Override public void onVideoCaptured(File saved) {
                            recorded.set(saved);
                            finished.countDown();
                        }

                        @Override public void onFailure() {
                            finished.countDown();
                        }
                    });
                    camera.startRecording(file);
                });
                Thread.sleep(1_500);
                preview.set(drawnPreview(camera));
                Thread.sleep(1_500);
                onMain(camera::stopRecording);
                assertTrue("the recording never reported",
                        finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            });
            if (!opened) {
                continue;
            }

            Assume.assumeTrue("this device's encoder produced no video",
                    recorded.get() != null && recorded.get().length() > 0);
            Bitmap frame = ShownFrames.ofRecording(recorded.get(), 1_500_000);
            Assume.assumeTrue("no frame could be decoded from the recording", frame != null);
            assertSameQuarters(lensFacing + " recording", preview.get(), frame);
            Log.i(FILTER_TAG, backend + " " + lensFacing + " recording shows the preview's quarters");
        }
    }

    /**
     * Draws a mark in the coordinates of the picture as it is shown, and nothing of the camera: a
     * band across the top, blue on the left and yellow on the right, over grey.
     *
     * <p>The other half of what a renderer can draw. {@link Quarters} is pinned to the camera's
     * buffer and has to turn with the scene; this is pinned to the output and must not turn at
     * all. A caption, a watermark or a background drawn behind a subject is drawn this way, and
     * it has to sit where it was drawn on every output - the right way up, and not mirrored, on
     * the screen, in the recording and in the picture, whichever lens took them.</p>
     */
    private static final class TopBand implements FrameRenderer {
        /**
         * How much of the picture the band covers, from the top. Deep enough to be seen below a
         * status bar and an app bar drawn over the top of the preview, as they are edge to edge.
         */
        private static final float BAND = 0.4f;

        @Override public boolean onDrawFrame(@NonNull GlFrame frame) {
            int width = frame.getWidth();
            int height = frame.getHeight();
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
            GLES20.glScissor(0, 0, width, height);
            GLES20.glClearColor(0.5f, 0.5f, 0.5f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            // GL counts rows from the bottom, so the top of the picture is the end of the range.
            int bandHeight = Math.round(height * BAND);
            GLES20.glScissor(0, height - bandHeight, width / 2, bandHeight);
            GLES20.glClearColor(0f, 0f, 1f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glScissor(width / 2, height - bandHeight, width - width / 2, bandHeight);
            GLES20.glClearColor(1f, 1f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
            return true;
        }
    }

    /**
     * What a renderer draws relative to the picture lands there in every output: a band drawn
     * across the top of the preview is across the top of the recording and the picture, blue
     * end on the left, as each file is meant to be shown.
     *
     * <p>A renderer is never told the sensor's orientation, the display's rotation or whether
     * the lens mirrors, and does not need to be: each output it draws is the right way up as it
     * will be shown.</p>
     */
    @Test
    public void aMarkDrawnAtTheTopIsAtTheTopOfEveryOutput() throws Exception {
        for (CameraView.LensFacing lensFacing : CameraView.LensFacing.values()) {
            File picture = temporaryFile(".jpg");
            File video = temporaryFile(".mp4");
            CountDownLatch pictured = new CountDownLatch(1);
            CountDownLatch recorded = new CountDownLatch(1);
            AtomicReference<File> savedPicture = new AtomicReference<>();
            AtomicReference<File> savedVideo = new AtomicReference<>();
            AtomicReference<Bitmap> preview = new AtomicReference<>();

            boolean opened = withOpenCamera(new TopBand(), lensFacing, camera -> {
                onMain(() -> {
                    camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                        @Override public void onImageConfirmation() {}

                        @Override public void onImageCaptured(File saved) {
                            savedPicture.set(saved);
                            pictured.countDown();
                        }

                        @Override public void onFailure() {
                            pictured.countDown();
                        }
                    });
                    camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                        @Override public void onVideoConfirmation() {}

                        @Override public void onVideoCaptured(File saved) {
                            savedVideo.set(saved);
                            recorded.countDown();
                        }

                        @Override public void onFailure() {
                            recorded.countDown();
                        }
                    });
                });
                Thread.sleep(1_000);
                preview.set(drawnPreview(camera));
                onMain(() -> camera.takePicture(picture));
                assertTrue("the capture never reported",
                        pictured.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                onMain(() -> camera.startRecording(video));
                Thread.sleep(3_000);
                onMain(camera::stopRecording);
                assertTrue("the recording never reported",
                        recorded.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            });
            if (!opened) {
                continue;
            }

            assertBandAtTheTop(lensFacing + " preview", preview.get());
            assertNotNull("the " + lensFacing + " capture failed", savedPicture.get());
            Bitmap shownPicture = ShownFrames.ofPicture(savedPicture.get());
            try {
                assertBandAtTheTop(lensFacing + " picture", shownPicture);
            } finally {
                shownPicture.recycle();
            }
            Assume.assumeTrue("this device's encoder produced no video",
                    savedVideo.get() != null && savedVideo.get().length() > 0);
            Bitmap frame = ShownFrames.ofRecording(savedVideo.get(), 1_500_000);
            Assume.assumeTrue("no frame could be decoded from the recording", frame != null);
            assertBandAtTheTop(lensFacing + " recording", frame);
            Log.i(FILTER_TAG, backend + " " + lensFacing + " band is at the top everywhere");
        }
    }

    /**
     * Asserts a frame as shown has {@link TopBand}'s band across its top, blue end on the left,
     * and grey below it.
     *
     * <p>Read a quarter of the way in from each edge: below where system bars cover the top of
     * an edge-to-edge preview, and inside what a preview's crop leaves of the band.</p>
     */
    private static void assertBandAtTheTop(@NonNull String what, @NonNull Bitmap shown) {
        int topLeft = shown.getPixel(shown.getWidth() / 4, shown.getHeight() / 4);
        int topRight = shown.getPixel(shown.getWidth() * 3 / 4, shown.getHeight() / 4);
        int bottomLeft = shown.getPixel(shown.getWidth() / 4, shown.getHeight() * 3 / 4);
        int bottomRight = shown.getPixel(shown.getWidth() * 3 / 4, shown.getHeight() * 3 / 4);
        String colours = what + " showed " + String.format(Locale.US,
                "#%06X #%06X above #%06X #%06X", topLeft & 0xFFFFFF, topRight & 0xFFFFFF,
                bottomLeft & 0xFFFFFF, bottomRight & 0xFFFFFF);
        assertTrue("the band's blue end should be at the top left: " + colours,
                Color.blue(topLeft) > 180 && Color.red(topLeft) < 80 && Color.green(topLeft) < 80);
        assertTrue("the band's yellow end should be at the top right: " + colours,
                Color.red(topRight) > 180 && Color.green(topRight) > 180
                        && Color.blue(topRight) < 80);
        assertTrue("there should be no band at the bottom: " + colours,
                isGrey(bottomLeft) && isGrey(bottomRight));
    }

    private static boolean isGrey(int pixel) {
        return channelSpread(pixel) < 40 && Color.red(pixel) > 80 && Color.red(pixel) < 180;
    }

    /**
     * And a picture drawn through an effect is shown the way its preview was, from either lens.
     *
     * <p>A drawn picture is encoded from pixels the renderer read back rather than by the camera,
     * and then tagged with the turn and the mirror the camera's own JPEG would have carried - so
     * it has to be drawn the way the camera writes one, or the tag turns it a second time.</p>
     */
    @Test
    public void aPictureThroughAnEffectIsShownAsItsPreviewWas() throws Exception {
        for (CameraView.LensFacing lensFacing : CameraView.LensFacing.values()) {
            File file = temporaryFile(".jpg");
            CountDownLatch finished = new CountDownLatch(1);
            AtomicReference<File> captured = new AtomicReference<>();
            AtomicReference<Bitmap> preview = new AtomicReference<>();

            boolean opened = withOpenCamera(new Quarters(), lensFacing, camera -> {
                onMain(() -> {
                    camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                        @Override public void onImageConfirmation() {}

                        @Override public void onImageCaptured(File saved) {
                            captured.set(saved);
                            finished.countDown();
                        }

                        @Override public void onFailure() {
                            finished.countDown();
                        }
                    });
                });
                Thread.sleep(1_000);
                preview.set(drawnPreview(camera));
                onMain(() -> camera.takePicture(file));
                assertTrue("the capture never reported",
                        finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            });
            if (!opened) {
                continue;
            }

            assertNotNull("the " + lensFacing + " capture failed", captured.get());
            Bitmap picture = ShownFrames.ofPicture(captured.get());
            try {
                assertSameQuarters(lensFacing + " picture", preview.get(), picture);
            } finally {
                picture.recycle();
            }
            Log.i(FILTER_TAG, backend + " " + lensFacing + " picture shows the preview's quarters");
        }
    }

    /**
     * A drawn picture is encoded from what the renderer produced and carries no gain map, so a
     * camera that writes Ultra HDR stops offering it while anything is drawing.
     */
    @Test
    public void ultraHdrIsNotOfferedWhileDrawing() throws Exception {
        AtomicReference<Boolean> offered = new AtomicReference<>();

        withOpenCamera(new FloodFill(), camera -> offered.set(onMain(
                () -> camera.isPictureFormatSupported(CameraView.PictureFormat.ULTRA_HDR))));

        assertFalse("Ultra HDR offered while a renderer is drawing", offered.get());
    }

    /** The claim: what the renderer draws is what the capture writes. */
    @Test
    public void aRendererReachesTheSavedPicture() throws Exception {
        File file = temporaryFile(".jpg");
        FloodFill renderer = new FloodFill();
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> captured = new AtomicReference<>();

        withOpenCamera(renderer, camera -> {
            onMain(() -> {
                camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File saved) {
                        captured.set(saved);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                });
                camera.takePicture(file);
            });
            assertTrue("the capture never reported", finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        });

        assertNotNull("the capture failed with an effect bound", captured.get());
        Bitmap picture = BitmapFactory.decodeFile(captured.get().getAbsolutePath());
        assertNotNull("the capture wrote something that is not an image", picture);
        try {
            assertTrue("the renderer was never called", renderer.frames.get() > 0);
            assertMagenta("the saved picture", picture.getPixel(
                    picture.getWidth() / 2, picture.getHeight() / 2));
            // The corners too: a transform that lands the frame somewhere other than the output
            // leaves the edges of the buffer as the encoder found them.
            assertMagenta("the top-left of the saved picture", picture.getPixel(1, 1));
            assertMagenta("the bottom-right of the saved picture",
                    picture.getPixel(picture.getWidth() - 2, picture.getHeight() - 2));
        } finally {
            picture.recycle();
        }
    }

    /** And the same for a recording, which goes through a different output of the same effect. */
    @Test
    public void aRendererReachesTheRecording() throws Exception {
        File file = temporaryFile(".mp4");
        FloodFill renderer = new FloodFill();
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> recorded = new AtomicReference<>();

        withOpenCamera(renderer, camera -> {
            onMain(() -> {
                camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                    @Override public void onVideoConfirmation() {}

                    @Override public void onVideoCaptured(File saved) {
                        recorded.set(saved);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                });
                camera.startRecording(file);
            });
            Thread.sleep(5_000);
            onMain(camera::stopRecording);
            assertTrue("the recording never reported",
                    finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        });

        // An encoder that produced nothing is the encoder's business, and the suite already
        // tolerates that elsewhere; what must not happen is a recording of the wrong pixels.
        Assume.assumeTrue("this device's encoder produced no video",
                recorded.get() != null && recorded.get().length() > 0);
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(recorded.get().getAbsolutePath());
            Bitmap frame = retriever.getFrameAtTime(1_000_000);
            Assume.assumeTrue("no frame could be decoded from the recording", frame != null);
            try {
                assertMagenta("a frame of the recording", frame.getPixel(
                        frame.getWidth() / 2, frame.getHeight() / 2));
            } finally {
                frame.recycle();
            }
        } finally {
            retriever.release();
        }
    }

    /**
     * A recording drawn through a renderer has each frame it kept once, in the order the camera
     * took them, and plays for as long as it was recorded.
     *
     * <p>An encoder that falls behind loses frames rather than holding up the renderer, so a lost
     * frame is a gap in the recording. It must never be a frame out of order, one shown twice, or
     * a recording stretched or squeezed. How many were lost is logged, for
     * {@code adb logcat -s RecordingCadence}.</p>
     */
    @Test
    public void aRecordingThroughARendererKeepsItsFramesInOrder() throws Exception {
        for (CameraView.LensFacing lensFacing : CameraView.LensFacing.values()) {
            File file = temporaryFile(".mp4");
            CountDownLatch finished = new CountDownLatch(1);
            AtomicReference<File> recorded = new AtomicReference<>();
            AtomicLong recordedMillis = new AtomicLong();
            boolean opened = withOpenCamera(new FloodFill(), lensFacing, camera -> {
                camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                    @Override public void onVideoConfirmation() {}

                    @Override public void onVideoCaptured(File saved) {
                        recorded.set(saved);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                });
                long startedAt = SystemClock.elapsedRealtime();
                camera.startRecording(file);
                Thread.sleep(CADENCE_RECORDING_MILLIS);
                camera.stopRecording();
                recordedMillis.set(SystemClock.elapsedRealtime() - startedAt);
                assertTrue("the recording never reported",
                        finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            });
            if (!opened) {
                continue;
            }
            String what = backend + " " + lensFacing;
            Assume.assumeTrue("this device's encoder produced no video for " + what,
                    recorded.get() != null && recorded.get().length() > 0);
            long[] times = videoSampleTimesUs(recorded.get());
            Assume.assumeTrue("the recording of " + what + " has too few frames to time",
                    times.length >= 3);
            long[] sorted = times.clone();
            Arrays.sort(sorted);
            long median = medianInterval(sorted);
            long lost = 0;
            long longestGap = 0;
            for (int i = 1; i < sorted.length; i++) {
                long interval = sorted[i] - sorted[i - 1];
                assertTrue(what + ": a frame at " + sorted[i] + " us is in the recording twice",
                        interval > 0);
                longestGap = Math.max(longestGap, interval);
                lost += Math.max(0, Math.round((double) interval / median) - 1);
            }
            long spanMillis = (sorted[sorted.length - 1] - sorted[0] + median) / 1000;
            long durationMillis = containerDurationMillis(recorded.get());
            Log.i(CADENCE_TAG, String.format(Locale.US, "%s: %d frames over %d ms, about %d lost,"
                            + " median interval %d us, longest gap %d us, file says %d ms,"
                            + " recorded for %d ms of wall clock, frames stored %s",
                    what, times.length, spanMillis, lost, median, longestGap, durationMillis,
                    recordedMillis.get(), Arrays.equals(times, sorted) ? "in order" : "reordered"));
            // Frames on the camera's own clock span no more time than passed while recording.
            assertTrue(what + ": " + spanMillis + " ms of frames from a recording that ran "
                    + recordedMillis.get() + " ms", spanMillis <= recordedMillis.get() + 500);
            assertTrue(what + ": the file says " + durationMillis + " ms for " + spanMillis
                    + " ms of frames", Math.abs(durationMillis - spanMillis)
                    <= Math.max(250, spanMillis / 10));
            assertTrue(recorded.get().delete() || !recorded.get().exists());
        }
    }

    /** When each frame of a recording's video track is shown, in the order they are stored. */
    private static long[] videoSampleTimesUs(@NonNull File file) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    extractor.selectTrack(i);
                    break;
                }
            }
            long[] times = new long[64];
            int count = 0;
            long time;
            while ((time = extractor.getSampleTime()) >= 0) {
                if (count == times.length) {
                    times = Arrays.copyOf(times, count * 2);
                }
                times[count++] = time;
                extractor.advance();
            }
            return Arrays.copyOf(times, count);
        } finally {
            extractor.release();
        }
    }

    /** The middle of the intervals between consecutive times, which are sorted. */
    private static long medianInterval(@NonNull long[] sorted) {
        long[] intervals = new long[sorted.length - 1];
        for (int i = 1; i < sorted.length; i++) {
            intervals[i - 1] = sorted[i] - sorted[i - 1];
        }
        Arrays.sort(intervals);
        return Math.max(1, intervals[intervals.length / 2]);
    }

    /** How long the file says it plays, in milliseconds, or -1 if it does not say. */
    private static long containerDurationMillis(@NonNull File file) throws Exception {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            String duration =
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return duration == null ? -1 : Long.parseLong(duration);
        } finally {
            retriever.release();
        }
    }

    /**
     * A frame drawn straight through comes out the size it would have without the effect: the
     * camera's own still resolution, turned and cropped as the plain picture is.
     *
     * <p>The effect is built with CameraX's only unrestricted constructor, which describes the
     * transformation as arbitrary rather than as the camera-and-surface rotation the processor
     * actually applies. That is a claim about what CameraX may assume downstream, and the place
     * it would show is the geometry of the saved file - a frame rotated a quarter turn, or
     * cropped to the wrong rectangle, arrives here turned or at another aspect ratio. A still
     * drawn from the stream CameraX shares with the preview, rather than taken at the still's
     * own resolution, arrives smaller.</p>
     *
     * <p>How long each picture takes and how much memory it costs are logged, for comparing the
     * drawn path with the plain one.</p>
     */
    @Test
    public void drawingTheFrameThroughDoesNotChangeItsSize() throws Exception {
        Capture withoutEffect = capture(null);
        Capture withEffect = capture(frame -> {
            frame.drawCameraFrame();
            return true;
        });

        String sizes = withoutEffect + " without the effect, " + withEffect + " with it";
        Log.i(FILTER_TAG, backend + " still " + sizes);
        assertEquals("an effect that draws the frame through should not turn the capture: "
                        + sizes,
                withoutEffect.size.getWidth() > withoutEffect.size.getHeight(),
                withEffect.size.getWidth() > withEffect.size.getHeight());
        assertEquals("an effect that draws the frame through should not recrop the capture: "
                        + sizes,
                aspectRatio(withoutEffect.size), aspectRatio(withEffect.size), ASPECT_TOLERANCE);
        assertEquals("an effect should not cost the picture its resolution: " + sizes,
                withoutEffect.size, withEffect.size);
    }

    private static float aspectRatio(@NonNull Size size) {
        return (float) size.getWidth() / size.getHeight();
    }

    /**
     * A colour filter reaches the photograph, and does to it what it claims.
     *
     * <p>Asserted with a matrix whose output does not depend on the scene. Grayscale would be
     * the natural choice and is the wrong one here: proving it worked needs the scene to have
     * had colour in it, and a phone face down on a desk photographs something already grey, so
     * the test would pass by skipping and say nothing. Lifting every channel past one clamps to
     * white whatever the camera is pointed at, which either happens or does not.</p>
     *
     * <p>The grayscale case is then checked as well, but only where the first capture shows
     * there was colour to remove.</p>
     */
    @Test
    public void aColourFilterReachesTheSavedPicture() throws Exception {
        Bitmap white = captureThrough(
                new ColorFilter(ColorMatrix.brightness(1f)), temporaryFile(".jpg"));
        try {
            for (int[] point : samplePoints(white)) {
                int pixel = white.getPixel(point[0], point[1]);
                assertTrue("a filter that lifts every channel past one should leave white, and"
                                + " left " + String.format("#%06X", pixel & 0xFFFFFF),
                        Color.red(pixel) >= WHITE_FLOOR && Color.green(pixel) >= WHITE_FLOOR
                                && Color.blue(pixel) >= WHITE_FLOOR);
            }
        } finally {
            white.recycle();
        }

        Bitmap unfiltered = captureThrough(null, temporaryFile(".jpg"));
        Bitmap grey = captureThrough(
                new ColorFilter(ColorMatrix.grayscale()), temporaryFile(".jpg"));
        try {
            if (isColourful(unfiltered)) {
                assertTrue("every pixel should be grey once the colour is taken out",
                        isGreyscale(grey));
            } else {
                Log.i(FILTER_TAG, "the scene had no colour to remove, so grayscale proves little");
            }
        } finally {
            unfiltered.recycle();
            grey.recycle();
        }
    }

    /**
     * Every picture of a burst is drawn as a single picture is: a filter that clamps every channel
     * to white leaves each file white. The rate is logged under the BurstRate tag beside the
     * undrawn one from BackendMatrixDeviceTest.
     */
    @Test
    public void aColourFilterReachesEveryPictureOfABurst() throws Exception {
        File directory = new File(ApplicationProvider.getApplicationContext().getCacheDir(),
                "drawn-burst-" + backend);
        File[] stale = directory.listFiles();
        if (stale != null) {
            for (File file : stale) {
                assertTrue(file.delete());
            }
        }
        CountDownLatch finished = new CountDownLatch(1);
        AtomicInteger count = new AtomicInteger(-1);
        long[] times = new long[3];
        withOpenCamera(new ColorFilter(ColorMatrix.brightness(1f)), camera -> {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                camera.setShutterSoundEnabled(false);
                times[0] = SystemClock.elapsedRealtime();
                camera.startBurst(directory, DRAWN_BURST_COUNT, new CameraView.OnBurstListener() {
                    @Override public void onBurstImageCaptured(@NonNull File file) {
                        if (times[1] == 0) {
                            times[1] = SystemClock.elapsedRealtime();
                        }
                        times[2] = SystemClock.elapsedRealtime();
                    }

                    @Override public void onBurstFinished(int pictures) {
                        count.set(pictures);
                        finished.countDown();
                    }
                });
            });
            assertTrue("the drawn burst never finished",
                    finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        });

        assertEquals("the drawn burst lost pictures", DRAWN_BURST_COUNT, count.get());
        File[] pictures = directory.listFiles();
        assertNotNull(pictures);
        assertEquals(DRAWN_BURST_COUNT, pictures.length);
        for (File picture : pictures) {
            Bitmap decoded = BitmapFactory.decodeFile(picture.getAbsolutePath());
            assertNotNull(picture.getName() + " is not an image", decoded);
            try {
                for (int[] point : samplePoints(decoded)) {
                    int pixel = decoded.getPixel(point[0], point[1]);
                    assertTrue(picture.getName() + " was not drawn through the filter, and left "
                                    + String.format("#%06X", pixel & 0xFFFFFF),
                            Color.red(pixel) >= WHITE_FLOOR && Color.green(pixel) >= WHITE_FLOOR
                                    && Color.blue(pixel) >= WHITE_FLOOR);
                }
            } finally {
                decoded.recycle();
            }
        }
        Log.i(BURST_TAG, String.format(Locale.US,
                "%s %s drawn: %d pictures, first after %d ms, then %.1f per second",
                Build.MODEL, backend, DRAWN_BURST_COUNT, times[1] - times[0],
                (DRAWN_BURST_COUNT - 1) / ((times[2] - times[1]) / 1000.0)));
    }

    /**
     * A drawn burst picture is the drawn picture a single press takes, from either lens: the same
     * size, the same way up and mirrored the same way. {@link Quarters} marks each quarter of the
     * camera's buffer, so a picture turned or mirrored differently shows them elsewhere.
     */
    @Test
    public void aDrawnBurstPictureIsTheSingleDrawnPicture() throws Exception {
        for (CameraView.LensFacing lensFacing : CameraView.LensFacing.values()) {
            File directory = new File(ApplicationProvider.getApplicationContext().getCacheDir(),
                    "drawn-burst-quarters-" + backend + "-" + lensFacing);
            File[] stale = directory.listFiles();
            if (stale != null) {
                for (File file : stale) {
                    assertTrue(file.delete());
                }
            }
            CountDownLatch burstFinished = new CountDownLatch(1);
            AtomicInteger count = new AtomicInteger(-1);
            CountDownLatch singleFinished = new CountDownLatch(1);
            AtomicReference<File> single = new AtomicReference<>();

            boolean opened = withOpenCamera(new Quarters(), lensFacing, camera -> {
                onMain(() -> {
                    camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                        @Override public void onImageConfirmation() {}

                        @Override public void onImageCaptured(File saved) {
                            single.set(saved);
                            singleFinished.countDown();
                        }

                        @Override public void onFailure() {
                            singleFinished.countDown();
                        }
                    });
                });
                Thread.sleep(1_000);
                InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                        camera.startBurst(directory, DRAWN_BURST_COUNT,
                                new CameraView.OnBurstListener() {
                                    @Override public void onBurstFinished(int pictures) {
                                        count.set(pictures);
                                        burstFinished.countDown();
                                    }
                                }));
                assertTrue("the drawn burst never finished",
                        burstFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                File singleFile = temporaryFile(".jpg");
                onMain(() -> camera.takePicture(singleFile));
                assertTrue("the single picture never reported",
                        singleFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            });
            if (!opened) {
                continue;
            }

            assertEquals("the " + lensFacing + " drawn burst lost pictures",
                    DRAWN_BURST_COUNT, count.get());
            assertNotNull("the " + lensFacing + " single picture failed", single.get());
            File[] pictures = directory.listFiles();
            assertNotNull(pictures);
            assertEquals(DRAWN_BURST_COUNT, pictures.length);
            Bitmap expected = ShownFrames.ofPicture(single.get());
            try {
                for (File picture : pictures) {
                    Bitmap shown = ShownFrames.ofPicture(picture);
                    try {
                        String what = lensFacing + " burst picture " + picture.getName();
                        assertEquals("the " + what + " is the single picture's size",
                                new Size(expected.getWidth(), expected.getHeight()),
                                new Size(shown.getWidth(), shown.getHeight()));
                        assertSameQuarters(what, expected, shown);
                    } finally {
                        shown.recycle();
                    }
                }
            } finally {
                expected.recycle();
            }
            Log.i(FILTER_TAG, backend + " " + lensFacing + " drawn burst pictures are "
                    + "the single drawn picture");
        }
    }

    /**
     * A mask decides what is kept and what is replaced, in the saved photograph.
     *
     * <p>Asserted at the two ends, where the answer does not depend on what the camera is
     * pointed at. A mask that is entirely subject must leave the frame alone; a mask that is
     * entirely background must leave the background colour and nothing else. A compositor that
     * ignored the mask, inverted it, or never reached the still would fail one of the two.</p>
     *
     * <p>The middle - a real segmentation, softly edged - cannot be asserted without knowing
     * what is in front of the lens, and is not pretended at here.</p>
     */
    @Test
    public void aMaskDecidesWhatIsReplacedInTheSavedPicture() throws Exception {
        BackgroundReplacer allBackground = new BackgroundReplacer();
        allBackground.setBackgroundColor(0xFF00FF00);
        allBackground.setMask(maskOf(0f));

        Bitmap replaced = captureThrough(allBackground, temporaryFile(".jpg"));
        try {
            for (int[] point : samplePoints(replaced)) {
                int pixel = replaced.getPixel(point[0], point[1]);
                assertTrue("a mask that is all background should leave only the background"
                                + " colour, and left " + String.format("#%06X", pixel & 0xFFFFFF),
                        Color.green(pixel) > 200 && Color.red(pixel) < 60
                                && Color.blue(pixel) < 60);
            }
        } finally {
            replaced.recycle();
        }

        BackgroundReplacer allSubject = new BackgroundReplacer();
        allSubject.setBackgroundColor(0xFF00FF00);
        allSubject.setMask(maskOf(1f));

        Bitmap kept = captureThrough(allSubject, temporaryFile(".jpg"));
        try {
            boolean anyGreenWash = false;
            for (int[] point : samplePoints(kept)) {
                int pixel = kept.getPixel(point[0], point[1]);
                if (Color.green(pixel) > 200 && Color.red(pixel) < 60 && Color.blue(pixel) < 60) {
                    anyGreenWash = true;
                }
            }
            assertTrue("a mask that is all subject should leave the camera frame, not the"
                    + " background", !anyGreenWash);
        } finally {
            kept.recycle();
        }
    }

    /**
     * A look's grade reaches the saved picture through the table its shader reads: a matrix that
     * lifts every channel past one leaves white, and one that takes colour out leaves grey. Each
     * is baked into the table on the CPU and read back on the GPU, so a table laid out wrongly,
     * or read at the wrong texel, fails one of the two.
     */
    @Test
    public void aLookReachesTheSavedPicture() throws Exception {
        Bitmap white = captureThrough(new LookFilter(new Look.Builder()
                .setColorMatrix(ColorMatrix.brightness(1f)).build()), temporaryFile(".jpg"));
        try {
            for (int[] point : samplePoints(white)) {
                int pixel = white.getPixel(point[0], point[1]);
                assertTrue("a look that lifts every channel past one should leave white, and"
                                + " left " + String.format("#%06X", pixel & 0xFFFFFF),
                        Color.red(pixel) >= WHITE_FLOOR && Color.green(pixel) >= WHITE_FLOOR
                                && Color.blue(pixel) >= WHITE_FLOOR);
            }
        } finally {
            white.recycle();
        }

        Bitmap unfiltered = captureThrough(null, temporaryFile(".jpg"));
        Bitmap grey = captureThrough(new LookFilter(new Look.Builder()
                .setColorMatrix(ColorMatrix.grayscale())
                .setToneCurve(ToneCurve.contrast(0.5f)).build()), temporaryFile(".jpg"));
        try {
            if (isColourful(unfiltered)) {
                assertTrue("every pixel should be grey through a look that takes colour out",
                        isGreyscale(grey));
            } else {
                Log.i(FILTER_TAG, "the scene had no colour to remove, so grayscale proves little");
            }
        } finally {
            unfiltered.recycle();
            grey.recycle();
        }
    }

    /**
     * A look's halation reaches the saved picture: where the scene has highlights, a warm glow
     * spreads round them, so what is just round them comes out redder against its blue than
     * without it. Both pictures are kept in the test app's files, under halation-out, for the
     * proof.
     *
     * <p>The picture without it is drawn by the renderer too, through a look with nothing in it:
     * the camera's own JPEG is not the same colour as a frame the renderer draws. The warmth is
     * measured in the band just outside the highlights, where the glow is strongest. Over a
     * highlight the glow adds only green and blue, since its red is already at the top, and far
     * from one it adds little. Each picture's band is its own, since the emulators' scenes move
     * and relight a little between the two pictures, and each is taken once the exposure has
     * settled. Two pictures of them with no glow differ there by up to 7 levels, and the glow
     * adds 20 or more.</p>
     */
    @Test
    public void aLooksHalationWarmsTheSavedPicture() throws Exception {
        Bitmap plain = captureThrough(new LookFilter(new Look.Builder().build()),
                temporaryFile(".jpg"), HALATION_SETTLE_MILLIS);
        Bitmap glowing = captureThrough(new LookFilter(new Look.Builder()
                .setHalation(1f, 0.05f).build()), temporaryFile(".jpg"), HALATION_SETTLE_MILLIS);
        try {
            keepForProof(plain, "plain.jpg");
            keepForProof(glowing, "halation.jpg");
            float highlights = shareBrighterThan(plain, 0.85f);
            float warmth = warmthRoundHighlights(glowing) - warmthRoundHighlights(plain);
            Log.i(FILTER_TAG, String.format(Locale.US,
                    "halation: %.2f%% of the scene is highlight; red over blue rose by %.2f"
                            + " round it", highlights * 100, warmth));
            if (highlights > 0.001f) {
                assertTrue("a glow round the highlights should warm what is round them, and"
                        + " moved red over blue there by " + warmth,
                        warmth > MIN_HALATION_WARMTH);
            } else {
                Log.i(FILTER_TAG, "the scene had no highlights to glow, so this proves little");
            }
        } finally {
            plain.recycle();
            glowing.recycle();
        }
    }

    /** The share of a picture's pixels brighter than a luma, from 0 to 1. */
    private static float shareBrighterThan(@NonNull Bitmap bitmap, float luma) {
        int count = 0;
        int total = 0;
        for (int y = 0; y < bitmap.getHeight(); y += 4) {
            for (int x = 0; x < bitmap.getWidth(); x += 4) {
                int pixel = bitmap.getPixel(x, y);
                float l = (0.299f * Color.red(pixel) + 0.587f * Color.green(pixel)
                        + 0.114f * Color.blue(pixel)) / 255f;
                if (l > luma) {
                    count++;
                }
                total++;
            }
        }
        return count / (float) total;
    }

    /**
     * How much redder than blue a picture is on average, in 8-bit levels, over its pixels no
     * brighter than {@link #HALATION_THRESHOLD} that lie within {@link #HALATION_BAND} of the
     * shorter side from one that is brighter. Every fourth pixel each way is read.
     */
    private static float warmthRoundHighlights(@NonNull Bitmap bitmap) {
        int columns = (bitmap.getWidth() + 3) / 4;
        int rows = (bitmap.getHeight() + 3) / 4;
        int[] warmth = new int[columns * rows];
        // Sums of the highlights above and to the left of each point, one row and column larger.
        int[] highlights = new int[(columns + 1) * (rows + 1)];
        for (int row = 0; row < rows; row++) {
            for (int column = 0; column < columns; column++) {
                int pixel = bitmap.getPixel(column * 4, row * 4);
                float luma = (0.299f * Color.red(pixel) + 0.587f * Color.green(pixel)
                        + 0.114f * Color.blue(pixel)) / 255f;
                boolean highlight = luma > HALATION_THRESHOLD;
                warmth[row * columns + column] = highlight
                        ? Integer.MIN_VALUE : Color.red(pixel) - Color.blue(pixel);
                highlights[(row + 1) * (columns + 1) + column + 1] = (highlight ? 1 : 0)
                        + highlights[row * (columns + 1) + column + 1]
                        + highlights[(row + 1) * (columns + 1) + column]
                        - highlights[row * (columns + 1) + column];
            }
        }
        int reach = Math.max(1, Math.round(HALATION_BAND * Math.min(columns, rows)));
        double sum = 0;
        int total = 0;
        for (int row = 0; row < rows; row++) {
            for (int column = 0; column < columns; column++) {
                int value = warmth[row * columns + column];
                if (value == Integer.MIN_VALUE) {
                    continue;
                }
                int top = Math.max(0, row - reach);
                int bottom = Math.min(rows, row + reach + 1);
                int left = Math.max(0, column - reach);
                int right = Math.min(columns, column + reach + 1);
                int near = highlights[bottom * (columns + 1) + right]
                        - highlights[top * (columns + 1) + right]
                        - highlights[bottom * (columns + 1) + left]
                        + highlights[top * (columns + 1) + left];
                if (near > 0) {
                    sum += value;
                    total++;
                }
            }
        }
        return total == 0 ? 0 : (float) (sum / total);
    }

    /** Keeps a picture in the test app's files, for a proof to pull off the device. */
    private static void keepForProof(@NonNull Bitmap bitmap, @NonNull String name) {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = new File(context.getExternalFilesDir(null), "halation-out");
        directory.mkdirs();
        try (OutputStream out = new FileOutputStream(new File(directory, name))) {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out);
        } catch (IOException error) {
            Log.w(FILTER_TAG, "Couldn't keep " + name, error);
        }
    }

    /**
     * A look's vignette reaches the saved picture: over white, a vignette at full strength from
     * the centre leaves the middle white and the corners dark.
     */
    @Test
    public void aLooksVignetteDarkensTheCornersOfTheSavedPicture() throws Exception {
        Bitmap picture = captureThrough(new LookFilter(new Look.Builder()
                .setColorMatrix(ColorMatrix.brightness(1f))
                .setVignette(1f, 0f).build()), temporaryFile(".jpg"));
        try {
            int width = picture.getWidth();
            int height = picture.getHeight();
            int centre = picture.getPixel(width / 2, height / 2);
            assertTrue("the middle is untouched, and was "
                            + String.format("#%06X", centre & 0xFFFFFF),
                    Color.green(centre) >= WHITE_FLOOR);
            int[][] corners = {{2, 2}, {width - 3, 2}, {2, height - 3}, {width - 3, height - 3}};
            for (int[] corner : corners) {
                int pixel = picture.getPixel(corner[0], corner[1]);
                assertTrue("a corner should be dark, and was "
                                + String.format("#%06X", pixel & 0xFFFFFF),
                        Color.green(pixel) < UNDRAWN_CEILING);
            }
        } finally {
            picture.recycle();
        }
    }

    /**
     * A background look grades only what the mask calls background, as a replacement colour
     * does: all background through a look that lifts to white leaves white, and all subject
     * leaves the camera frame.
     */
    @Test
    public void aBackgroundLookGradesOnlyTheBackgroundOfTheSavedPicture() throws Exception {
        Look white = new Look.Builder().setColorMatrix(ColorMatrix.brightness(1f)).build();
        BackgroundReplacer allBackground = new BackgroundReplacer();
        allBackground.setBackgroundColor(0xFF00FF00);
        allBackground.setBackgroundLook(white);
        allBackground.setMask(maskOf(0f));

        Bitmap graded = captureThrough(allBackground, temporaryFile(".jpg"));
        try {
            for (int[] point : samplePoints(graded)) {
                int pixel = graded.getPixel(point[0], point[1]);
                assertTrue("an all-background mask through a white look should leave white,"
                                + " not the colour, and left "
                                + String.format("#%06X", pixel & 0xFFFFFF),
                        Color.red(pixel) >= WHITE_FLOOR && Color.green(pixel) >= WHITE_FLOOR
                                && Color.blue(pixel) >= WHITE_FLOOR);
            }
        } finally {
            graded.recycle();
        }

        BackgroundReplacer allSubject = new BackgroundReplacer();
        allSubject.setBackgroundLook(white);
        allSubject.setMask(maskOf(1f));

        Bitmap kept = captureThrough(allSubject, temporaryFile(".jpg"));
        try {
            boolean anyBelowWhite = false;
            for (int[] point : samplePoints(kept)) {
                int pixel = kept.getPixel(point[0], point[1]);
                if (Color.green(pixel) < WHITE_FLOOR) {
                    anyBelowWhite = true;
                }
            }
            assertTrue("an all-subject mask should leave the camera frame, not the look",
                    anyBelowWhite);
        } finally {
            kept.recycle();
        }
    }

    /** A mask of one confidence everywhere, which is how the two ends are asked for. */
    @NonNull
    private static SegmentationMask maskOf(float confidence) {
        int width = 16;
        int height = 16;
        ByteBuffer buffer = ByteBuffer.allocate(width * height * 4)
                .order(ByteOrder.nativeOrder());
        for (int i = 0; i < width * height; i++) {
            buffer.putFloat(confidence);
        }
        buffer.rewind();
        return new SegmentationMask(buffer, width, height, false);
    }

    /** Captures with the given renderer and decodes the result. */
    @NonNull
    private Bitmap captureThrough(@Nullable FrameRenderer renderer, @NonNull File file)
            throws Exception {
        return captureThrough(renderer, file, 0);
    }

    /**
     * Captures with the given renderer once the camera has been open a while, and decodes the
     * result.
     *
     * @param settleMillis how long the camera runs before the picture, for its exposure to settle
     */
    @NonNull
    private Bitmap captureThrough(@Nullable FrameRenderer renderer, @NonNull File file,
            long settleMillis) throws Exception {
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> captured = new AtomicReference<>();
        withOpenCamera(renderer, camera -> {
            Thread.sleep(settleMillis);
            onMain(() -> {
                camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File saved) {
                        captured.set(saved);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                });
                camera.takePicture(file);
            });
            assertTrue("the capture never reported",
                    finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        });
        assertNotNull("the capture failed", captured.get());
        Bitmap decoded = BitmapFactory.decodeFile(captured.get().getAbsolutePath());
        assertNotNull("the capture wrote something that is not an image", decoded);
        return decoded;
    }

    /** Whether a scene has enough colour in it for removing colour to be visible. */
    private static boolean isColourful(@NonNull Bitmap bitmap) {
        for (int[] point : samplePoints(bitmap)) {
            if (channelSpread(bitmap.getPixel(point[0], point[1])) > COLOUR_SPREAD) {
                return true;
            }
        }
        return false;
    }

    /** Whether every sampled pixel has its three channels equal, within JPEG's rounding. */
    private static boolean isGreyscale(@NonNull Bitmap bitmap) {
        for (int[] point : samplePoints(bitmap)) {
            int spread = channelSpread(bitmap.getPixel(point[0], point[1]));
            if (spread > GREY_TOLERANCE) {
                Log.i(FILTER_TAG, "not grey at " + point[0] + "," + point[1]
                        + ", channels differ by " + spread);
                return false;
            }
        }
        return true;
    }

    private static int channelSpread(int pixel) {
        int high = Math.max(Math.max(Color.red(pixel), Color.green(pixel)), Color.blue(pixel));
        int low = Math.min(Math.min(Color.red(pixel), Color.green(pixel)), Color.blue(pixel));
        return high - low;
    }

    /** A spread of points across the frame, so one flat corner cannot carry the verdict. */
    private static int[][] samplePoints(@NonNull Bitmap bitmap) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        return new int[][] {
                {width / 4, height / 4}, {width / 2, height / 4}, {width * 3 / 4, height / 4},
                {width / 4, height / 2}, {width / 2, height / 2}, {width * 3 / 4, height / 2},
                {width / 4, height * 3 / 4}, {width / 2, height * 3 / 4},
                {width * 3 / 4, height * 3 / 4},
        };
    }

    /** One capture's size as a viewer sees it, how long it took and what it cost. */
    private static final class Capture {
        /** The picture's dimensions once its orientation is applied. */
        final Size size;
        /** From asking for the picture to hearing it was written. */
        final long millis;
        /** The most the app's Java and native heaps grew while it was taken, in megabytes. */
        final long peakMegabytes;

        Capture(@NonNull Size size, long millis, long peakMegabytes) {
            this.size = size;
            this.millis = millis;
            this.peakMegabytes = peakMegabytes;
        }

        @NonNull
        @Override
        public String toString() {
            return size + " in " + millis + " ms, heaps up to " + peakMegabytes + " MB";
        }
    }

    /**
     * One capture, with the given renderer or with none, measured.
     *
     * <p>Orientation is applied rather than ignored, because the two paths record it differently
     * and both are correct: a JPEG straight from the camera is stored in sensor orientation with
     * an Exif tag saying how to turn it, while one drawn through the processor arrives already
     * turned. Comparing the stored buffers would call that a difference; comparing what is
     * displayed is the question actually worth asking.</p>
     */
    @NonNull
    private Capture capture(@Nullable FrameRenderer renderer) throws Exception {
        File file = temporaryFile(".jpg");
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> captured = new AtomicReference<>();
        AtomicLong millis = new AtomicLong();
        AtomicLong peak = new AtomicLong();

        withOpenCamera(renderer, camera -> {
            onMain(() -> {
                camera.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File saved) {
                        captured.set(saved);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                });
            });
            // Settled first, so the heaps measured are the picture's and not the camera's.
            Thread.sleep(1_000);
            HeapSampler sampler = new HeapSampler(finished);
            sampler.start();
            long started = SystemClock.elapsedRealtime();
            onMain(() -> camera.takePicture(file));
            assertTrue("the capture never reported",
                    finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            millis.set(SystemClock.elapsedRealtime() - started);
            sampler.join();
            peak.set(sampler.peakGrowthMegabytes());
        });

        assertNotNull("the capture failed", captured.get());
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(captured.get().getAbsolutePath(), bounds);
        assertTrue("the capture wrote something that is not an image", bounds.outWidth > 0);
        int orientation = new ExifInterface(captured.get().getAbsolutePath()).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        boolean quarterTurned = orientation == ExifInterface.ORIENTATION_ROTATE_90
                || orientation == ExifInterface.ORIENTATION_ROTATE_270
                || orientation == ExifInterface.ORIENTATION_TRANSPOSE
                || orientation == ExifInterface.ORIENTATION_TRANSVERSE;
        Size size = quarterTurned
                ? new Size(bounds.outHeight, bounds.outWidth)
                : new Size(bounds.outWidth, bounds.outHeight);
        return new Capture(size, millis.get(), peak.get());
    }

    /**
     * Watches how far the app's Java and native heaps grow until a capture finishes. Graphics
     * buffers are not counted, which leaves out the camera's and the renderer's surfaces.
     */
    private static final class HeapSampler extends Thread {
        /** How often the heaps are read. */
        private static final long SAMPLE_MILLIS = 10;
        /** Released when the capture finishes. */
        private final CountDownLatch mFinished;
        /** The heaps when sampling started, in bytes. */
        private final long mBaseline = heapBytes();
        /** The most the heaps reached, in bytes. */
        private volatile long mPeak = mBaseline;

        HeapSampler(@NonNull CountDownLatch finished) {
            super("HeapSampler");
            mFinished = finished;
        }

        @Override
        public void run() {
            try {
                do {
                    mPeak = Math.max(mPeak, heapBytes());
                } while (!mFinished.await(SAMPLE_MILLIS, TimeUnit.MILLISECONDS));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        }

        long peakGrowthMegabytes() {
            return (mPeak - mBaseline) / (1024 * 1024);
        }

        private static long heapBytes() {
            Runtime runtime = Runtime.getRuntime();
            return runtime.totalMemory() - runtime.freeMemory() + Debug.getNativeHeapAllocatedSize();
        }
    }

    private static void assertMagenta(@NonNull String what, int pixel) {
        assertEquals(what + " should be opaque", 255, Color.alpha(pixel));
        assertTrue(what + " should be magenta and was "
                        + String.format("#%06X", pixel & 0xFFFFFF),
                Math.abs(Color.red(pixel) - 255) <= TOLERANCE
                        && Color.green(pixel) <= TOLERANCE
                        && Math.abs(Color.blue(pixel) - 255) <= TOLERANCE);
    }

    /**
     * The preview on screen, once the renderer has drawn into it.
     *
     * <p>Waited for rather than taken after a fixed pause, because a camera that has just opened
     * with an effect reconfigures before its first frame, and on a slow device a screenshot taken
     * too early shows only the window behind the view. Both renderers here paint the middle of
     * the picture something lighter than that.</p>
     */
    @NonNull
    private static Bitmap drawnPreview(@NonNull CameraView camera) throws InterruptedException {
        long deadline = SystemClock.uptimeMillis() + PREVIEW_WAIT_MILLIS;
        Bitmap shown = ShownFrames.onScreen(camera);
        while (isUndrawn(shown) && SystemClock.uptimeMillis() < deadline) {
            shown.recycle();
            Thread.sleep(PREVIEW_POLL_MILLIS);
            shown = ShownFrames.onScreen(camera);
        }
        return shown;
    }

    private static boolean isUndrawn(@NonNull Bitmap shown) {
        int middle = shown.getPixel(shown.getWidth() / 2, shown.getHeight() / 2);
        return Math.max(Color.red(middle), Math.max(Color.green(middle), Color.blue(middle)))
                < UNDRAWN_CEILING;
    }

    /**
     * Asserts two frames as shown have the same {@link Quarters} colour in each quarter.
     *
     * <p>Read a quarter of the way in from each edge, which is inside the same quarter of the
     * camera's buffer however much of the frame a preview crops away: every crop here is centred,
     * and the quarters meet at the centre.</p>
     */
    private static void assertSameQuarters(@NonNull String what, @NonNull Bitmap preview,
            @NonNull Bitmap shown) {
        int[] expected = quarters(preview);
        Set<Integer> different = new HashSet<>();
        for (int quarter : expected) {
            different.add(quarter);
        }
        assertEquals("the preview should show four different quarters, and showed "
                + Arrays.toString(expected), 4, different.size());
        assertArrayEquals("the " + what + " should show the quarters where the preview did",
                expected, quarters(shown));
    }

    /** The {@link Quarters} colour in each quarter, top left first, as red + 2 * green. */
    @NonNull
    private static int[] quarters(@NonNull Bitmap bitmap) {
        float[][] points = {{0.25f, 0.25f}, {0.75f, 0.25f}, {0.25f, 0.75f}, {0.75f, 0.75f}};
        int[] quarters = new int[points.length];
        for (int i = 0; i < points.length; i++) {
            int pixel = bitmap.getPixel((int) (points[i][0] * bitmap.getWidth()),
                    (int) (points[i][1] * bitmap.getHeight()));
            assertTrue("a quarter should be lit blue, and was "
                    + String.format("#%06X", pixel & 0xFFFFFF), Color.blue(pixel) > 128);
            quarters[i] = (Color.red(pixel) > 128 ? 1 : 0) + (Color.green(pixel) > 128 ? 2 : 0);
        }
        return quarters;
    }

    private interface CameraAction {
        void run(CameraView camera) throws Exception;
    }

    private void withOpenCamera(@Nullable FrameRenderer renderer, @NonNull CameraAction action)
            throws Exception {
        withOpenCamera(renderer, null, action);
    }

    /**
     * Opens the camera with a renderer set, on a lens if one is named, and runs the action.
     *
     * @return false, having run nothing, when there is no camera facing that way
     */
    private boolean withOpenCamera(@Nullable FrameRenderer renderer,
            @Nullable CameraView.LensFacing lensFacing, @NonNull CameraAction action)
            throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CountDownLatch opened = new CountDownLatch(1);
            AtomicReference<CameraView> held = new AtomicReference<>();
            AtomicReference<Boolean> effects = new AtomicReference<>();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                held.set(camera);
                effects.set(camera.isFrameEffectSupported());
                if (lensFacing != null) {
                    camera.setLensFacing(lensFacing);
                }
                // Set before opening: the renderer is installed with the use cases, and this test
                // is about the pipeline the camera is built with, not about swapping one later.
                camera.setFrameRenderer(renderer);
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override public void onCameraClosed() {}
                        });
                if (camera.isOpen()) opened.countDown();
                else camera.open();
            });

            // A backend or a device without effects is a real configuration, not a failure. This
            // is the only skip here: once effects are reported, they have to work.
            Assume.assumeTrue("this build reports no frame effects",
                    Boolean.TRUE.equals(effects.get()));
            assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                    opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            CameraView camera = held.get();
            assertNotNull(camera);
            // Asked once the camera is open, because CameraX knows its lenses only then.
            AtomicReference<CameraView.LensFacing> opensOn = new AtomicReference<>();
            scenario.onActivity(activity -> opensOn.set(activity.getCameraView().getLensFacing()));
            if (lensFacing != null && opensOn.get() != lensFacing) {
                scenario.onActivity(activity -> {
                    activity.getCameraView().setFrameRenderer(null);
                    activity.getCameraView().close();
                });
                return false;
            }
            onMain(() -> {
                DeviceState.turnTheFlashOff(camera);
                camera.setShutterSoundEnabled(false);
            });
            try {
                action.run(camera);
            } finally {
                scenario.onActivity(activity -> {
                    activity.getCameraView().setFrameRenderer(null);
                    activity.getCameraView().close();
                });
            }
            return true;
        }
    }

    private static File temporaryFile(@NonNull String extension) throws Exception {
        File file = File.createTempFile("effect", extension,
                ApplicationProvider.getApplicationContext().getCacheDir());
        assertTrue(file.delete() || !file.exists());
        return file;
    }
}
