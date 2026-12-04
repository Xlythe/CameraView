package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.opengl.Matrix;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FaceTracker;
import com.xlythe.view.camera.gl.FaceMask;
import com.xlythe.view.camera.gl.FaceProp;
import com.xlythe.view.camera.gl.FacePropGeometry;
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
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Props on a real camera, with MediaPipe's real model: a head turning in front of the camera
 * wears a halo, the front of which crosses the forehead while the back passes behind the head,
 * in the preview and in the picture; and the head pose the real model reports puts its own
 * canonical face where it found the face's landmarks.
 *
 * <p>The model isn't in the repository: push Google's {@code face_landmarker.task} to this test
 * app's external files directory, or every test here is skipped. The camera an emulator shows
 * has no face in it, so the turning head is laid out from the model's own canonical face through
 * each pose, and its preview frames are kept under {@code frames} for a person to look at. The
 * pose check needs a photo of a face, {@code face.jpg}, beside the model, and is skipped
 * without one; it keeps no image.</p>
 */
@RunWith(Parameterized.class)
public final class FacePropDeviceTest {
    /** Both backends that draw frames, and so can draw a prop. */
    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X);
    }

    /** The backend under test. */
    @Parameterized.Parameter
    public CameraView.Backend backend;

    private static final String TAG = "FacePropDevice";
    private static final long TIMEOUT_SECONDS = 30;
    /** How long a pose is given to reach the screen. */
    private static final long SETTLE_MILLIS = 400;
    /** How far the head is from the camera, in centimetres. */
    private static final float DISTANCE = 42f;
    /**
     * How far the head tips back, in degrees, so the camera sees the halo from below: its front
     * crosses the forehead and its back passes behind the face.
     */
    private static final float TILT = -14f;
    /** The halo's colour, which neither scene has. */
    private static final int GOLD = Color.rgb(255, 200, 40);
    /** The face's colour, so the face shows where the halo doesn't. */
    private static final int TEAL = Color.argb(150, 0, 180, 170);
    /** The halo: around the head at the forehead's height, wider than the head. */
    private static final float HALO_HEIGHT = 5f;
    private static final float HALO_DEPTH = -1f;
    private static final float HALO_RADIUS = 10f;
    private static final float HALO_TUBE = 0.7f;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void useTheBackendUnderTest() {
        DeviceState.assumeATestableCamera();
        Assume.assumeTrue("MediaPipe needs API 24 and tasks-vision", FaceTracker.isAvailable());
        Assume.assumeTrue("push face_landmarker.task to " + file("face_landmarker.task"),
                file("face_landmarker.task").isFile());
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /**
     * A head turning from one side to the other wears its halo: in the picture, the front of the
     * halo crosses the forehead, and the back of it, behind the head, is hidden by the face.
     */
    @Test
    public void aTurningHeadWearsItsHaloInFrontAndBehind() throws Exception {
        FaceTopology topology = topology();
        FaceMask mask = new FaceMask(faceTexture());
        mask.setModel(file("face_landmarker.task"));
        mask.setProp(halo());
        mask.setDurationScale(0f);
        AtomicReference<File> captured = new AtomicReference<>();
        withOpenCamera((scenario, camera) -> {
            scenario.onActivity(activity -> activity.getCameraView().setFrameRenderer(mask));
            int frame = 0;
            for (int yaw = -50; yaw <= 50; yaw += 5) {
                mask.setFaces(head(topology, yaw, TILT));
                Thread.sleep(SETTLE_MILLIS);
                Bitmap shown = ShownFrames.onScreen(camera);
                ShownFrames.save(shown, String.format(Locale.US, "prop-%s-%02d", backend,
                        frame++));
                shown.recycle();
            }
            mask.setFaces(head(topology, 0, TILT));
            Thread.sleep(SETTLE_MILLIS);
            captured.set(takePicture(camera));
        });
        assertNotNull("the picture failed", captured.get());
        Bitmap picture = ShownFrames.ofPicture(captured.get());
        ShownFrames.save(picture, "prop-" + backend + "-picture");
        try {
            TrackedFaces faces = head(topology, 0, TILT);
            float[] matrix = FacePropGeometry.faceToClip(faces.getTransforms().get(0), faces,
                    picture.getWidth(), picture.getHeight(), 1f);
            int[] front = pixelOf(matrix, picture, 0f, HALO_HEIGHT, HALO_DEPTH + HALO_RADIUS);
            int[] back = pixelOf(matrix, picture, 0f, HALO_HEIGHT, HALO_DEPTH - HALO_RADIUS);
            int frontColour = picture.getPixel(front[0], front[1]);
            int backColour = picture.getPixel(back[0], back[1]);
            Log.i(TAG, backend + " picture " + picture.getWidth() + "x" + picture.getHeight()
                    + ": the halo's front at " + Arrays.toString(front) + " is #"
                    + Integer.toHexString(frontColour) + ", its back at " + Arrays.toString(back)
                    + " is #" + Integer.toHexString(backColour));
            assertTrue(backend + ": the front of the halo crosses the forehead, but there was #"
                    + Integer.toHexString(frontColour), isGold(frontColour));
            assertTrue(backend + ": the face hides the back of the halo, but there was #"
                    + Integer.toHexString(backColour), !isGold(backColour));
        } finally {
            picture.recycle();
        }
    }

    /**
     * The pose the real model reports for a face puts the model's own canonical face where it
     * found that face's landmarks, through MediaPipe's camera: which is what places a prop on
     * the head. Measured as the landmarks' mean distance from where the pose puts them, as a
     * share of the face's width.
     */
    @Test
    public void theRealModelsPosePutsTheCanonicalFaceOnItsLandmarks() throws Exception {
        File photo = file("face.jpg");
        Assume.assumeTrue("push a photo of a face to " + photo, photo.isFile());
        Bitmap bitmap = BitmapFactory.decodeFile(photo.getPath());
        assertNotNull(bitmap);
        FaceMask mask = new FaceMask(faceTexture());
        mask.setModel(file("face_landmarker.task"));
        FaceTracker tracker = FaceTracker.create(ApplicationProvider.getApplicationContext(),
                mask, false /* video */, null);
        assertNotNull("MediaPipe would not load the model", tracker);
        TrackedFaces faces;
        try {
            faces = tracker.findFaces(bitmap);
        } finally {
            tracker.close();
        }
        assertEquals("one face in the photo", 1, faces.getFaces().size());
        float[] transform = faces.getTransforms().get(0);
        assertEquals("the model gave a pose", TrackedFaces.MATRIX_SIZE, transform.length);
        float error = poseError(faces, transform);
        float[] transposed = new float[16];
        Matrix.transposeM(transposed, 0, transform, 0);
        Log.i(TAG, String.format(Locale.US, "pose %s; mean landmark error %.4f of the face's"
                + " width, transposed %.4f", Arrays.toString(transform), error,
                poseError(faces, transposed)));
        assertTrue("the canonical face lands " + error + " of the face's width from the"
                + " landmarks", error < 0.08f);
    }

    /** How far, on average, the pose puts the canonical face from the face's landmarks. */
    private static float poseError(@NonNull TrackedFaces faces, @NonNull float[] transform) {
        FaceTopology topology = faces.getTopology();
        float[] matrix = FacePropGeometry.faceToClip(transform, faces, faces.getFrameWidth(),
                faces.getFrameHeight(), 1f);
        float[] projected = new float[topology.getVertexCount()
                * FacePropGeometry.FLOATS_PER_PROJECTED];
        FacePropGeometry.project(matrix, topology.getPositions(), projected);
        float[] landmarks = faces.getFaces().get(0);
        float width = faces.getFrameWidth();
        float height = faces.getFrameHeight();
        double sum = 0;
        for (int v = 0; v < topology.getVertexCount(); v++) {
            float dx = (projected[v * 3] - landmarks[v * 3]) * width;
            float dy = (projected[v * 3 + 1] - landmarks[v * 3 + 1]) * height;
            sum += Math.hypot(dx, dy);
        }
        // The sides of the face: landmarks 234 and 454.
        float faceWidth = (float) Math.hypot((landmarks[454 * 3] - landmarks[234 * 3]) * width,
                (landmarks[454 * 3 + 1] - landmarks[234 * 3 + 1]) * height);
        return (float) (sum / topology.getVertexCount() / faceWidth);
    }

    /**
     * A head {@link #DISTANCE} from the camera, turned and tilted, with its landmarks where its
     * own pose puts the canonical face, as the model reports a face.
     */
    @NonNull
    private static TrackedFaces head(@NonNull FaceTopology topology, float yaw, float pitch) {
        float[] pose = new float[16];
        Matrix.setIdentityM(pose, 0);
        Matrix.translateM(pose, 0, 0f, 0f, -DISTANCE);
        Matrix.rotateM(pose, 0, pitch, 1f, 0f, 0f);
        Matrix.rotateM(pose, 0, yaw, 0f, 1f, 0f);
        TrackedFaces posed = new TrackedFaces(topology,
                Collections.singletonList(new float[topology.getVertexCount() * 3]), null,
                Collections.singletonList(pose), 480, 640, false, 0L);
        float[] matrix = FacePropGeometry.faceToClip(pose, posed, 480, 640, 1f);
        float[] projected = new float[topology.getVertexCount()
                * FacePropGeometry.FLOATS_PER_PROJECTED];
        FacePropGeometry.project(matrix, topology.getPositions(), projected);
        float[] landmarks = new float[topology.getVertexCount() * 3];
        for (int v = 0; v < topology.getVertexCount(); v++) {
            landmarks[v * 3] = projected[v * 3];
            landmarks[v * 3 + 1] = projected[v * 3 + 1];
            // Depth on about the scale of x, smaller nearer, as the model reports it.
            landmarks[v * 3 + 2] = (projected[v * 3 + 2] - DISTANCE) / 20f;
        }
        return new TrackedFaces(topology, Collections.singletonList(landmarks), null,
                Collections.singletonList(pose), 480, 640, false, 0L);
    }

    /** A ring of gold round the head at the forehead's height. */
    @NonNull
    private static FaceProp halo() {
        int around = 64;
        int across = 8;
        float[] positions = new float[around * across * 3];
        float[] coordinates = new float[around * across * 2];
        for (int i = 0; i < around; i++) {
            double a = 2 * Math.PI * i / around;
            for (int j = 0; j < across; j++) {
                double b = 2 * Math.PI * j / across;
                double r = HALO_RADIUS + HALO_TUBE * Math.cos(b);
                int at = i * across + j;
                positions[at * 3] = (float) (r * Math.sin(a));
                positions[at * 3 + 1] = (float) (HALO_HEIGHT + HALO_TUBE * Math.sin(b));
                positions[at * 3 + 2] = (float) (HALO_DEPTH + r * Math.cos(a));
                coordinates[at * 2] = 0.5f;
                coordinates[at * 2 + 1] = 0.5f;
            }
        }
        short[] triangles = new short[around * across * 6];
        int t = 0;
        for (int i = 0; i < around; i++) {
            for (int j = 0; j < across; j++) {
                int a = i * across + j;
                int b = ((i + 1) % around) * across + j;
                int c = ((i + 1) % around) * across + (j + 1) % across;
                int d = i * across + (j + 1) % across;
                triangles[t++] = (short) a;
                triangles[t++] = (short) b;
                triangles[t++] = (short) c;
                triangles[t++] = (short) a;
                triangles[t++] = (short) c;
                triangles[t++] = (short) d;
            }
        }
        Bitmap texture = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
        texture.eraseColor(GOLD);
        return new FaceProp(positions, coordinates, triangles, texture);
    }

    /** The face's texture: the sample's wireframe if it was pushed beside the model, or teal. */
    @NonNull
    private static Bitmap faceTexture() {
        File wire = file("face_mask_wire.png");
        Bitmap texture = wire.isFile() ? BitmapFactory.decodeFile(wire.getPath()) : null;
        if (texture != null) {
            return texture;
        }
        Bitmap teal = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888);
        teal.eraseColor(TEAL);
        return teal;
    }

    /** Where a point of the canonical face's space lands in the picture, in pixels. */
    @NonNull
    private static int[] pixelOf(@NonNull float[] matrix, @NonNull Bitmap picture, float x,
            float y, float z) {
        float[] projected = new float[3];
        FacePropGeometry.project(matrix, new float[] {x, y, z}, projected);
        return new int[] {
            Math.round(projected[0] * (picture.getWidth() - 1)),
            Math.round(projected[1] * (picture.getHeight() - 1))
        };
    }

    private static boolean isGold(int colour) {
        return Color.red(colour) > 200 && Color.green(colour) > 150
                && Color.blue(colour) < 120;
    }

    @NonNull
    private static FaceTopology topology() throws IOException {
        try (InputStream input = new FileInputStream(file("face_landmarker.task"))) {
            return FaceTopology.read(input);
        }
    }

    /** A file pushed to the test app's external files, which it reads unasked. */
    @NonNull
    private static File file(@NonNull String name) {
        Context context = ApplicationProvider.getApplicationContext();
        File directory = context.getExternalFilesDir(null);
        return new File(directory == null ? context.getFilesDir() : directory, name);
    }

    /** Takes a picture and returns the file, or null if the capture failed. */
    @Nullable
    private static File takePicture(@NonNull CameraView camera) throws Exception {
        File file = File.createTempFile("prop", ".jpg",
                ApplicationProvider.getApplicationContext().getCacheDir());
        assertTrue(file.delete() || !file.exists());
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> captured = new AtomicReference<>();
        DeviceState.onMain(() -> camera.setOnImageCapturedListener(
                new CameraView.OnImageCapturedListener() {
                    @Override public void onImageConfirmation() {}

                    @Override public void onImageCaptured(File saved) {
                        captured.set(saved);
                        finished.countDown();
                    }

                    @Override public void onFailure() {
                        finished.countDown();
                    }
                }));
        DeviceState.onMain(() -> camera.takePicture(file));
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
            DeviceState.onMain(() -> camera.setShutterSoundEnabled(false));
            try {
                action.run(scenario, camera);
            } finally {
                scenario.onActivity(activity -> {
                    CameraView view = activity.getCameraView();
                    view.setFrameRenderer(null);
                    view.close();
                });
            }
        }
    }
}
