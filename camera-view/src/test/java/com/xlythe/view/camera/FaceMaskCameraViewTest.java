package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.RectF;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.gl.BackgroundReplacer;
import com.xlythe.view.camera.gl.FaceMask;
import com.xlythe.view.camera.gl.FaceMeshFixtures;
import com.xlythe.view.camera.gl.FrameRenderer;
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowCallbackCameraCaptureSession;
import com.xlythe.view.camera.shadow.ShadowFrameSurfaceTexture;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowRecordingGles20;
import com.xlythe.view.camera.text.TextRecognizer;
import com.xlythe.view.camera.v2.Camera2Module;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A face mask on the camera: it draws in place of the caller's renderer, takes the frames an
 * analyzer would, so it and the other frame readers refuse each other, and it lasts across the
 * camera closing and opening again and a lens switch, with a fresh model each time the camera
 * opens. MediaPipe's model does not run off a device, so the view is given trackers whose
 * landmarker is a stand-in, and it loads them in place rather than on a thread of their own,
 * unless a test holds the load back.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, qualifiers = "w360dp-h800dp-xxxhdpi", shadows = {
        ShadowAvailableTextureView.class,
        ShadowCallbackCameraCaptureSession.class,
        ShadowInjectableImageReader.class,
        ShadowFrameSurfaceTexture.class,
        ShadowRecordingGles20.class})
public class FaceMaskCameraViewTest {
    /** Long enough that a load still waiting is plainly held back, not slow to finish. */
    private static final long STILL_LOADING_MILLIS = 300;

    private MaskedCameraView cameraView;
    private final FaceMask mask = new FaceMask(Bitmap.createBitmap(8, 8,
            Bitmap.Config.ARGB_8888));
    /** A renderer the caller set, which a refused mask must leave in place. */
    private final FrameRenderer renderer = frame -> false;

