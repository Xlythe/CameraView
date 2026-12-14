package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.PointF;
import android.graphics.drawable.ColorDrawable;
import android.hardware.Camera;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.FakeImage;
import android.media.Image;
import android.media.ImageReader;
import android.os.Looper;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.animation.AnimationUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.view.camera.shadow.ShadowAvailableTextureView;
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader;
import com.xlythe.view.camera.shadow.ShadowListingCamcorderProfile;
import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.TextRecognizer;
import com.xlythe.view.camera.v2.FakeCamera2;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowCamera;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Detections through a whole camera: frames from the old camera API's preview callback and from
 * a camera2 frame stream, found, steadied and reported on the view, held off by a capture, and
 * given up to whatever else takes the frames. Text is read by a stand-in for ML Kit, which can't
 * run on the JVM.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37}, shadows = {
        ShadowAvailableTextureView.class,
        ShadowInjectableImageReader.class,
        ShadowListingCamcorderProfile.class,
})
public class FramingSuggestionsTest {
    private static final int VIEW_WIDTH = 1080;
    private static final int VIEW_HEIGHT = 1920;

    /** Long enough between frames that the pacer looks at each. */
    private static final long FRAME_GAP_MILLIS = AnalysisPacer.MAX_INTERVAL_MILLIS + 10;

    private static final long TIMEOUT_MILLIS = 5000;

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private Context context;
    private FakeCamera2.TestCameraView cameraView;
    private final List<List<Suggestion>> heard = new ArrayList<>();
    private final CameraView.SuggestionListener listener = heard::add;
    private final FakeTextReader textReader = new FakeTextReader();

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf((android.app.Application) context).grantPermissions(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        ShadowInjectableImageReader.reset();
    }

    @After
    public void tearDown() {
        if (cameraView != null) {
            cameraView.close();
            idle();
            cameraView.release();
        }
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        ShadowCamera.clearCameraInfo();
    }

    @Test
    public void aPageInTheOldCamerasFramesIsSuggestedWhereItShows() throws Exception {
        Legacy legacy = openLegacy();
        assertEquals(Suggestion.DOCUMENT, cameraView.setDetections(Suggestion.DOCUMENT));
        cameraView.addSuggestionListener(listener);
        float[] page = legacy.page();

        legacy.deliver(page);
        assertTrue("one frame is a glimpse", heard.isEmpty());
        legacy.deliver(page);

        assertEquals(1, heard.size());
        Suggestion suggestion = heard.get(0).get(0);
        assertEquals(Suggestion.DOCUMENT, suggestion.getKind());
        assertEquals(Suggestion.DOCUMENT_PAGE, suggestion.getDocumentType());
        assertNull(suggestion.getBarcode());
        assertTrue(suggestion.getConfidence() > 0.5f);
        assertCornersNear(onView(page, legacy.width, legacy.height, 90),
                suggestion.getCorners());
        assertSame(heard.get(0), cameraView.getSuggestions());
    }

    @Test
    public void aPageThatGoesIsForgottenAfterAFewFrames() throws Exception {
        Legacy legacy = openLegacy();
        cameraView.setDetections(Suggestion.DOCUMENT);
        cameraView.addSuggestionListener(listener);
        legacy.deliver(legacy.page());
        legacy.deliver(legacy.page());
        assertEquals(1, heard.size());

        for (int i = 0; i < SuggestionTracker.MISSES_TO_FORGET; i++) {
            legacy.deliver(null);
        }

        assertTrue(heard.get(heard.size() - 1).isEmpty());
        assertTrue(cameraView.getSuggestions().isEmpty());
    }

