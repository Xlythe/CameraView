package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.FakeImage;

import androidx.annotation.NonNull;

import com.xlythe.view.camera.stream.VideoRecorder;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * The palm detector hands the model each frame upright and small, reports a palm held for a
 * moment once, on the executor it was given, and goes quiet once closed. MediaPipe's model does
 * not run off a device, so a recognizer that answers as told stands in for it.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class PalmDetectorTest {
    /** A frame every 33 ms, in nanoseconds. */
    private static final long FRAME_NANOS = 33_000_000L;

    private final FakeRecognizer recognizer = new FakeRecognizer();
    private int palms;
    private final PalmDetector detector = new PalmDetector(() -> palms++, Runnable::run,
            recognizer);

    @Test
    public void aPalmHeldUpForAMomentIsReportedOnce() {
        recognizer.palm = true;

        for (int i = 0; i < 60; i++) {
            analyze(1_000_000_000L + i * FRAME_NANOS, 0);
        }

        assertEquals(1, palms);
    }

    @Test
    public void aGlimpseOfAPalmIsNot() {
        recognizer.palm = true;
        for (int i = 0; i < 5; i++) {
            analyze(i * FRAME_NANOS, 0);
        }
        recognizer.palm = false;
        for (int i = 5; i < 60; i++) {
            analyze(i * FRAME_NANOS, 0);
        }

        assertEquals(0, palms);
    }

    @Test
    public void theModelSeesTheFrameUprightAndSmall() {
        analyze(1L, 90, 1920, 1080);

        assertEquals("turned upright", 1080 / 3, recognizer.widths.get(0).intValue());
        assertEquals(1920 / 3, recognizer.heights.get(0).intValue());
    }

    @Test
    public void theModelsTimestampsAlwaysRise() {
        analyze(5_000_000L, 0);
        analyze(5_000_000L, 0);
        analyze(1_000_000L, 0);

        assertEquals(5L, recognizer.timestamps.get(0).longValue());
        assertEquals(6L, recognizer.timestamps.get(1).longValue());
        assertEquals(7L, recognizer.timestamps.get(2).longValue());
    }

    @Test
    public void aModelThatFailsCountsForNothing() {
        recognizer.palm = true;
        recognizer.fail = true;

        for (int i = 0; i < 60; i++) {
            analyze(i * FRAME_NANOS, 0);
        }

        assertEquals(0, palms);
    }

    @Test
    public void aClosedDetectorReportsNothingAndReleasesTheModelOnce() {
        recognizer.palm = true;
        detector.close();
        detector.close();

        for (int i = 0; i < 60; i++) {
            analyze(i * FRAME_NANOS, 0);
        }

        assertEquals(0, palms);
        assertEquals(1, recognizer.closes);
        assertTrue("the model saw nothing", recognizer.widths.isEmpty());
    }

    @Test
    public void mediaPipeIsFoundOnTheClasspath() {
        assertTrue("the tests include tasks-vision", PalmDetector.isAvailable());
    }

    @Test
    public void withoutTheModelTheDetectorRefusesToStart() {
        Context context = RuntimeEnvironment.getApplication();

        assertThrows("no gesture_recognizer.task in the test assets",
                IllegalStateException.class, () -> new PalmDetector(context, () -> {}));
        assertThrows(IllegalStateException.class, () -> new PalmDetector(context,
                new File(context.getCacheDir(), "missing.task"), () -> {}));
    }

    private void analyze(long timestampNanos, int rotation) {
        analyze(timestampNanos, rotation, 64, 48);
    }

    private void analyze(long timestampNanos, int rotation, int width, int height) {
        FrameStream stream = FrameStream.forLibrary(new VideoRecorder.Canvas() {
            @Override public void attachSurface(VideoRecorder.SurfaceProvider provider) {}

            @Override public void detachSurface(VideoRecorder.SurfaceProvider provider) {}
        }, new FrameStream.Params(), detector);
        FakeImage image = FakeImage.yuv420(width, height, 0, 2, timestampNanos);
        detector.onFrame(stream.new Frame(image, rotation, false));
        image.close();
    }

    /** Says there is a palm, or not, as told, and records what it was given. */
    private static final class FakeRecognizer implements PalmDetector.Recognizer {
        final List<Integer> widths = new ArrayList<>();
        final List<Integer> heights = new ArrayList<>();
        final List<Long> timestamps = new ArrayList<>();
        boolean palm;
        boolean fail;
        int closes;

        @Override
        public boolean hasOpenPalm(@NonNull Bitmap upright, long timestampMillis) {
            if (fail) {
                throw new IllegalStateException("the model failed");
            }
            widths.add(upright.getWidth());
            heights.add(upright.getHeight());
            timestamps.add(timestampMillis);
            return palm;
        }

        @Override
        public void close() {
            closes++;
        }
    }
}