    @Before
    public void setUp() throws IOException {
        // Models are released in place, so a test reads a release as soon as the call returns,
        // unless it holds the releases back.
        ModelReleases.setReleaser(Runnable::run);
        ShadowCallbackCameraCaptureSession.reset();
        ShadowInjectableImageReader.reset();
        ShadowFrameSurfaceTexture.reset();
        ShadowRecordingGles20.reset();
        Context context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context)
                .grantPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = new MaskedCameraView(context);
        cameraView.layout(0, 0, 1080, 1920);
        cameraView.open();
        idle();
        assertTrue("the fake camera should open", cameraView.isOpen());
        cameraView.setFrameRenderer(renderer);
        // A model file to be found: the stand-in trackers never read it.
        File model = File.createTempFile("face_landmarker", ".task");
        model.deleteOnExit();
        try (FileOutputStream out = new FileOutputStream(model)) {
            out.write(new byte[] {1, 2, 3, 4});
        }
        mask.setModel(model);
    }

    @After
    public void tearDown() {
        cameraView.applyFaceMask(null);
        ReflectionHelpers.setField(cameraView, "mReplacingBackground", false);
        ReflectionHelpers.setField(cameraView, "mUsingModuleTextRecognizer", false);
        cameraView.close();
        idle();
        cameraView.release();
        ModelReleases.setReleaser(null);
    }

    @Test
    public void theMaskDrawsInPlaceOfTheRendererAndItsTrackerGetsTheFrames() {
        assertTrue(cameraView.applyFaceMask(mask));

        assertTrue(cameraView.isShowingFaceMask());
        assertSame(mask, cameraView.getFrameRenderer());
        assertNotNull("the camera hands the tracker frames", faceStream());
        assertSame(cameraView.trackers.get(0), faceTracker());
    }

    @Test
    public void withoutAModelNothingChanges() {
        FaceMask unmodelled = new FaceMask(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888));

        assertFalse("no face_landmarker.task in the test assets",
                cameraView.applyFaceMask(unmodelled));

        assertFalse(cameraView.isShowingFaceMask());
        assertSame("the caller's renderer is left alone", renderer,
                cameraView.getFrameRenderer());
        assertNull(faceStream());
    }

    @Test
    public void aNullMaskStopsTheFramesAndReleasesTheModel() {
        assertTrue(cameraView.applyFaceMask(mask));

        cameraView.applyFaceMask(null);

        assertFalse(cameraView.isShowingFaceMask());
        assertNull(cameraView.getFrameRenderer());
        assertNull(faceStream());
        assertEquals(1, cameraView.landmarkers.get(0).closes);
    }

    /**
     * Taking the mask off shows the camera's own frames at once and leaves the model's release,
     * which stalled the main thread, to the release thread.
     */
    @Test
    public void takingTheMaskOffLeavesTheModelsReleaseToItsOwnThread() {
        assertTrue(cameraView.applyFaceMask(mask));
        List<Runnable> held = new ArrayList<>();
        ModelReleases.setReleaser(held::add);

        cameraView.applyFaceMask(null);

        assertFalse(cameraView.isShowingFaceMask());
        assertNull("the camera's own frames show at once", cameraView.getFrameRenderer());
        assertNull(faceStream());
        assertEquals("the model is not released on the caller's thread",
                0, cameraView.landmarkers.get(0).closes);
        assertEquals("but handed to the release thread", 1, held.size());
        held.remove(0).run();
        assertEquals(1, cameraView.landmarkers.get(0).closes);
    }

    /**
     * A mask put back on straight after one came off loads its model only once the last model
     * has been released, so the two never load side by side and the load cannot race the
     * teardown.
     */
    @Test
    public void aMaskPutBackOnLoadsItsModelOnceTheLastIsReleased() throws Exception {
        assertTrue(cameraView.applyFaceMask(mask));
        List<Runnable> held = Collections.synchronizedList(new ArrayList<>());
        ModelReleases.setReleaser(held::add);
        cameraView.heldLoads = new ArrayList<>();
        cameraView.applyFaceMask(null);
        assertTrue(cameraView.applyFaceMask(mask));
        Thread load = new Thread(cameraView.heldLoads.remove(0), "CameraView-FaceModel");

        load.start();
        load.join(STILL_LOADING_MILLIS);

        assertTrue("the next model waits for the last one's release", load.isAlive());
        assertEquals(1, cameraView.trackers.size());
        while (load.isAlive()) {
            Runnable release;
            synchronized (held) {
                release = held.isEmpty() ? null : held.remove(0);
            }
            if (release != null) {
                release.run();
            }
            load.join(10);
        }
        assertEquals("then loads", 2, cameraView.trackers.size());
        assertEquals("after the last model was released",
                1, cameraView.closesWhenLoaded.get(1).intValue());
        idle();
        assertTrue(cameraView.isShowingFaceMask());
        assertSame("and the camera hands it frames", cameraView.trackers.get(1), faceTracker());
    }

    /** The mask's tracker takes the frames subject tracking was reading, which gives way. */
    @Test
    public void aMaskTakesTheFramesSubjectTrackingWasReading() {
        cameraView.setSubjectTrackingListener(new CameraView.SubjectTrackingListener() {
            @Override
            public void onSubjectTracked(@NonNull RectF bounds) {}

            @Override
            public void onSubjectLost() {}
        });
        idle();
        SubjectTracking tracking = ReflectionHelpers.getField(cameraView, "mSubjectTracking");
        assertTrue("a listener starts the frames", tracking.isReadingFrames());

        assertTrue(cameraView.applyFaceMask(mask));

        assertFalse("the mask's tracker takes them", tracking.isReadingFrames());
        assertFalse("tracking does not take them back while the mask shows",
                tracking.prepare());
    }

    @Test
    public void aModelMediaPipeRefusesTakesTheMaskOff() {
        cameraView.useRealTrackers = true;

        assertTrue("the model file is there", cameraView.applyFaceMask(mask));

        assertFalse("but it is no model, so the mask comes off once it loads",
                cameraView.isShowingFaceMask());
        assertNull(cameraView.getFrameRenderer());
        assertNull(faceStream());
    }

    @Test
    public void theModelLoadsOffTheMainThreadWhileTheMaskDrawsTheFrames() {
        cameraView.heldLoads = new ArrayList<>();

        assertTrue(cameraView.applyFaceMask(mask));

        assertTrue(cameraView.isShowingFaceMask());
        assertSame("the mask draws the frames meanwhile", mask, cameraView.getFrameRenderer());
        assertTrue("nothing is loaded on the caller's thread", cameraView.trackers.isEmpty());
        assertNull(faceStream());

        cameraView.heldLoads.remove(0).run();
        idle();

        assertNotNull("the camera hands the loaded tracker frames", faceStream());
        assertSame(cameraView.trackers.get(0), faceTracker());
    }

    @Test
    public void aMaskTakenOffWhileItsModelLoadsReleasesTheModel() {
        cameraView.heldLoads = new ArrayList<>();
        assertTrue(cameraView.applyFaceMask(mask));

        assertTrue(cameraView.applyFaceMask(null));
        cameraView.heldLoads.remove(0).run();
        idle();

        assertFalse(cameraView.isShowingFaceMask());
        assertNull(faceStream());
        assertEquals("the late model is released", 1, cameraView.landmarkers.get(0).closes);
    }

    @Test
    public void aMaskReplacedWhileItsModelLoadsGivesWayToTheSecond() {
        FaceMask second = new FaceMask(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888));
        second.setModel(mask.getModelFile());
        cameraView.heldLoads = new ArrayList<>();
        assertTrue(cameraView.applyFaceMask(mask));
        assertTrue(cameraView.applyFaceMask(second));

        // The second's model loads first, then the first's.
        cameraView.heldLoads.remove(1).run();
        cameraView.heldLoads.remove(0).run();
        idle();

        assertSame(second, cameraView.getFrameRenderer());
        assertSame("the second's tracker", cameraView.trackers.get(0), faceTracker());
        assertEquals(0, cameraView.landmarkers.get(0).closes);
        assertEquals("the first's model is released", 1, cameraView.landmarkers.get(1).closes);
    }

    @Test
    public void aModelLoadedWhileTheCameraIsClosedStartsWhenItOpens() {
        cameraView.heldLoads = new ArrayList<>();
        assertTrue(cameraView.applyFaceMask(mask));
        cameraView.close();
        idle();

        cameraView.heldLoads.remove(0).run();
        idle();
        assertTrue(cameraView.isShowingFaceMask());
        assertSame("the camera holds the tracker for its next open", cameraView.trackers.get(0),
                faceTracker());

        cameraView.open();
        idle();

        assertNotNull("handed frames once open", faceStream());
        assertSame(cameraView.trackers.get(0), faceTracker());
        assertEquals(0, cameraView.landmarkers.get(0).closes);
    }

    @Test
    public void clearingWithNoMaskShownChangesNothing() {
        assertTrue(cameraView.applyFaceMask(null));

        assertFalse(cameraView.isShowingFaceMask());
        assertSame("the caller's renderer is left alone", renderer,
                cameraView.getFrameRenderer());
        assertTrue("no model was loaded", cameraView.trackers.isEmpty());
    }

    @Test
    public void aMaskIsClearedWhileTheCameraIsClosed() {
        assertTrue(cameraView.applyFaceMask(mask));
        cameraView.close();
        idle();

        assertTrue(cameraView.applyFaceMask(null));

        assertFalse(cameraView.isShowingFaceMask());
        assertEquals("the model is released", 1, cameraView.landmarkers.get(0).closes);
    }

    @Test(expected = IllegalStateException.class)
    public void aMaskNeedsTheCameraOpen() {
        cameraView.close();
        idle();

        cameraView.applyFaceMask(mask);
    }

    @Test
    public void aSecondMaskReplacesTheFirst() {
        FaceMask second = new FaceMask(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888));
        second.setModel(mask.getModelFile());
        assertTrue(cameraView.applyFaceMask(mask));

        assertTrue(cameraView.applyFaceMask(second));

        assertSame(second, cameraView.getFrameRenderer());
        assertEquals("the first model is released", 1, cameraView.landmarkers.get(0).closes);
        assertSame(cameraView.trackers.get(1), faceTracker());
    }

    @Test
    public void theMaskAndItsModelLastAcrossAClose() {
        assertTrue(cameraView.applyFaceMask(mask));

        cameraView.close();
        idle();
        assertNull("closing stops the frames", faceStream());
        assertEquals("but keeps the model", 0, cameraView.landmarkers.get(0).closes);
        assertTrue("and the mask", cameraView.isShowingFaceMask());
        assertTrue("faces found before the close are no use after it",
                ReflectionHelpers.<Boolean>callInstanceMethod(mask, "hasFacesFor",
                        ReflectionHelpers.ClassParameter.from(long.class, 2_000L)));

        cameraView.open();
        idle();

        assertTrue(cameraView.isShowingFaceMask());
        assertSame("the mask is still what draws", mask, cameraView.getFrameRenderer());
        assertEquals("the same model", 1, cameraView.trackers.size());
        assertSame(cameraView.trackers.get(0), faceTracker());
        assertNotNull("handed frames again", faceStream());
        assertFalse("and pictures wait for its faces again",
                ReflectionHelpers.<Boolean>callInstanceMethod(mask, "hasFacesFor",
                        ReflectionHelpers.ClassParameter.from(long.class, 2_000L)));
    }

    @Test
    public void clearingAfterAReopenStopsTheFramesAndReleasesTheModel() {
        assertTrue(cameraView.applyFaceMask(mask));
        cameraView.close();
        idle();
        cameraView.open();
        idle();

        cameraView.applyFaceMask(null);

        assertNull(faceStream());
        assertNull(faceTracker());
        assertEquals(1, cameraView.landmarkers.get(0).closes);
        cameraView.close();
        idle();
        cameraView.open();
        idle();
        assertNull("nothing starts again once the mask is gone", faceStream());
    }

    @Test
    public void aLensSwitchFindsFacesThroughAStreamOfItsOwn() {
        assertTrue(cameraView.applyFaceMask(mask));
        FrameStream back = faceStream();

        cameraView.toggleCamera();
        idle();

        FrameStream front = faceStream();
        assertNotNull(front);
        assertNotSame(back, front);
        assertFalse("the last lens's stream has stopped", back.isAnalyzing());
        assertSame("the same model follows the faces", cameraView.trackers.get(0),
                faceTracker());
        assertTrue(cameraView.isShowingFaceMask());
    }

    @Test
    public void refusedWhileFramesAreAnalyzed() {
        assertTrue(cameraView.startFrameAnalysis(frame -> {}));

        assertFalse(cameraView.applyFaceMask(mask));

        assertFalse(cameraView.isShowingFaceMask());
        assertSame(renderer, cameraView.getFrameRenderer());
        assertTrue(cameraView.isAnalyzingFrames());
        cameraView.stopFrameAnalysis();
    }

    @Test
    public void refusedWhileTheBackgroundIsReplaced() {
        ReflectionHelpers.setField(cameraView, "mReplacingBackground", true);

        assertFalse(cameraView.applyFaceMask(mask));

        assertFalse(cameraView.isShowingFaceMask());
        assertTrue("no model was loaded", cameraView.trackers.isEmpty());
    }

    @Test
    public void refusedWhileTextIsRecognised() {
        ReflectionHelpers.setField(cameraView, "mUsingModuleTextRecognizer", true);

        assertFalse(cameraView.applyFaceMask(mask));

        assertFalse(cameraView.isShowingFaceMask());
        assertTrue("no model was loaded", cameraView.trackers.isEmpty());
    }

    @Test
    public void theOtherFrameReadersAreRefusedWhileTheMaskIsShown() {
        assertTrue(cameraView.applyFaceMask(mask));

        assertFalse(cameraView.startFrameAnalysis(frame -> {}));
        assertFalse(cameraView.enterBarcodeScanner(barcodes -> {}, Barcode.Format.QR_CODE));
        assertFalse(cameraView.enterBackgroundReplacement(new BackgroundReplacer()));
        assertFalse(cameraView.enterTextRecognizer(text -> {}, TextRecognizer.SCRIPT_LATIN));

        assertFalse(cameraView.isAnalyzingFrames());
        assertFalse(cameraView.isReplacingBackground());
        assertFalse(cameraView.isRecognizingText());
        assertSame("the mask still draws", mask, cameraView.getFrameRenderer());
    }

    @Test
    public void aPictureWaitsForTheFacesWhileTheMaskIsShown() {
        assertTrue(cameraView.applyFaceMask(mask));
        assertTrue(cameraView.isShowingFaceMask());

        mask.setFaces(FaceMeshFixtures.none(1_000L));

        assertFalse("faces from before the picture are not enough",
                ReflectionHelpers.<Boolean>callInstanceMethod(mask, "hasFacesFor",
                        ReflectionHelpers.ClassParameter.from(long.class, 2_000L)));
    }

    /** The module's face stream, which it keeps private. */
    @Nullable
    private FrameStream faceStream() {
        Camera2Module module = ReflectionHelpers.getField(cameraView, "mCameraModule");
        return ReflectionHelpers.getField(module, "mFaceStream");
    }

    /** The tracker the module's stream hands frames to. */
    @Nullable
    private FaceTracker faceTracker() {
        Camera2Module module = ReflectionHelpers.getField(cameraView, "mCameraModule");
        return ReflectionHelpers.getField(module, "mFaceTracker");
    }

    private static void idle() {
        ShadowLooper.shadowMainLooper().idle();
    }

    /** A camera whose face trackers run a stand-in for MediaPipe's model. */
    private static final class MaskedCameraView extends FakeCamera2.TestCameraView {
        /** Every tracker made, in order. */
        final List<FaceTracker> trackers = new ArrayList<>();
        /** Each tracker's stand-in model, in the same order. */
        final List<CountingLandmarker> landmarkers = new ArrayList<>();
        /**
         * How often the first model had been released as each tracker was made, in the same
         * order, which says whether a load waited for the release before it.
         */
        final List<Integer> closesWhenLoaded = new ArrayList<>();
        /** Whether to load the real model instead, which the test assets do not have. */
        boolean useRealTrackers;
        /** Loads a test holds back to run when it chooses; null runs each in place. */
        @Nullable
        List<Runnable> heldLoads;

        MaskedCameraView(Context context) {
            super(context);
        }

        @Override
        void loadInBackground(@NonNull Runnable load) {
            if (heldLoads != null) {
                heldLoads.add(load);
            } else {
                // The load, and the start it posts to the main thread, before the call returns.
                load.run();
                idle();
            }
        }

        @Nullable
        @Override
        FaceTracker createFaceTracker(@NonNull FaceMask mask) {
            if (useRealTrackers) {
                // What the view itself does, which this class cannot reach through super: the
                // view in between belongs to another package.
                return FaceTracker.create(getContext(), mask, true, mask::setFaces);
            }
            closesWhenLoaded.add(landmarkers.isEmpty() ? 0 : landmarkers.get(0).closes);
            CountingLandmarker landmarker = new CountingLandmarker();
            FaceTracker tracker = new FaceTracker(landmarker, FaceMeshFixtures.topology(),
                    mask::setFaces);
            landmarkers.add(landmarker);
            trackers.add(tracker);
            return tracker;
        }
    }

    /** Finds no faces, and counts how often it is released. */
    private static final class CountingLandmarker implements FaceTracker.Landmarker {
        int closes;

        @NonNull
        @Override
        public FaceTracker.Found detect(@NonNull Bitmap upright, long timestampMillis) {
            return new FaceTracker.Found(Collections.emptyList(), null);
        }

        @Override
        public void close() {
            closes++;
        }
    }
}