    @Test
    public void aPageInACamera2FrameStreamIsSuggestedWhereItShows() throws Exception {
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = laidOut();
        cameraView.setDetections(Suggestion.DOCUMENT);
        cameraView.addSuggestionListener(listener);
        cameraView.open();
        idle();
        assertTrue(cameraView.isOpen());
        ImageReader reader = awaitReader();
        int width = reader.getWidth();
        int height = reader.getHeight();
        assertTrue("frames are asked for small: " + width + "x" + height,
                width <= 640 && height <= 480);
        float[] page = {width * 0.3f, height * 0.25f, width * 0.7f, height * 0.25f,
                width * 0.7f, height * 0.75f, width * 0.3f, height * 0.75f};

        for (int frame = 0; frame < 2; frame++) {
            int before = analysisCount();
            ShadowSystemClock.advanceBy(Duration.ofMillis(FRAME_GAP_MILLIS));
            ShadowInjectableImageReader.offerImage(reader,
                    FakeImage.yuv420Luma(width, height, width, render(page, width, height)));
            awaitAnalysis(before);
        }

        assertEquals(1, heard.size());
        Suggestion suggestion = heard.get(0).get(0);
        assertEquals(Suggestion.DOCUMENT, suggestion.getKind());
        assertCornersNear(onView(page, width, height, backSensorOrientation()),
                suggestion.getCorners());
    }

    @Test
    public void detectionsWaitWhileTheAppAnalyzesFramesAndCarryOnAfter() throws Exception {
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = laidOut();
        cameraView.setDetections(Suggestion.DOCUMENT);
        cameraView.open();
        idle();
        assertNotNull("detections start with the camera", framingAnalysis());

        assertTrue(cameraView.startFrameAnalysis(frame -> {}));
        assertNull("the app's analyzer takes the frames", framingAnalysis());

        cameraView.stopFrameAnalysis();
        assertNotNull("and detections carry on after", framingAnalysis());
    }

    /**
     * A photo mode is never refused because detections run: they let the frames go while it is
     * on, as its camera hands out none, wait if asked for meanwhile, and carry on once it is off.
     */
    @Test
    public void detectionsGiveWayToAPhotoModeAndCarryOnAfter() throws Exception {
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = FakeCamera2.laidOutCameraView(context, VIEW_WIDTH, VIEW_HEIGHT);
        cameraView.setDetections(Suggestion.DOCUMENT);
        cameraView.open();
        idle();
        assertNotNull("detections start with the camera", framingAnalysis());

        cameraView.setPhotoMode(CameraView.PhotoMode.NIGHT);
        idle();
        assertEquals("the mode is not refused", CameraView.PhotoMode.NIGHT,
                cameraView.getPhotoMode());
        assertNull("detections let the frames go", framingAnalysis());

        cameraView.setDetections(Suggestion.DOCUMENT | Suggestion.BARCODE);
        assertNull("and wait if asked for again meanwhile", framingAnalysis());

        cameraView.setPhotoMode(CameraView.PhotoMode.NONE);
        idle();
        assertNotNull("and carry on once it is off", framingAnalysis());
    }

    @Test
    public void detectionsWaitForSubjectTrackingAndForAScannerThatCouldNotStart() throws Exception {
        Legacy legacy = openLegacy();
        Camera.Parameters parameters = legacy.camera.getParameters();
        parameters.set("max-num-focus-areas", "1");
        parameters.set("max-num-metering-areas", "1");
        parameters.set("focus-mode-values", "auto,continuous-picture");
        legacy.camera.setParameters(parameters);
        cameraView.setDetections(Suggestion.DOCUMENT);
        assertNotNull(framingAnalysis());
        assertTrue(cameraView.isSubjectTrackingSupported());

        cameraView.setSubjectTrackingListener(new CameraView.SubjectTrackingListener() {
            @Override
            public void onSubjectTracked(@NonNull android.graphics.RectF bounds) {}

            @Override
            public void onSubjectLost() {}
        });
        assertNull("tracking takes the frames", framingAnalysis());
        cameraView.setSubjectTrackingListener(null);
        assertNotNull(framingAnalysis());

        // ML Kit isn't set up under test, so the scanner declines and the frames are left free.
        @SuppressWarnings("deprecation")
        boolean scanning = cameraView.enterBarcodeScanner(barcodes -> {}, Barcode.Format.QR_CODE);
        assertFalse(scanning);
        assertNotNull(framingAnalysis());
    }

