package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.media.FakeImage;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.face.FaceDetector;
import com.xlythe.view.camera.SmileDetector.SmileTrigger;
import com.xlythe.view.camera.stream.VideoRecorder;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The smile shutter's detector: when everyone has smiled long enough to report, and that one long
 * smile is one report.
 *
 * <p>The decision is tested on its own with probabilities chosen frame by frame, and then through
 * the analyzer with ML Kit's detector stood in for by a mock that answers each frame with faces.
 * Times are the frames' own, in nanoseconds; a third of a second is the hold.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class SmileDetectorTest {
    /** A frame interval at 30 frames a second. */
    private static final long FRAME_NANOS = 33_333_333L;
    /** Longer than any frame here should take, since each task is already complete. */
    private static final long JOIN_MILLIS = 5_000;

    /** The faces the stand-in detector finds in the next frame, as smiling probabilities. */
    private final List<Float> nextFaces = new ArrayList<>();
    /** How many smiles the detector reported. */
    private final AtomicInteger smiles = new AtomicInteger();
    private FaceDetector faceDetector;
    private SmileDetector detector;

    @Before
    public void setUp() {
        // ML Kit reads its context to make an InputImage.
        MlKitForTests.bringUp();
        faceDetector = mock(FaceDetector.class);
        when(faceDetector.process(any(InputImage.class))).thenAnswer(invocation -> {
            List<com.google.mlkit.vision.face.Face> faces = new ArrayList<>();
            for (Float smiling : nextFaces) {
                com.google.mlkit.vision.face.Face face =
                        mock(com.google.mlkit.vision.face.Face.class);
                when(face.getSmilingProbability()).thenReturn(smiling);
                faces.add(face);
            }
            return Tasks.forResult(faces);
        });
        detector = new SmileDetector(smiles::incrementAndGet, Runnable::run, faceDetector);
    }

    @After
    public void tearDown() {
        detector.close();
        MlKitForTests.takeDown();
    }

    @Test
    public void everyoneSmilingForAMomentIsOneSmile() {
        SmileTrigger trigger = new SmileTrigger();
        long t = 0;
        assertFalse("a smile has to last", trigger.onFrame(new float[] {0.9f, 0.8f}, t));
        t += SmileTrigger.HOLD_NANOS / 2;
        assertFalse(trigger.onFrame(new float[] {0.9f, 0.8f}, t));
        t += SmileTrigger.HOLD_NANOS / 2;
        assertTrue("held for the whole moment", trigger.onFrame(new float[] {0.9f, 0.8f}, t));
        t += FRAME_NANOS;
        assertFalse("and reported once", trigger.onFrame(new float[] {0.9f, 0.8f}, t));
    }

    @Test
    public void oneFaceNotSmilingHoldsTheShutter() {
        SmileTrigger trigger = new SmileTrigger();
        for (long t = 0; t <= 2 * SmileTrigger.HOLD_NANOS; t += FRAME_NANOS) {
            assertFalse(trigger.onFrame(new float[] {0.95f, 0.4f}, t));
        }
    }

    @Test
    public void aFaceThatCannotBeClassifiedIsNotSmiling() {
        SmileTrigger trigger = new SmileTrigger();
        for (long t = 0; t <= 2 * SmileTrigger.HOLD_NANOS; t += FRAME_NANOS) {
            assertFalse(trigger.onFrame(new float[] {0.95f, Float.NaN}, t));
        }
    }

    @Test
    public void nobodyInFrameIsNoSmile() {
        SmileTrigger trigger = new SmileTrigger();
        for (long t = 0; t <= 2 * SmileTrigger.HOLD_NANOS; t += FRAME_NANOS) {
            assertFalse(trigger.onFrame(new float[0], t));
        }
    }

    @Test
    public void aSmileBrokenOffStartsTheMomentAgain() {
        SmileTrigger trigger = new SmileTrigger();
        long t = 0;
        trigger.onFrame(new float[] {0.9f}, t);
        t += SmileTrigger.HOLD_NANOS - FRAME_NANOS;
        trigger.onFrame(new float[] {0.9f}, t);
        t += FRAME_NANOS;
        assertFalse("the smile dropped just before the moment was up",
                trigger.onFrame(new float[] {0.5f}, t));
        t += FRAME_NANOS;
        assertFalse(trigger.onFrame(new float[] {0.9f}, t));
        t += SmileTrigger.HOLD_NANOS - FRAME_NANOS;
        assertFalse("the moment counts from the smile's return",
                trigger.onFrame(new float[] {0.9f}, t));
        t += FRAME_NANOS;
        assertTrue(trigger.onFrame(new float[] {0.9f}, t));
    }

    @Test
    public void aSmileWaveringAroundTheThresholdIsStillOneSmile() {
        SmileTrigger trigger = new SmileTrigger();
        long t = 0;
        trigger.onFrame(new float[] {0.9f}, t);
        t += SmileTrigger.HOLD_NANOS;
        assertTrue(trigger.onFrame(new float[] {0.9f}, t));
        for (int i = 0; i < 30; i++) {
            t += FRAME_NANOS;
            float wavering = i % 2 == 0 ? 0.65f : 0.75f;
            assertFalse("not faded below " + SmileTrigger.FADED,
                    trigger.onFrame(new float[] {wavering}, t));
        }
    }

    @Test
    public void aSmileThatFadesCanBeReportedAgain() {
        SmileTrigger trigger = new SmileTrigger();
        long t = 0;
        trigger.onFrame(new float[] {0.9f}, t);
        t += SmileTrigger.HOLD_NANOS;
        assertTrue(trigger.onFrame(new float[] {0.9f}, t));

        t += FRAME_NANOS;
        trigger.onFrame(new float[] {0.1f}, t);
        t += FRAME_NANOS;
        trigger.onFrame(new float[] {0.9f}, t);
        t += SmileTrigger.HOLD_NANOS;
        assertTrue("a second smile, after the first faded",
                trigger.onFrame(new float[] {0.9f}, t));
    }

    @Test
    public void everyoneLeavingTheFrameEndsTheSmile() {
        SmileTrigger trigger = new SmileTrigger();
        long t = 0;
        trigger.onFrame(new float[] {0.9f}, t);
        t += SmileTrigger.HOLD_NANOS;
        assertTrue(trigger.onFrame(new float[] {0.9f}, t));

        t += FRAME_NANOS;
        trigger.onFrame(new float[0], t);
        t += FRAME_NANOS;
        trigger.onFrame(new float[] {0.9f}, t);
        t += SmileTrigger.HOLD_NANOS;
        assertTrue(trigger.onFrame(new float[] {0.9f}, t));
    }

    @Test
    public void theAnalyzerReportsWhatTheModelSees() {
        nextFaces.add(0.9f);
        nextFaces.add(0.85f);

        long t = 1_000_000_000L;
        for (int frame = 0; frame <= 12; frame++) {
            analyze(t);
            t += FRAME_NANOS;
        }

        verify(faceDetector, times(13)).process(any(InputImage.class));
        assertEquals("twelve frames span the moment, and the smile is reported once",
                1, smiles.get());
    }

    @Test
    public void theAnalyzerTreatsAnUnclassifiedFaceAsNotSmiling() {
        nextFaces.add(0.9f);
        nextFaces.add(null);

        long t = 0;
        for (int frame = 0; frame <= 20; frame++) {
            analyze(t);
            t += FRAME_NANOS;
        }

        assertEquals(0, smiles.get());
    }

    @Test
    public void aClosedDetectorReportsNothingAndReleasesTheModel() {
        nextFaces.add(0.9f);
        detector.close();

        long t = 0;
        for (int frame = 0; frame <= 20; frame++) {
            analyze(t);
            t += FRAME_NANOS;
        }

        assertEquals(0, smiles.get());
        verify(faceDetector).close();
        verify(faceDetector, times(0)).process(any(InputImage.class));
    }

    @Test
    public void aFailedFrameReportsNothing() {
        when(faceDetector.process(any(InputImage.class)))
                .thenReturn(Tasks.forException(new IllegalStateException("the model gave up")));

        long t = 0;
        for (int frame = 0; frame <= 20; frame++) {
            analyze(t);
            t += FRAME_NANOS;
        }

        assertEquals(0, smiles.get());
    }

    @Test
    public void mlKitIsOnThisClasspath() {
        assertTrue("the tests compile against face detection", SmileDetector.isAvailable());
    }

    /**
     * Hands the detector one frame taken at a moment, on a thread of its own as the frame stream
     * does, since ML Kit's tasks may not be waited on from the main thread.
     */
    private void analyze(long timestampNanos) {
        FrameStream stream = FrameStream.forLibrary(new VideoRecorder.Canvas() {
            @Override public void attachSurface(VideoRecorder.SurfaceProvider provider) {}

            @Override public void detachSurface(VideoRecorder.SurfaceProvider provider) {}
        }, new FrameStream.Params(), detector);
        FakeImage image = FakeImage.yuv(4, 2, timestampNanos);
        FrameStream.Frame frame = stream.new Frame(image, 90, false);
        Thread thread = new Thread(() -> {
            detector.onFrame(frame);
            image.close();
        }, "FrameAnalysis");
        thread.start();
        try {
            thread.join(JOIN_MILLIS);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
        assertFalse("the frame was never finished with", thread.isAlive());
    }
}
