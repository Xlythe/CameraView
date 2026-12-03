package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Environment;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FaceTracker;
import com.xlythe.view.camera.gl.FaceMask;
import com.xlythe.view.camera.gl.FaceTopology;
import com.xlythe.view.camera.gl.TrackedFaces;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Face masks on a real camera, with MediaPipe's real model: the model loads, the mesh comes out
 * of its bundle, the tracker keeps up with the camera's frames on each backend, and a mask laid
 * on a face is drawn on the preview and in the picture where the face is.
 *
 * <p>The model is not in the repository. Push Google's {@code face_landmarker.task} to this test
 * app's external files directory first; without it every test here is skipped. The camera an
 * emulator shows has no face in it, so the drawing is proven with a face laid out by hand from
 * the model's own mesh, and the tracker with how fast it reads frames.</p>
 */
@RunWith(Parameterized.class)
public final class FaceMaskDeviceTest {
    /** Both backends that draw frames, and so can draw a mask. */
    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X);
    }

    /** The backend under test. */
    @Parameterized.Parameter
    public CameraView.Backend backend;

    /** The log tag, for what this measures. */
    private static final String TAG = "FaceMaskDevice";
    /** How long a camera is given to open or a capture to report. */
    private static final long TIMEOUT_SECONDS = 30;
    /** How long the tracker is timed over. */
    private static final long TRACKING_MILLIS = 8_000;
    /** How long a drawn frame is given to reach the screen. */
    private static final long SETTLE_MILLIS = 1_500;
    /** The mask's colour, opaque green, which the emulator's scene has none of. */
    private static final int GREEN = 0xFF00FF00;
    /** The live mask's colour, magenta light, which the portrait's scene has none of. */
    private static final int MAGENTA = 0xFFFF00FF;
    /** How long the live face is filmed: the camera's video runs 12 s, then loops. */
    private static final long LIVE_FILM_MILLIS = 13_000;
    /** How many lit grid pixels a masked face makes on screen at the least. */
    private static final int MASKED_PIXELS = 400;
    /** How far a channel may stray from green, for JPEG and the display's colour handling. */
    private static final int TOLERANCE = 60;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void useTheBackendUnderTest() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeYuvBuffersWork();
        Assume.assumeTrue("MediaPipe needs API 24 and tasks-vision", FaceTracker.isAvailable());
        Assume.assumeTrue("push face_landmarker.task to " + model(), model().isFile());
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** The model, which the canonical mesh is read from: 468 vertices and 898 triangles. */
    @Test
    public void theMeshComesOutOfTheModelBundle() throws IOException {
        FaceTopology topology = topology();

        Log.i(TAG, "canonical mesh: " + topology.getVertexCount() + " vertices, "
                + topology.getTriangleCount() + " triangles");
        assertEquals(468, topology.getVertexCount());
        assertEquals(898, topology.getTriangleCount());
    }

    /**
     * The camera hands the real model every frame it can take, on this backend, and the model
     * keeps up: how many frames a second it reads is logged for the record.
     */
    @Test
    public void theRealModelReadsTheCamerasFrames() throws Exception {
        FaceMask mask = greenMask();
        AtomicInteger frames = new AtomicInteger();
        AtomicInteger faces = new AtomicInteger();
        AtomicLong slowest = new AtomicLong();
        FaceTracker tracker = FaceTracker.create(ApplicationProvider.getApplicationContext(),
                mask, true /* video */, new FaceTracker.Listener() {
                    /** When the last frame's faces arrived. */
                    private long mLast;

                    @Override
                    public void onFaces(@NonNull TrackedFaces found) {
                        long now = SystemClock.elapsedRealtime();
                        if (mLast != 0) {
                            slowest.set(Math.max(slowest.get(), now - mLast));
                        }
                        mLast = now;
                        frames.incrementAndGet();
                        faces.addAndGet(found.getFaces().size());
                    }
                });
        assertNotNull("MediaPipe would not build the landmarker from the real model", tracker);
        try {
            withOpenCamera((scenario, camera) -> {
                AtomicBoolean started = new AtomicBoolean();
                scenario.onActivity(activity -> started.set(
                        activity.getCameraView().startFrameAnalysis(tracker)));
                assertTrue("frame analysis would not start", started.get());
                Thread.sleep(TRACKING_MILLIS);
                scenario.onActivity(activity -> activity.getCameraView().stopFrameAnalysis());
            });
        } finally {
            tracker.close();
        }
        float rate = frames.get() * 1000f / TRACKING_MILLIS;
        Log.i(TAG, String.format(Locale.US, "%s: %d frames read in %d ms (%.1f a second), "
                        + "slowest gap %d ms, %d faces found", backend, frames.get(),
                TRACKING_MILLIS, rate, slowest.get(), faces.get()));
        assertTrue("the model read only " + frames.get() + " frames", frames.get() >= 5);
    }

    /** The mask starts on the camera with the real model, and the camera keeps running. */
    @Test
    public void theMaskStartsWithTheRealModelAndPicturesStillWork() throws Exception {
        FaceMask mask = greenMask();
        AtomicReference<File> captured = new AtomicReference<>();
        withOpenCamera((scenario, camera) -> {
            AtomicBoolean started = new AtomicBoolean();
            scenario.onActivity(activity -> started.set(
                    activity.getCameraView().applyFaceMask(mask)));
            assertTrue("the face mask would not start", started.get());
            Thread.sleep(SETTLE_MILLIS);
            captured.set(takePicture(camera));
            scenario.onActivity(activity -> {
                assertTrue(activity.getCameraView().isShowingFaceMask());
                activity.getCameraView().applyFaceMask(null);
            });
        });
        assertNotNull("the picture failed while the mask was on", captured.get());
    }

    /**
     * A face laid on the frame is drawn there, on the preview and in the picture, and nowhere
     * else: the green square of the mask covers the middle and leaves the edges to the camera.
     */
    @Test
    public void aFaceIsDrawnWhereItIsOnThePreviewAndInThePicture() throws Exception {
        FaceMask mask = greenMask();
        TrackedFaces face = frontalFace(topology(), 0.5f);
        AtomicReference<File> captured = new AtomicReference<>();
        AtomicReference<Bitmap> shown = new AtomicReference<>();
        withOpenCamera((scenario, camera) -> {
            // Set as the renderer, not entered, so the tracker's empty frames do not take the
            // hand-made face off.
            scenario.onActivity(activity -> activity.getCameraView().setFrameRenderer(mask));
            mask.setFaces(face);
            Thread.sleep(SETTLE_MILLIS);
            shown.set(ShownFrames.onScreen(camera));
            save(shown.get(), "face-mask-" + backend + "-preview.png");
            captured.set(takePicture(camera));
        });
        assertNotNull("the picture failed", captured.get());
        Bitmap picture = ShownFrames.ofPicture(captured.get());
        save(picture, "face-mask-" + backend + "-picture.png");
        try {
            assertGreenOnlyInTheMiddle("the preview", shown.get());
            assertGreenOnlyInTheMiddle("the picture", picture);
        } finally {
            shown.get().recycle();
            picture.recycle();
        }
    }

    /**
     * A real face, live: the emulator's camera plays a video of MediaPipe's sample portrait that
     * slides in, turns a little and slides out (run with {@code -e liveFace true}; elsewhere it is
     * skipped). The mask comes onto the face once it is found and goes once it leaves, on the
     * preview and in a picture, and again after the camera closes and opens. A frame every
     * 100 ms is kept in Pictures/live-face-BACKEND for the proof's video.
     */
    @Test
    public void aLiveFaceIsFoundAndMasked() throws Exception {
        Assume.assumeTrue("needs a face in front of the camera: -e liveFace true", "true".equals(
                InstrumentationRegistry.getArguments().getString("liveFace")));
        FaceMask mask = lightMask();
        AtomicReference<File> captured = new AtomicReference<>();
        List<Integer> lit = new ArrayList<>();
        List<Integer> litAfterReopen = new ArrayList<>();
        AtomicInteger pictureLit = new AtomicInteger(-1);
        withOpenCamera((scenario, camera) -> {
            AtomicBoolean started = new AtomicBoolean();
            scenario.onActivity(activity -> started.set(activity.getCameraView()
                    .applyFaceMask(mask)));
            assertTrue("the mask started", started.get());
            film(camera, "live-face-" + backend, LIVE_FILM_MILLIS, lit);

            // A picture once the face is masked on screen.
            long deadline = SystemClock.elapsedRealtime() + LIVE_FILM_MILLIS;
            while (SystemClock.elapsedRealtime() < deadline) {
                Bitmap now = ShownFrames.onScreen(camera);
                int count = litPixels(now);
                now.recycle();
                if (count > MASKED_PIXELS) {
                    captured.set(takePicture(camera));
                    break;
                }
                Thread.sleep(50);
            }

            // Closed and opened again with the mask still on, as a lifecycle does.
            CountDownLatch reopened = new CountDownLatch(1);
            scenario.onActivity(activity -> {
                CameraView view = activity.getCameraView();
                view.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override public void onCameraOpened() {
                                reopened.countDown();
                            }

                            @Override public void onCameraClosed() {}
                        });
                view.close();
                view.open();
            });
            assertTrue("reopened", reopened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            film(camera, "live-face-" + backend + "-reopened", LIVE_FILM_MILLIS, litAfterReopen);
        });
        if (captured.get() != null) {
            Bitmap picture = ShownFrames.ofPicture(captured.get());
            pictureLit.set(litPixels(picture));
            save(picture, "live-face-" + backend + "-picture.png");
            picture.recycle();
        }
        Log.i(TAG, backend + " live face: lit pixels per frame " + lit + "; after reopening "
                + litAfterReopen + "; picture " + pictureLit.get());
        assertTrue("the face was masked", Collections.max(lit) > MASKED_PIXELS);
        assertTrue("and unmasked once it left", Collections.min(lit) < MASKED_PIXELS / 10);
        assertTrue("masked again after reopening",
                Collections.max(litAfterReopen) > MASKED_PIXELS);
        assertNotNull("a picture was taken while masked", captured.get());
        assertTrue("the picture has the mask", pictureLit.get() > MASKED_PIXELS / 4);
    }

    /** Keeps a frame of the preview every 100 ms for a while, counting the mask's light in each. */
    private static void film(@NonNull CameraView camera, @NonNull String name, long millis,
            @NonNull List<Integer> lit) throws InterruptedException {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = new File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES),
                name);
        assertTrue(directory.isDirectory() || directory.mkdirs());
        long start = SystemClock.elapsedRealtime();
        int index = 0;
        while (SystemClock.elapsedRealtime() - start < millis) {
            long frameStart = SystemClock.elapsedRealtime();
            Bitmap shown = ShownFrames.onScreen(camera);
            lit.add(litPixels(shown));
            Bitmap small = Bitmap.createScaledBitmap(shown, 360,
                    Math.max(1, shown.getHeight() * 360 / shown.getWidth()), true);
            File file = new File(directory,
                    String.format(Locale.US, "%04d-%d.jpg", index++, frameStart - start));
            try (FileOutputStream out = new FileOutputStream(file)) {
                small.compress(Bitmap.CompressFormat.JPEG, 85, out);
            } catch (IOException e) {
                Log.w(TAG, "Unable to keep a frame", e);
            }
            small.recycle();
            shown.recycle();
            Thread.sleep(Math.max(0, 100 - (SystemClock.elapsedRealtime() - frameStart)));
        }
    }

    /**
     * How many pixels, on a sparse grid, are lit by the mask: magenta screened over skin keeps the
     * skin's green and raises its red and blue to full, which nothing in the portrait's scene is.
     */
    private static int litPixels(@NonNull Bitmap bitmap) {
        int count = 0;
        for (int y = 0; y < bitmap.getHeight(); y += 4) {
            for (int x = 0; x < bitmap.getWidth(); x += 4) {
                int pixel = bitmap.getPixel(x, y);
                if (Color.red(pixel) >= 235 && Color.blue(pixel) >= 235
                        && Color.green(pixel) <= 200) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * A mask of magenta light, screened onto the face as light is added to a picture: the face
     * keeps its own shading and glows, rather than being painted over.
     */
    @NonNull
    private static FaceMask lightMask() {
        Bitmap texture = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
        texture.eraseColor(MAGENTA);
        FaceMask mask = new FaceMask(texture);
        mask.setBlendMode(FaceMask.BLEND_SCREEN);
        mask.setModel(model());
        return mask;
    }

    /** Asserts the face's middle is green and the frame's corners are not. */
    private static void assertGreenOnlyInTheMiddle(@NonNull String what, @NonNull Bitmap bitmap) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int middle = bitmap.getPixel(width / 2, height / 2);
        assertTrue(what + "'s middle should be the mask, was #" + Integer.toHexString(middle),
                isGreen(middle));
        int[][] corners = {{width / 20, height / 20}, {width * 19 / 20, height / 20},
                {width / 20, height * 19 / 20}, {width * 19 / 20, height * 19 / 20}};
        for (int[] corner : corners) {
            int pixel = bitmap.getPixel(corner[0], corner[1]);
            assertTrue(what + " at " + corner[0] + "," + corner[1] + " should be the camera, was #"
                    + Integer.toHexString(pixel), !isGreen(pixel));
        }
    }

    private static boolean isGreen(int pixel) {
        return Math.abs(Color.red(pixel) - Color.red(GREEN)) <= TOLERANCE
                && Math.abs(Color.green(pixel) - Color.green(GREEN)) <= TOLERANCE
                && Math.abs(Color.blue(pixel) - Color.blue(GREEN)) <= TOLERANCE;
    }

    /**
     * A face looking straight at the camera, laid out from the mesh's own texture coordinates
     * about the middle of the frame, which is how the texture's layout unwraps a frontal face.
     *
     * @param size the share of the frame's width and height the face spans
     */
    @NonNull
    private static TrackedFaces frontalFace(@NonNull FaceTopology topology, float size) {
        float[] face = new float[topology.getVertexCount() * TrackedFaces.FLOATS_PER_LANDMARK];
        for (int v = 0; v < topology.getVertexCount(); v++) {
            face[v * 3] = 0.5f + (topology.getU(v) - 0.5f) * size;
            face[v * 3 + 1] = 0.5f + (topology.getV(v) - 0.5f) * size;
        }
        List<float[]> faces = Collections.singletonList(face);
        return new TrackedFaces(topology, faces, 480, 640, false, 0L);
    }

    /** A mask of opaque green, so where it is drawn is plain to see. */
    @NonNull
    private static FaceMask greenMask() {
        Bitmap texture = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
        texture.eraseColor(GREEN);
        FaceMask mask = new FaceMask(texture);
        mask.setModel(model());
        return mask;
    }

    @NonNull
    private static FaceTopology topology() throws IOException {
        try (InputStream input = new FileInputStream(model())) {
            return FaceTopology.read(input);
        }
    }

    /** Where the model is pushed: the test app's external files, which it reads unasked. */
    @NonNull
    private static File model() {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(null);
        return new File(directory == null ? context.getFilesDir() : directory,
                "face_landmarker.task");
    }

    /** Keeps a bitmap beside the model, for the proof to pull off the device. */
    private static void save(@NonNull Bitmap bitmap, @NonNull String name) {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES);
        if (directory == null) {
            return;
        }
        try (FileOutputStream out = new FileOutputStream(new File(directory, name))) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        } catch (IOException e) {
            Log.w(TAG, "Unable to keep " + name, e);
        }
    }

    /** Takes a picture and returns the file, or null if the capture failed. */
    @Nullable
    private static File takePicture(@NonNull CameraView camera) throws Exception {
        File file = File.createTempFile("masked", ".jpg",
                ApplicationProvider.getApplicationContext().getCacheDir());
        assertTrue(file.delete() || !file.exists());
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> captured = new AtomicReference<>();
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
        assertTrue("the capture never reported", finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        return captured.get();
    }

    /** What a test does with the camera once it is open. */
    private interface CameraAction {
        void run(@NonNull ActivityScenario<CameraTestActivity> scenario,
                @NonNull CameraView camera) throws Exception;
    }

    /** Opens the camera and runs the action. */
    private void withOpenCamera(@NonNull CameraAction action) throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CountDownLatch opened = new CountDownLatch(1);
            AtomicReference<CameraView> held = new AtomicReference<>();
            AtomicBoolean effects = new AtomicBoolean();
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                held.set(camera);
                effects.set(camera.isFrameEffectSupported());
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
            Assume.assumeTrue("this build reports no frame effects", effects.get());
            assertTrue("the camera did not open " + DeviceState.whyTheCameraMightNotOpen(),
                    opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            CameraView camera = held.get();
            assertNotNull(camera);
            DeviceState.turnTheFlashOff(camera);
            try {
                action.run(scenario, camera);
            } finally {
                scenario.onActivity(activity -> {
                    CameraView view = activity.getCameraView();
                    view.applyFaceMask(null);
                    view.stopFrameAnalysis();
                    view.setFrameRenderer(null);
                    view.close();
                });
            }
        }
    }
}