    @Test
    public void closingStopsDetectionsAndOpeningStartsThemAgain() throws Exception {
        Legacy legacy = openLegacy();
        cameraView.setDetections(Suggestion.DOCUMENT);
        cameraView.addSuggestionListener(listener);
        legacy.deliver(legacy.page());
        legacy.deliver(legacy.page());
        assertEquals(1, cameraView.getSuggestions().size());

        cameraView.close();
        idle();
        assertNull(framingAnalysis());
        assertTrue("closing forgets what was in view", cameraView.getSuggestions().isEmpty());
        assertTrue(heard.get(heard.size() - 1).isEmpty());

        cameraView.open();
        idle();
        assertNotNull(framingAnalysis());
        assertEquals(Suggestion.DOCUMENT, cameraView.getDetections());
    }

    @Test
    public void turningDetectionsOffForgetsWhatWasInView() throws Exception {
        Legacy legacy = openLegacy();
        cameraView.setDetections(Suggestion.DOCUMENT);
        cameraView.addSuggestionListener(listener);
        legacy.deliver(legacy.page());
        legacy.deliver(legacy.page());

        assertEquals(0, cameraView.setDetections(0));

        assertNull(framingAnalysis());
        assertTrue(heard.get(heard.size() - 1).isEmpty());
        cameraView.removeSuggestionListener(listener);
        int calls = heard.size();
        cameraView.setDetections(Suggestion.DOCUMENT);
        legacy.deliver(legacy.page());
        legacy.deliver(legacy.page());
        assertEquals("a removed listener hears nothing", calls, heard.size());
    }

