package com.xlythe.view.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.FakeImage;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.gl.FaceMask;
import com.xlythe.view.camera.gl.FaceMeshFixtures;
import com.xlythe.view.camera.gl.TrackedFaces;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A face tracker turns each camera frame upright and small before the model sees it, reports
 * every frame's faces with the frame's shape, lens and time, keeps a video's timestamps rising,
 * and goes quiet once closed. MediaPipe's model does not run off a device, so a landmarker that
 * records what it was given stands in for it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class FaceTrackerTest {
    /** One face, as the model reports it. */
    private static final float[] FACE = FaceMeshFixtures.face(1f);
    /** Long enough that a release still waiting is plainly held back, not slow to run. */
    private static final long STILL_WAITING_MILLIS = 300;
    /** Longer than anything here should take once nothing holds it back. */
    private static final long TIMEOUT_SECONDS = 5;

    private final RecordingLandmarker landmarker = new RecordingLandmarker();
    private final List<TrackedFaces> reported = new CopyOnWriteArrayList<>();
    private final FaceTracker tracker = new FaceTracker(landmarker, FaceMeshFixtures.topology(),
            reported::add);

    @Before
    public void useTheLibrarysOwnReleaseThread() {
        ModelReleases.setReleaser(null);
    }

    @After
    public void restoreTheLibrarysOwnReleaseThread() {
        ModelReleases.setReleaser(null);
    }

    @Test
    public void aSidewaysFrameIsTurnedUprightAndItsFacesReported() {
        tracker.track(FakeImage.yuv420(640, 480, 16, 2, 123_456_789L), 90, true);

        assertEquals("the model sees the frame upright", 480, landmarker.widths.get(0).intValue());
        assertEquals(640, landmarker.heights.get(0).intValue());
        assertEquals(1, reported.size());
        TrackedFaces faces = reported.get(0);
        assertEquals("the frame the faces are fractions of", 480, faces.getFrameWidth());
        assertEquals(640, faces.getFrameHeight());
        assertTrue("from a lens the preview mirrors", faces.isMirrored());
        assertEquals(123_456_789L, faces.getTimestampNanos());
        assertSame(FACE, faces.getFaces().get(0));
    }

    @Test
    public void eachFacesExpressionsGoWithIt() {
        float[] smiling = {0f, 0.8f, 0f, 0f};
        landmarker.expressions = Collections.singletonList(smiling);

        tracker.track(FakeImage.yuv420(64, 48, 0, 1, 1L), 0, false);
        TrackedFaces live = reported.get(0);
        TrackedFaces still = tracker.findFaces(Bitmap.createBitmap(30, 40,
                Bitmap.Config.ARGB_8888));

        assertSame(smiling, live.getExpressions().get(0));
        assertSame(smiling, still.getExpressions().get(0));
    }

    @Test
    public void aModelThatSaysNothingOfExpressionsGivesEachFaceNone() {
        tracker.track(FakeImage.yuv420(64, 48, 0, 1, 1L), 0, false);

        assertArrayEquals(new float[FaceMask.EXPRESSION_COUNT],
                reported.get(0).getExpressions().get(0), 0f);
    }

    @Test
    public void aLargeFrameIsShrunkBeforeTheModelSeesIt() {
        tracker.track(FakeImage.yuv420(1920, 1080, 0, 1, 1L), 0, false);

        int longer = Math.max(landmarker.widths.get(0), landmarker.heights.get(0));
        assertTrue("no side over " + FaceTracker.MAX_FRAME_SIDE + ": " + longer,
                longer <= FaceTracker.MAX_FRAME_SIDE);
        TrackedFaces faces = reported.get(0);
        assertEquals("the shape is kept", 1920f / 1080f,
                faces.getFrameWidth() / (float) faces.getFrameHeight(), 0.01f);
    }

    @Test
    public void aFrameWithNoFaceIsReportedSoTheMaskComesOff() {
        landmarker.faces = Collections.emptyList();

        tracker.track(FakeImage.yuv420(64, 48, 0, 1, 1L), 0, false);

        assertEquals(1, reported.size());
        assertTrue(reported.get(0).getFaces().isEmpty());
    }

    @Test
    public void aVideosTimestampsAlwaysRise() {
        tracker.track(FakeImage.yuv420(64, 48, 0, 1, 5_000_000L), 0, false);
        // The same millisecond, then an earlier one, as a lens switch can bring.
        tracker.track(FakeImage.yuv420(64, 48, 0, 1, 5_400_000L), 0, false);
        tracker.track(FakeImage.yuv420(64, 48, 0, 1, 1_000_000L), 0, false);

        assertEquals(5L, landmarker.timestamps.get(0).longValue());
        assertEquals(6L, landmarker.timestamps.get(1).longValue());
        assertEquals(7L, landmarker.timestamps.get(2).longValue());
    }

    @Test
    public void aModelThatFailsReportsNothingAndTheNextFrameIsTried() {
        landmarker.fail = true;
        tracker.track(FakeImage.yuv420(64, 48, 0, 1, 1L), 0, false);
        assertTrue(reported.isEmpty());

        landmarker.fail = false;
        tracker.track(FakeImage.yuv420(64, 48, 0, 1, 2L), 0, false);
        assertEquals(1, reported.size());
    }

    @Test
    public void aFrameTheConverterCannotReadIsSkipped() {
        tracker.track(FakeImage.jpeg(64, 48, new byte[] {1, 2, 3}), 0, false);

        assertTrue(landmarker.widths.isEmpty());
        assertTrue(reported.isEmpty());
    }

    @Test
    public void aClosedTrackerReportsNothingAndClosesTheModelOnce() throws Exception {
        tracker.close();
        tracker.close();
        tracker.track(FakeImage.yuv420(64, 48, 0, 1, 1L), 0, false);

        assertTrue(ModelReleases.awaitReleased(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(1, landmarker.closes);
        assertTrue(landmarker.widths.isEmpty());
        assertTrue(reported.isEmpty());
    }

    /**
     * Closing returns before MediaPipe has torn the model down, which takes long enough to stall
     * the main thread an effect is turned off on; the teardown runs on a thread of its own.
     */
    @Test
    public void closingReturnsBeforeTheModelIsTornDown() throws Exception {
        CountDownLatch tearingDown = new CountDownLatch(1);
        landmarker.closing = tearingDown;
        landmarker.closeHold = new CountDownLatch(1);

        tracker.close();

        assertTrue("the teardown started", tearingDown.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("and is still going after close() returned", 0, landmarker.closes);
        assertNotSame("on a thread of its own", Thread.currentThread(), landmarker.closedOn);
        landmarker.closeHold.countDown();
        assertTrue(ModelReleases.awaitReleased(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals(1, landmarker.closes);
    }

    /**
     * A tracker closed while the model reads a frame releases the model only once that frame is
     * done, rather than under it, and reports nothing of it.
     */
    @Test
    public void theModelIsReleasedOnceTheFrameItIsReadingIsDone() throws Exception {
        landmarker.detecting = new CountDownLatch(1);
        landmarker.detectHold = new CountDownLatch(1);
        Thread analysis = new Thread(
                () -> tracker.track(FakeImage.yuv420(64, 48, 0, 1, 1L), 0, false), "Analysis");
        analysis.start();
        assertTrue(landmarker.detecting.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        tracker.close();

        assertFalse("not released under the frame being read",
                ModelReleases.awaitReleased(STILL_WAITING_MILLIS, TimeUnit.MILLISECONDS));
        assertEquals(0, landmarker.closes);
        landmarker.detectHold.countDown();
        analysis.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertTrue(ModelReleases.awaitReleased(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        assertEquals("released once it was done", 1, landmarker.closes);
        assertTrue("and the frame's faces were not reported", reported.isEmpty());
    }

    @Test
    public void aPicturesFacesAreUnmirroredAndUntimed() {
        Bitmap picture = Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888);

        TrackedFaces faces = tracker.findFaces(picture);

        assertEquals(300, faces.getFrameWidth());
        assertEquals(400, faces.getFrameHeight());
        assertFalse(faces.isMirrored());
        assertEquals(0L, faces.getTimestampNanos());
        assertEquals(1, faces.getFaces().size());
        assertTrue("a picture is not reported to the live listener", reported.isEmpty());
    }

    @Test
    public void eachHeadsPoseGoesWithItsFaceLiveAndOnPictures() {
        float[] pose = new float[16];
        pose[0] = pose[5] = pose[10] = pose[15] = 1f;
        pose[14] = -40f;
        landmarker.transforms = Collections.singletonList(pose);

        tracker.track(FakeImage.yuv420(64, 48, 0, 1, 1L), 0, false);
        TrackedFaces picture = tracker.findFaces(Bitmap.createBitmap(30, 40,
                Bitmap.Config.ARGB_8888));

        assertEquals(1, reported.size());
        assertArrayEquals(pose, reported.get(0).getTransforms().get(0), 0f);
        assertArrayEquals(pose, picture.getTransforms().get(0), 0f);
    }

    @Test
    public void aPictureTheModelFailsOnHasNoFaces() {
        landmarker.fail = true;

        TrackedFaces faces = tracker.findFaces(Bitmap.createBitmap(30, 40,
                Bitmap.Config.ARGB_8888));

        assertTrue(faces.getFaces().isEmpty());
    }

    @Test
    public void withoutTheModelNoTrackerIsMade() {
        Context context = RuntimeEnvironment.getApplication();
        FaceMask mask = new FaceMask(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888));

        assertNull("no asset by the default name", FaceTracker.create(context, mask, true, null));

        mask.setModel(new File(context.getCacheDir(), "missing.task"));
        assertNull("no file", FaceTracker.create(context, mask, true, null));
    }

    @Test
    public void aFileThatIsNotTheFaceModelMakesNoTracker() throws IOException {
        Context context = RuntimeEnvironment.getApplication();
        File file = new File(context.getCacheDir(), "hands.task");
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write("not a face model".getBytes());
        }
        FaceMask mask = new FaceMask(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888));
        mask.setModel(file);

        assertNull(FaceTracker.create(context, mask, true, null));
    }

    @Test
    public void aModelMediaPipeCannotLoadOffADeviceMakesNoTrackerRatherThanThrowing()
            throws IOException {
        // The bundle is read and its mesh found; MediaPipe's native library is what is missing,
        // as it is on a device of an ABI MediaPipe does not ship.
        Context context = RuntimeEnvironment.getApplication();
        File file = new File(context.getCacheDir(), "face.task");
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(FaceMeshFixtures.bundle(FaceMeshFixtures.metadata()));
        }
        FaceMask mask = new FaceMask(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888));
        mask.setModel(file);

        assertNull(FaceTracker.create(context, mask, true, null));
    }

    @Test
    public void mediaPipeIsFoundOnTheClasspath() {
        assertTrue("the tests include tasks-vision", FaceTracker.isAvailable());
    }

    /** Stands in for MediaPipe, recording each picture's size and time. */
    private static final class RecordingLandmarker implements FaceTracker.Landmarker {
        final List<Integer> widths = new ArrayList<>();
        final List<Integer> heights = new ArrayList<>();
        final List<Long> timestamps = new ArrayList<>();
        List<float[]> faces = Collections.singletonList(FACE);
        /** What the model says of each face's expressions, or null for nothing. */
        List<float[]> expressions;
        /** What the model says of each head's pose, or null for nothing. */
        List<float[]> transforms;
        boolean fail;
        /** How often the model was released, counted once each release has finished. */
        volatile int closes;
        /** Counted down as a picture reaches the model, or null. */
        volatile CountDownLatch detecting;
        /** Holds each picture in the model until counted down, as a slow model would, or null. */
        volatile CountDownLatch detectHold;
        /** Counted down as a release starts, or null. */
        volatile CountDownLatch closing;
        /** Holds each release until counted down, as MediaPipe's teardown takes a while, or null. */
        volatile CountDownLatch closeHold;
        /** The thread the model was last released on. */
        volatile Thread closedOn;

        @NonNull
        @Override
        public FaceTracker.Found detect(@NonNull Bitmap upright, long timestampMillis) {
            assertNotNull(upright);
            if (detecting != null) {
                detecting.countDown();
            }
            awaitQuietly(detectHold);
            if (fail) {
                throw new IllegalStateException("the model failed");
            }
            widths.add(upright.getWidth());
            heights.add(upright.getHeight());
            timestamps.add(timestampMillis);
            return new FaceTracker.Found(faces, expressions, transforms);
        }

        @Override
        public void close() {
            closedOn = Thread.currentThread();
            if (closing != null) {
                closing.countDown();
            }
            awaitQuietly(closeHold);
            closes++;
        }
    }

    /** Waits for a latch, if there is one, for a test to hold the model on. */
    private static void awaitQuietly(CountDownLatch latch) {
        if (latch == null) {
            return;
        }
        try {
            latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }
}
