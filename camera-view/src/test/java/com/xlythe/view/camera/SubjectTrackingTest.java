package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.Camera;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.List;

/**
 * A tap that follows a subject, end to end on the original camera API: preview frames in, the
 * subject's box out to the app, and the camera's focus and metering areas kept on it.
 *
 * <p>The old API is the backend whose frames a unit test can produce, through the preview
 * callback; the others take the same frames from frame analysis, and their focus areas are tested
 * on their own.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {ShadowAvailableTextureView.class})
public class SubjectTrackingTest {
    private static final int VIEW_WIDTH = 1080;
    private static final int VIEW_HEIGHT = 1920;

    /** The side of the textured square the scene's subject is, in frame pixels. */
    private static final int SUBJECT_SIZE = 100;

    /** How long a frame may take to come back from the tracking thread. */
    private static final long FRAME_TIMEOUT_MILLIS = 5000;

    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private Camera camera;
    private int frameWidth;
    private int frameHeight;
    private final List<RectF> tracked = new ArrayList<>();
    private int lost;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        info.orientation = 90;
        ShadowCamera.addCameraInfo(0, info);
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        cameraView = FakeCamera2.laidOutCameraView(context, VIEW_WIDTH, VIEW_HEIGHT);
    }

    @After
    public void tearDown() {
        cameraView.close();
        idle();
        cameraView.release();
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
    }

    @Test
    public void aTappedSubjectIsFollowedAndKeptInFocus() throws Exception {
        openWithAreas("auto,continuous-picture", "auto");
        listen();
        Scene scene = new Scene(frameWidth, frameHeight);
        scene.subjectX = frameWidth * 0.4f;
        scene.subjectY = frameHeight * 0.6f;
        float[] tap = onView(scene.subjectX, scene.subjectY);

        tap(tap[0], tap[1]);
        deliver(scene);
        assertEquals("the first frame picks the subject", 1, tracked.size());
        assertNear(tap, tracked.get(0));

        for (int i = 0; i < 8; i++) {
            scene.subjectX += 6;
            scene.subjectY -= 4;
            deliver(scene);
        }
        assertEquals(9, tracked.size());
        assertNear(onView(scene.subjectX, scene.subjectY), tracked.get(tracked.size() - 1));
        assertEquals(0, lost);

        Camera.Parameters parameters = camera.getParameters();
        assertEquals("continuous focus follows the area by itself",
                Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE, parameters.getFocusMode());
        Rect area = parameters.getFocusAreas().get(0).rect;
        Rect expected = SubjectTracking.toFocusArea(new RectF(
                scene.subjectX - SUBJECT_SIZE / 2f, scene.subjectY - SUBJECT_SIZE / 2f,
                scene.subjectX + SUBJECT_SIZE / 2f, scene.subjectY + SUBJECT_SIZE / 2f),
                frameWidth, frameHeight);
        assertTrue("the focus area is on the subject: " + area + " for " + expected,
                Rect.intersects(area, expected));
        assertEquals(area, parameters.getMeteringAreas().get(0).rect);
    }

    @Test
    public void aSubjectThatLeavesIsLostAndFocusGoesBack() throws Exception {
        openWithAreas("auto,continuous-picture", "auto");
        listen();
        Scene scene = new Scene(frameWidth, frameHeight);
        scene.subjectX = frameWidth / 2f;
        scene.subjectY = frameHeight / 2f;
        float[] tap = onView(scene.subjectX, scene.subjectY);
        tap(tap[0], tap[1]);
        deliver(scene);
        assertEquals(1, tracked.size());

        scene.subjectVisible = false;
        for (int i = 0; i <= SubjectTracker.MAX_MISSES && lost == 0; i++) {
            deliver(scene);
        }

        assertEquals(1, lost);
        Camera.Parameters parameters = camera.getParameters();
        assertEquals("the camera's own focus mode is back", "auto", parameters.getFocusMode());
        assertNull("and its areas are its own choice again", parameters.getFocusAreas());
    }

    /** A tap on something flat has nothing to follow, so it focuses there once, as without one. */
    @Test
    public void aTapOnNothingFocusesOnce() throws Exception {
        openWithAreas("auto,continuous-picture", "auto");
        listen();
        List<RectF> focused = new ArrayList<>();
        cameraView.setFocusListener(new CameraView.FocusListener() {
            @Override
            public void onFocusRequested(@NonNull RectF area) {
                focused.add(area);
            }

            @Override
            public void onFocusCompleted(@NonNull RectF area, boolean locked) {}
        });
        Scene scene = new Scene(frameWidth, frameHeight);
        scene.subjectVisible = false;

        tap(VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f);
        deliverUntil(scene, () -> !focused.isEmpty());

        assertTrue(tracked.isEmpty());
        assertEquals("nothing was shown, so nothing is lost", 0, lost);
        assertEquals(1, focused.size());
        assertEquals(VIEW_WIDTH / 2f, focused.get(0).centerX(), 2f);
        assertEquals(VIEW_HEIGHT / 2f, focused.get(0).centerY(), 2f);
    }

    /** A tap on nothing that replaces a followed subject takes that subject's box away. */
    @Test
    public void aTapOnNothingLosesTheSubjectItReplaces() throws Exception {
        openWithAreas("auto,continuous-picture", "auto");
        listen();
        Scene scene = new Scene(frameWidth, frameHeight);
        scene.subjectX = frameWidth * 0.3f;
        scene.subjectY = frameHeight * 0.3f;
        float[] subject = onView(scene.subjectX, scene.subjectY);
        tap(subject[0], subject[1]);
        deliver(scene);
        assertEquals(1, tracked.size());

        // The far corner of the frame is flat background.
        float[] flat = onView(frameWidth * 0.85f, frameHeight * 0.85f);
        tap(flat[0], flat[1]);
        deliverUntil(scene, () -> lost > 0);

        assertEquals(1, lost);
        assertFalse(subjectTracking().isTracking());
    }

    /** Without a listener a tap is the usual single focus, and no frames are read. */
    @Test
    public void withoutAListenerNoFramesAreRead() {
        openWithAreas("auto,continuous-picture", "auto");
        assertFalse(subjectTracking().isReadingFrames());

        listen();
        assertTrue("a listener starts the frames, so the first tap is answered at once",
                subjectTracking().isReadingFrames());

        cameraView.setSubjectTrackingListener(null);
        assertFalse(subjectTracking().isReadingFrames());
    }

    /** A subject seen through one lens is not in the other's frames. */
    @Test
    public void aLensSwitchLosesTheSubject() throws Exception {
        openWithAreas("auto,continuous-picture", "auto");
        listen();
        Scene scene = new Scene(frameWidth, frameHeight);
        scene.subjectX = frameWidth / 2f;
        scene.subjectY = frameHeight / 2f;
        float[] tap = onView(scene.subjectX, scene.subjectY);
        tap(tap[0], tap[1]);
        deliver(scene);
        assertEquals(1, tracked.size());

        cameraView.toggleCamera();
        idle();

        assertEquals("a lens switch loses the subject", 1, lost);
        assertFalse(subjectTracking().isReadingFrames());
    }

    /** A plugged-in camera coming back changes lens as a toggle does, and loses the subject. */
    @Test
    public void aCameraComingBackLosesTheSubject() throws Exception {
        openWithAreas("auto,continuous-picture", "auto");
        listen();
        Scene scene = new Scene(frameWidth, frameHeight);
        scene.subjectX = frameWidth / 2f;
        scene.subjectY = frameHeight / 2f;
        float[] tap = onView(scene.subjectX, scene.subjectY);
        tap(tap[0], tap[1]);
        deliver(scene);
        assertEquals(1, tracked.size());
        // The app asked for the front camera, which has just come back.
        ReflectionHelpers.setField(cameraView, "mRequestedLensFacing",
                CameraView.LensFacing.FRONT);
        Camera.CameraInfo front = new Camera.CameraInfo();
        front.facing = Camera.CameraInfo.CAMERA_FACING_FRONT;
        front.orientation = 270;
        ShadowCamera.addCameraInfo(1, front);

        ((CameraView) cameraView).onCamerasChanged();
        idle();

        assertEquals("a lens change loses the subject", 1, lost);
        assertFalse(subjectTracking().isReadingFrames());
    }

    @Test
    public void aCameraWithoutAreasCannotTrack() {
        openWithAreas("auto", null);
        Camera.Parameters parameters = camera.getParameters();
        parameters.set("max-num-focus-areas", "0");
        parameters.set("max-num-metering-areas", "0");
        camera.setParameters(parameters);

        assertFalse(cameraView.isSubjectTrackingSupported());
        listen();
        assertFalse(subjectTracking().isReadingFrames());
    }

    @Test
    public void aTrackedSubjectMapsOntoTheViewAsThePreviewShowsIt() {
        SubjectTracking.FrameShape back = new SubjectTracking.FrameShape(640, 480, 90, false);
        SubjectTracking.Geometry portrait = new SubjectTracking.Geometry(1080, 1920, 0);
        Matrix matrix = SubjectTracking.frameToView(back, portrait);
        float[] point = {320, 240, 320, 0};
        matrix.mapPoints(point);
        assertEquals("the middle stays in the middle", 540, point[0], 0.5f);
        assertEquals(960, point[1], 0.5f);
        assertTrue("a back sensor's top is the view's right: " + point[2], point[2] > 1080);
        assertEquals(960, point[3], 0.5f);

        // A front lens mounted at 270 degrees is mirrored, then turned a quarter clockwise, as the
        // old API's documentation has its preview drawn: the sensor's first pixel lands at the
        // view's bottom right, where turning alone would put it at the bottom left.
        SubjectTracking.FrameShape front = new SubjectTracking.FrameShape(640, 480, 270, true);
        point = new float[] {0, 0};
        SubjectTracking.frameToView(front, portrait).mapPoints(point);
        assertTrue("on the right: " + point[0], point[0] > 1080);
        assertEquals("at the bottom", 1920, point[1], 0.5f);
    }

    @Test
    public void focusAreasCoverTheFrameFromCornerToCorner() {
        assertEquals(new Rect(-1000, -1000, 1000, 1000),
                SubjectTracking.toFocusArea(new RectF(0, 0, 640, 480), 640, 480));
        assertEquals(new Rect(-500, 0, 0, 500),
                SubjectTracking.toFocusArea(new RectF(160, 240, 320, 360), 640, 480));
        Rect point = SubjectTracking.toFocusArea(new RectF(640, 480, 640, 480), 640, 480);
        assertFalse("never empty, which a camera refuses", point.isEmpty());
    }

    @Test
    public void aStillSubjectKeepsTheAreaItHas() {
        Rect area = new Rect(-100, -100, 100, 100);
        assertTrue(SubjectTracking.shouldMoveArea(null, area, 0));
        assertFalse("too soon after the last",
                SubjectTracking.shouldMoveArea(area, new Rect(200, 200, 400, 400), 10));
        assertFalse("barely moved", SubjectTracking.shouldMoveArea(area,
                new Rect(-90, -90, 110, 110), SubjectTracking.MIN_AREA_INTERVAL_MILLIS));
        assertTrue("moved", SubjectTracking.shouldMoveArea(area,
                new Rect(0, 0, 200, 200), SubjectTracking.MIN_AREA_INTERVAL_MILLIS));
        assertTrue("grew", SubjectTracking.shouldMoveArea(area,
                new Rect(-150, -150, 150, 150), SubjectTracking.MIN_AREA_INTERVAL_MILLIS));
    }

    private void openWithAreas(String focusModes, String focusMode) {
        cameraView.open();
        idle();
        assertTrue(cameraView.isOpen());
        assertEquals(CameraView.Backend.LEGACY, cameraView.getBackend());
        camera = ReflectionHelpers.getField(
                ReflectionHelpers.getField(cameraView, "mCameraModule"), "mCamera");
        Camera.Parameters parameters = camera.getParameters();
        parameters.set("max-num-focus-areas", "1");
        parameters.set("max-num-metering-areas", "1");
        parameters.set("focus-mode-values", focusModes);
        if (focusMode != null) {
            parameters.setFocusMode(focusMode);
        }
        camera.setParameters(parameters);
        Camera.Size size = camera.getParameters().getPreviewSize();
        frameWidth = size.width;
        frameHeight = size.height;
    }

    private void listen() {
        cameraView.setSubjectTrackingListener(new CameraView.SubjectTrackingListener() {
            @Override
            public void onSubjectTracked(@NonNull RectF bounds) {
                tracked.add(bounds);
            }

            @Override
            public void onSubjectLost() {
                lost++;
            }
        });
    }

    private SubjectTracking subjectTracking() {
        return ReflectionHelpers.getField(cameraView, "mSubjectTracking");
    }

    /** Where a frame pixel lands on the view, as the tracker maps it. */
    private float[] onView(float x, float y) {
        float[] point = {x, y};
        SubjectTracking.frameToView(
                new SubjectTracking.FrameShape(frameWidth, frameHeight, 90, false),
                new SubjectTracking.Geometry(VIEW_WIDTH, VIEW_HEIGHT, 0)).mapPoints(point);
        return point;
    }

    private void tap(float x, float y) {
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        MotionEvent up = MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, x, y, 0);
        cameraView.onTouchEvent(down);
        cameraView.onTouchEvent(up);
        down.recycle();
        up.recycle();
    }

    /** Hands the camera one frame and waits for the tracker to answer it. */
    private void deliver(Scene scene) throws InterruptedException {
        int before = tracked.size();
        int lostBefore = lost;
        deliverUntil(scene, () -> tracked.size() > before || lost > lostBefore
                || !subjectTracking().isTracking());
    }

    private void deliverUntil(Scene scene, Condition condition) throws InterruptedException {
        ShadowCamera shadowCamera = Shadow.extract(camera);
        shadowCamera.invokePreviewCallback(scene.render());
        long deadline = System.currentTimeMillis() + FRAME_TIMEOUT_MILLIS;
        while (!condition.met() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
            idle();
        }
        assertTrue("the tracker never answered the frame", condition.met());
        // Let a frame dropped as busy be the next one's problem rather than this one's.
        Thread.sleep(20);
        idle();
    }

    private static void assertNear(float[] expected, RectF actual) {
        assertNotNull(actual);
        float tolerance = 30f;
        assertEquals("x of " + actual, expected[0], actual.centerX(), tolerance);
        assertEquals("y of " + actual, expected[1], actual.centerY(), tolerance);
    }

    private static void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    /** Something the test waits for. */
    private interface Condition {
        boolean met();
    }

    /** NV21 frames of a textured square on a flat grey background. */
    private static final class Scene {
        final int width;
        final int height;
        float subjectX;
        float subjectY;
        boolean subjectVisible = true;

        Scene(int width, int height) {
            this.width = width;
            this.height = height;
        }

        byte[] render() {
            byte[] nv21 = new byte[width * height * 3 / 2];
            float half = SUBJECT_SIZE / 2f;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    float value = 120;
                    float localX = x - subjectX;
                    float localY = y - subjectY;
                    if (subjectVisible && Math.abs(localX) < half && Math.abs(localY) < half) {
                        value = texture(localX, localY);
                    }
                    nv21[y * width + x] = (byte) Math.max(0, Math.min(255, value));
                }
            }
            for (int i = width * height; i < nv21.length; i++) {
                nv21[i] = (byte) 128;
            }
            return nv21;
        }

        /** Blocky value noise, eight pixels to a block, softened where blocks meet. */
        private static float texture(float x, float y) {
            float cellX = x / 8f;
            float cellY = y / 8f;
            int x0 = (int) Math.floor(cellX);
            int y0 = (int) Math.floor(cellY);
            float fx = cellX - x0;
            float fy = cellY - y0;
            float top = lerp(hash(x0, y0), hash(x0 + 1, y0), fx);
            float bottom = lerp(hash(x0, y0 + 1), hash(x0 + 1, y0 + 1), fx);
            return lerp(top, bottom, fy);
        }

        private static float lerp(float a, float b, float t) {
            return a + (b - a) * t;
        }

        private static float hash(int x, int y) {
            int h = x * 374761393 + y * 668265263;
            h = (h ^ (h >>> 13)) * 1274126177;
            return 30 + ((h ^ (h >>> 16)) & 0xFF) * 0.75f;
        }
    }
}