    @Test
    public void aPictureHoldsAnalysisOffUntilItIsSavedAndAMomentMore() throws Exception {
        Legacy legacy = openLegacy();
        cameraView.setDetections(Suggestion.DOCUMENT);
        legacy.deliver(null);
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1));

        boolean[] done = {false};
        cameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override
            public void onImageConfirmation() {}

            @Override
            public void onImageCaptured(File file) {
                done[0] = true;
            }

            @Override
            public void onFailure() {
                done[0] = true;
            }
        });
        cameraView.takePicture(folder.newFile("picture.jpg"));
        long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
        while (!done[0] && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
            idle();
        }
        assertTrue("the picture never came back", done[0]);

        int before = analysisCount();
        legacy.offer(null, AnalysisPacer.MIN_INTERVAL_MILLIS / 2);
        Thread.sleep(100);
        idle();
        assertEquals("a frame just after the picture is left alone", before, analysisCount());
        legacy.deliver(null);
        assertEquals(before + 1, analysisCount());
    }

    @Test
    public void textOnAPageInTheOldCamerasFramesIsSuggestedWhereItShowsWithItsNetwork()
            throws Exception {
        Legacy legacy = openLegacy();
        assertEquals(Suggestion.DOCUMENT | Suggestion.TEXT,
                cameraView.setDetections(Suggestion.DOCUMENT | Suggestion.TEXT));
        cameraView.addSuggestionListener(listener);
        float[] page = legacy.page();
        // A sticker's two lines in the middle of the page, as the camera wrote the frame.
        float w = legacy.width;
        float h = legacy.height;
        float[] lines = {w * 0.4f, h * 0.4f, w * 0.6f, h * 0.4f, w * 0.6f, h * 0.6f,
                w * 0.4f, h * 0.6f};
        textReader.text = text(toUpright(lines, legacy.width, legacy.height, 90),
                "SSID: CameraView-Lab", "Password: framing-2026");

        legacy.deliver(page);

        assertEquals("text read is offered at once, the page after two frames", 1,
                heard.size());
        Suggestion text = heard.get(0).get(0);
        assertEquals(Suggestion.TEXT, text.getKind());
        assertEquals(2, text.getText().getBlocks().get(0).getLines().size());
        assertEquals(new WifiNetwork("CameraView-Lab", "framing-2026"), text.getWifiNetwork());
        assertEquals(Suggestion.DOCUMENT_PAGE, text.getDocumentType());
        assertNull(text.getBarcode());
        assertCornersNear(onView(lines, legacy.width, legacy.height, 90), text.getCorners());
        assertEquals(0.9f, text.getConfidence(), 1e-6f);

        legacy.deliver(page);
        List<Suggestion> both = cameraView.getSuggestions();
        assertEquals(2, both.size());
        assertEquals(Suggestion.DOCUMENT, both.get(0).getKind());
        assertEquals("one text a page", Suggestion.TEXT, both.get(1).getKind());
        assertEquals(text.getId(), both.get(1).getId());
        assertTrue(textReader.reads.get() >= 1);
    }

    @Test
    public void textAloneInACamera2FrameStreamIsReadWithoutAPage() throws Exception {
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = laidOut();
        assertEquals(Suggestion.TEXT, cameraView.setDetections(Suggestion.TEXT));
        cameraView.addSuggestionListener(listener);
        cameraView.open();
        idle();
        ImageReader reader = awaitReader();
        int width = reader.getWidth();
        int height = reader.getHeight();
        int rotation = backSensorOrientation();
        float[] sign = {width * 0.2f, height * 0.3f, width * 0.8f, height * 0.3f,
                width * 0.8f, height * 0.45f, width * 0.2f, height * 0.45f};
        textReader.text = text(toUpright(sign, width, height, rotation), "Platform 9");

        int before = analysisCount();
        ShadowSystemClock.advanceBy(Duration.ofMillis(FRAME_GAP_MILLIS));
        ShadowInjectableImageReader.offerImage(reader,
                FakeImage.yuv420Luma(width, height, width, render(null, width, height)));
        awaitAnalysis(before);

        assertEquals(1, heard.size());
        Suggestion text = heard.get(0).get(0);
        assertEquals(Suggestion.TEXT, text.getKind());
        assertEquals("Platform 9", text.getText().getText());
        assertEquals(Suggestion.DOCUMENT_NONE, text.getDocumentType());
        assertNull(text.getWifiNetwork());
        assertEquals("read turned upright as the camera's frames are", rotation,
                textReader.lastRotation);
        assertCornersNear(onView(sign, width, height, rotation), text.getCorners());
    }

    @Test
    public void aPageWithNoTextOnItIsOnlyAPage() throws Exception {
        Legacy legacy = openLegacy();
        cameraView.setDetections(Suggestion.DOCUMENT | Suggestion.TEXT);
        cameraView.addSuggestionListener(listener);
        textReader.text = new RecognizedText(Collections.<RecognizedText.Block>emptyList());

        legacy.deliver(legacy.page());
        legacy.deliver(legacy.page());

        assertEquals(1, cameraView.getSuggestions().size());
        assertEquals(Suggestion.DOCUMENT, cameraView.getSuggestions().get(0).getKind());
        assertTrue(textReader.reads.get() >= 1);
    }

    /**
     * Turning detections off never waits on the main thread (#651). The stream's thread gives the
     * camera's surface back through the main thread as it ends, so a wait there for that thread
     * only runs out, 300 ms each time.
     */
    @Test
    public void turningDetectionsOffNeverWaitsOnTheMainThread() throws Exception {
        readAFrameHeldOpen();

        MainThreadWatch watch = new MainThreadWatch(Thread.currentThread());
        String waited;
        try {
            cameraView.setDetections(0);
        } finally {
            waited = watch.stop();
            textReader.hold.countDown();
        }

        assertNull("the main thread waited" + waited, waited);
    }

    /** Nor does closing the camera with detections on (#651). */
    @Test
    public void closingWithDetectionsOnNeverWaitsOnTheMainThread() throws Exception {
        readAFrameHeldOpen();

        MainThreadWatch watch = new MainThreadWatch(Thread.currentThread());
        String waited;
        try {
            cameraView.close();
        } finally {
            waited = watch.stop();
            textReader.hold.countDown();
        }

        assertNull("the main thread waited" + waited, waited);
    }

    /**
     * A camera2 stream's readers go once the frame being read with them is done, which the main
     * thread doesn't wait for.
     */
    @Test
    public void theReadersGoOnceTheFrameBeingReadIsDone() throws Exception {
        readAFrameHeldOpen();

        cameraView.setDetections(0);
        assertFalse("the model went while a frame was read with it", textReader.closed);
        textReader.hold.countDown();

        assertTrue(ModelReleases.awaitReleased(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
        assertTrue("the model goes once the frame is done", textReader.closed);
        assertFalse(textReader.closedWhileReading);
    }

    @Test
    public void closingLetsTheTextModelGo() throws Exception {
        Legacy legacy = openLegacy();
        cameraView.setDetections(Suggestion.TEXT);
        legacy.deliver(null);

        cameraView.close();
        idle();

        assertTrue(textReader.closed);
    }

    @Test
    public void detectionsCarryOnPastATextRecognizerThatCouldNotStart() throws Exception {
        openLegacy();
        cameraView.setDetections(Suggestion.DOCUMENT | Suggestion.TEXT);
        assertNotNull(framingAnalysis());

        // ML Kit isn't set up under test, so the recogniser declines and the frames are left
        // free.
        assertFalse(cameraView.enterTextRecognizer(text -> {}, TextRecognizer.SCRIPT_LATIN));

        assertNotNull(framingAnalysis());
    }

    @Test
    public void theCallbacksActionsAreDrawnBesideWhatIsSuggestedAndATapPressesThem()
            throws Exception {
        Legacy legacy = openLegacy();
        cameraView.setDetections(Suggestion.DOCUMENT);
        List<Suggestion> offeredFor = new ArrayList<>();
        List<MenuItem> pressed = new ArrayList<>();
        cameraView.setSuggestionActionCallback(new CameraView.SuggestionActionCallback() {
            @Override
            public void onCreateSuggestionActions(@NonNull Suggestion suggestion,
                    @NonNull Menu menu) {
                offeredFor.add(suggestion);
                menu.add(Menu.NONE, 7, 0, "scan").setIcon(new ColorDrawable(Color.BLACK));
            }

            @Override
            public boolean onSuggestionActionClicked(@NonNull Suggestion suggestion,
                    @NonNull MenuItem item) {
                pressed.add(item);
                return true;
            }
        });
        legacy.deliver(legacy.page());
        legacy.deliver(legacy.page());
        assertEquals(1, offeredFor.size());
        relayout();
        SuggestionHighlight highlight = ReflectionHelpers.getField(cameraView,
                "mSuggestionHighlight");
        assertSame(cameraView, highlight.getParent());
        assertEquals(cameraView.getSuggestions(), highlight.getSubject());

        // Once out, the button is pressed by a tap on the preview where it is.
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
        float[] centre = new float[2];
        highlight.actionsAt(AnimationUtils.currentAnimationTimeMillis(), centre, new float[1]);
        tap(centre[0], centre[1]);

        assertEquals(1, pressed.size());
        assertEquals(7, pressed.get(0).getItemId());
        legacy.deliver(legacy.page());
        assertEquals("asked once while it stays", 1, offeredFor.size());
    }

    @Test
    public void anActionTheAppLeavesStartsItsIntentAndNoCallbackDrawsNothing()
            throws Exception {
        Legacy legacy = openLegacy();
        cameraView.setDetections(Suggestion.DOCUMENT);
        legacy.deliver(legacy.page());
        legacy.deliver(legacy.page());
        assertNull("nothing drawn without a callback",
                ReflectionHelpers.getField(cameraView, "mSuggestionHighlight"));
        // The view here has the application's context, not an activity's.
        Intent open = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://example.com"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        cameraView.setSuggestionActionCallback((suggestion, menu) -> menu.add("open")
                .setIcon(new ColorDrawable(Color.BLACK)).setIntent(open));
        relayout();
        SuggestionHighlight highlight = ReflectionHelpers.getField(cameraView,
                "mSuggestionHighlight");
        assertEquals("what's already in view is offered at once", cameraView.getSuggestions(),
                highlight.getSubject());
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
        float[] centre = new float[2];
        highlight.actionsAt(AnimationUtils.currentAnimationTimeMillis(), centre, new float[1]);
        tap(centre[0], centre[1]);

        Intent started = Shadows.shadowOf((android.app.Application) context)
                .getNextStartedActivity();
        assertNotNull(started);
        assertEquals(open.getData(), started.getData());

        cameraView.setSuggestionActionCallback(null);
        assertTrue("taken away with the callback", highlight.getSubject().isEmpty());
    }

    @Test
    public void unknownDetectionsAreLeftOut() {
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = laidOut();
        assertEquals(Suggestion.DOCUMENT, cameraView.setDetections(Suggestion.DOCUMENT | 1 << 8)
                & Suggestion.DOCUMENT);
        assertEquals(0, cameraView.setDetections(1 << 8));
        assertEquals("ML Kit's Latin model is on the test's classpath", Suggestion.TEXT,
                cameraView.setDetections(Suggestion.TEXT | 1 << 8));
    }

    /** A view laid out at the test's size, whose detections read text with {@link #textReader}. */
    private FakeCamera2.TestCameraView laidOut() {
        TextCameraView view = new TextCameraView(context);
        view.layout(0, 0, VIEW_WIDTH, VIEW_HEIGHT);
        return view;
    }

    /** A camera view whose detections read text with the test's stand-in for ML Kit. */
    private final class TextCameraView extends FakeCamera2.TestCameraView {
        TextCameraView(Context context) {
            super(context);
        }

        @Nullable
        @Override
        FramingAnalysis.TextReader createTextReader() {
            return textReader;
        }
    }

    /**
     * Watches a thread until stopped for it waiting on anything, as a main thread held up by a
     * join or a lock's condition does.
     */
    private static final class MainThreadWatch {
        /** The thread watched. */
        private final Thread mWatched;

        /** The thread watching. */
        private final Thread mWatcher;

        /** Whether to keep watching. */
        private volatile boolean mWatching = true;

        /** Where the watched thread was first seen waiting, or null. */
        @Nullable
        private volatile String mWaited;

        MainThreadWatch(@NonNull Thread watched) {
            mWatched = watched;
            mWatcher = new Thread(this::watch, "MainThreadWatch");
            mWatcher.setDaemon(true);
            mWatcher.start();
        }

        /** Looks at the watched thread for as long as it's watched. */
        private void watch() {
            while (mWatching && mWaited == null) {
                if (isWaiting()) {
                    StackTraceElement[] stack = mWatched.getStackTrace();
                    // Still waiting once the stack is taken, and still watched, so the stack is
                    // of the wait and of the call being watched.
                    if (mWatching && isWaiting()) {
                        StringBuilder where = new StringBuilder();
                        for (int i = 0; i < Math.min(8, stack.length); i++) {
                            where.append("\n    at ").append(stack[i]);
                        }
                        mWaited = where.toString();
                    }
                }
                Thread.yield();
            }
        }

        /** Whether the watched thread is waiting now. */
        private boolean isWaiting() {
            Thread.State state = mWatched.getState();
            return state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING;
        }

        /**
         * Stops watching.
         *
         * @return where the watched thread was seen waiting, or null if it never was
         */
        @Nullable
        String stop() throws InterruptedException {
            mWatching = false;
            mWatcher.join();
            return mWaited;
        }
    }

    /** Reads the text a test sets out of every frame, and counts the reads. */
    private static final class FakeTextReader implements FramingAnalysis.TextReader {
        /** What every frame says, in the frame turned upright. */
        volatile RecognizedText text;

        /** How many frames have been read. */
        final AtomicInteger reads = new AtomicInteger();

        /** The turn the last frame was read with. */
        volatile int lastRotation = -1;

        /** Whether the model has been let go. */
        volatile boolean closed;

        /** Holds each camera2 frame's read until counted down, where set. */
        @Nullable
        volatile CountDownLatch hold;

        /** Counted down as a camera2 frame's read starts. */
        final CountDownLatch reading = new CountDownLatch(1);

        /** Whether a camera2 frame is being read now. */
        volatile boolean isReading;

        /** Whether the model was let go while a frame was being read with it. */
        volatile boolean closedWhileReading;

        @Nullable
        @Override
        public RecognizedText read(@NonNull Image image, int rotationDegrees) {
            isReading = true;
            try {
                reads.incrementAndGet();
                lastRotation = rotationDegrees;
                reading.countDown();
                awaitHold();
                return text;
            } finally {
                isReading = false;
            }
        }

        /**
         * Waits for {@link #hold}, as a model's read waits for its native work, which a stream
         * closing doesn't interrupt.
         */
        private void awaitHold() {
            CountDownLatch latch = hold;
            if (latch == null) {
                return;
            }
            boolean interrupted = false;
            while (true) {
                try {
                    if (!latch.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                        throw new AssertionError("the held read was never let go");
                    }
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        @Nullable
        @Override
        public RecognizedText readNv21(@NonNull byte[] nv21, int width, int height,
                int rotationDegrees) {
            reads.incrementAndGet();
            lastRotation = rotationDegrees;
            return text;
        }

        @Override
        public void close() {
            closedWhileReading |= isReading;
            closed = true;
        }
    }

    /** Text of one block at these corners, a line each at the same place. */
    private static RecognizedText text(float[] corners, String... lines) {
        List<RecognizedText.Line> read = new ArrayList<>();
        for (String line : lines) {
            read.add(new RecognizedText.Line(line, corners, 0.9f, "en",
                    Collections.<RecognizedText.Word>emptyList()));
        }
        return new RecognizedText(Collections.singletonList(new RecognizedText.Block(
                String.join(" ", lines), corners, 0.9f, "en", read)));
    }

    /** Points in a frame as they are once it is turned upright, as ML Kit reports them. */
    private static float[] toUpright(float[] inFrame, int width, int height, int rotation) {
        float[] upright = new float[inFrame.length];
        for (int i = 0; i < inFrame.length; i += 2) {
            float x = inFrame[i];
            float y = inFrame[i + 1];
            switch (rotation) {
                case 90:
                    upright[i] = height - y;
                    upright[i + 1] = x;
                    break;
                case 180:
                    upright[i] = width - x;
                    upright[i + 1] = height - y;
                    break;
                case 270:
                    upright[i] = y;
                    upright[i + 1] = width - x;
                    break;
                default:
                    upright[i] = x;
                    upright[i + 1] = y;
            }
        }
        return upright;
    }

    /** The old camera API's camera, open, and frames delivered through its preview callback. */
    private Legacy openLegacy() {
        Camera.CameraInfo info = new Camera.CameraInfo();
        info.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
        info.orientation = 90;
        ShadowCamera.addCameraInfo(0, info);
        CameraView.setDefaultBackend(CameraView.Backend.LEGACY);
        cameraView = laidOut();
        cameraView.open();
        idle();
        assertTrue(cameraView.isOpen());
        assertEquals(CameraView.Backend.LEGACY, cameraView.getBackend());
        Camera camera = ReflectionHelpers.getField(
                ReflectionHelpers.getField(cameraView, "mCameraModule"), "mCamera");
        return new Legacy(camera);
    }

    private final class Legacy {
        final Camera camera;
        final int width;
        final int height;

        Legacy(Camera camera) {
            this.camera = camera;
            Camera.Size size = camera.getParameters().getPreviewSize();
            width = size.width;
            height = size.height;
        }

        /** A page in the middle of the frame, a little turned. */
        float[] page() {
            return new float[] {width * 0.3f, height * 0.2f, width * 0.72f, height * 0.24f,
                    width * 0.7f, height * 0.8f, width * 0.28f, height * 0.76f};
        }

        /** Hands the camera a frame showing a page here, or none, and waits for it to be read. */
        void deliver(float[] page) throws InterruptedException {
            int before = analysisCount();
            offer(page, FRAME_GAP_MILLIS);
            awaitAnalysis(before);
        }

        /** Hands the camera a frame this long after the last. */
        void offer(float[] page, long afterMillis) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(afterMillis));
            byte[] luma = render(page, width, height);
            byte[] nv21 = new byte[width * height * 3 / 2];
            System.arraycopy(luma, 0, nv21, 0, luma.length);
            for (int i = luma.length; i < nv21.length; i++) {
                nv21[i] = (byte) 128;
            }
            ShadowCamera shadowCamera = Shadow.extract(camera);
            shadowCamera.invokePreviewCallback(nv21);
        }
    }

    /**
     * Opens a camera2 camera reading text, and hands it a frame whose read holds until the test
     * counts {@link FakeTextReader#hold} down.
     */
    private void readAFrameHeldOpen() throws Exception {
        FakeCamera2.addBackAndFrontCameras(context);
        cameraView = laidOut();
        textReader.hold = new CountDownLatch(1);
        assertEquals(Suggestion.TEXT, cameraView.setDetections(Suggestion.TEXT));
        cameraView.open();
        idle();
        ImageReader reader = awaitReader();
        int width = reader.getWidth();
        int height = reader.getHeight();
        ShadowSystemClock.advanceBy(Duration.ofMillis(FRAME_GAP_MILLIS));
        ShadowInjectableImageReader.offerImage(reader,
                FakeImage.yuv420Luma(width, height, width, render(null, width, height)));
        assertTrue("the frame is read",
                textReader.reading.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
    }

    private int analysisCount() {
        FramingAnalysis analysis = framingAnalysis();
        return analysis == null ? 0 : analysis.getAnalysisCount();
    }

    private void awaitAnalysis(int before) throws InterruptedException {
        long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
        while (analysisCount() <= before && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
            idle();
        }
        assertTrue("the frame was never looked at", analysisCount() > before);
    }

    private FramingAnalysis framingAnalysis() {
        return ReflectionHelpers.getField(cameraView, "mFramingAnalysis");
    }

    private ImageReader awaitReader() throws InterruptedException {
        long deadline = System.currentTimeMillis() + TIMEOUT_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            idle();
            ImageReader reader = ShadowInjectableImageReader.latestReader(
                    ImageFormat.YUV_420_888);
            if (reader != null) {
                return reader;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("framing analysis never asked for frames");
    }

    private int backSensorOrientation() throws Exception {
        CameraManager manager = context.getSystemService(CameraManager.class);
        Integer orientation = manager.getCameraCharacteristics(FakeCamera2.BACK_ID)
                .get(CameraCharacteristics.SENSOR_ORIENTATION);
        return orientation == null ? 0 : orientation;
    }

    /** Where frame points land on the view, put clockwise from the top left. */
    private static float[] onView(float[] inFrame, int width, int height, int orientation) {
        float[] points = inFrame.clone();
        SubjectTracking.frameToView(
                new SubjectTracking.FrameShape(width, height, orientation, false),
                new SubjectTracking.Geometry(VIEW_WIDTH, VIEW_HEIGHT, 0)).mapPoints(points);
        return FramingAnalysis.clockwiseFromTopLeft(points);
    }

    private static void assertCornersNear(float[] expected, PointF[] corners) {
        // The detector reads the frame shrunk to 256 pixels across, and the view is larger.
        float tolerance = VIEW_HEIGHT / 256f * 4;
        for (int i = 0; i < 4; i++) {
            assertEquals("x of corner " + i, expected[i * 2], corners[i].x, tolerance);
            assertEquals("y of corner " + i, expected[i * 2 + 1], corners[i].y, tolerance);
        }
    }

    /** A dark frame with a bright page at these corners, or none. */
    private static byte[] render(float[] page, int width, int height) {
        byte[] luma = new byte[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                luma[y * width + x] = (byte) (page != null && inside(page, x + 0.5f, y + 0.5f)
                        ? 225 : 35);
            }
        }
        return luma;
    }

    /** Whether a point is inside a convex quadrilateral whose corners go round clockwise. */
    private static boolean inside(float[] quad, float x, float y) {
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            float cross = (quad[j * 2] - quad[i * 2]) * (y - quad[i * 2 + 1])
                    - (quad[j * 2 + 1] - quad[i * 2 + 1]) * (x - quad[i * 2]);
            if (cross < 0) {
                return false;
            }
        }
        return true;
    }

    private static void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    /** Lays the camera view out again, as the next frame would once a view is added to it. */
    private void relayout() {
        cameraView.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(VIEW_WIDTH,
                        android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(VIEW_HEIGHT,
                        android.view.View.MeasureSpec.EXACTLY));
        cameraView.layout(0, 0, VIEW_WIDTH, VIEW_HEIGHT);
    }

    /** Taps the camera view here, as a finger does. */
    private void tap(float x, float y) {
        long down = android.os.SystemClock.uptimeMillis();
        cameraView.dispatchTouchEvent(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN,
                x, y, 0));
        cameraView.dispatchTouchEvent(MotionEvent.obtain(down, down + 50, MotionEvent.ACTION_UP,
                x, y, 0));
        idle();
    }
}
