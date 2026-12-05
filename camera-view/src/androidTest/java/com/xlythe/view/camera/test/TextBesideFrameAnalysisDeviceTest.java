package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.FrameStream;
import com.xlythe.view.camera.text.TextRecognizer;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Text recognition and frame analysis at once, on every backend (#455).
 *
 * <p>On Camera2 both read frames through a stream, and a session has room for one, so the one
 * started second took the first's place: the first was never handed a surface and gave up after
 * ten seconds, with no error to the app. Each test here runs both for longer than that and asks
 * that both are still being fed at the end, in either order.</p>
 *
 * <p>What the camera sees on an emulator has no text in it, so recognition reports empty text;
 * a report is a frame read. The original camera API cannot analyze frames, which
 * {@link CameraView#startFrameAnalysis} says by returning false, and there recognition is asked
 * to carry on regardless.</p>
 */
@RunWith(Parameterized.class)
public final class TextBesideFrameAnalysisDeviceTest {
    /** The tag this logs what it counted under. */
    private static final String TAG = "TextBesideAnalysis";

    /**
     * How long both run before they are counted: past the ten seconds a stream waits for its
     * surface before it gives up, which is how the first one used to stop.
     */
    private static final long WARM_MILLIS = 12_000;

    /** How long both are counted for once warm. */
    private static final long COUNT_MILLIS = 4_000;

    /** How long the camera is given to open. */
    private static final long OPEN_SECONDS = 15;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(
                CameraView.Backend.CAMERA2,
                CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    private final CameraView.Backend backend;

    public TextBesideFrameAnalysisDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        DeviceState.assumeATestableCamera();
        // Both read YUV_420_888 frames, which an emulator older than API 29 dies filling.
        DeviceState.assumeYuvBuffersWork();
        Assume.assumeTrue("the app has no Latin text model",
                TextRecognizer.isAvailable(TextRecognizer.SCRIPT_LATIN));
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /** Text first, then frame analysis, as an app reading plates and finding cars starts them. */
    @Test
    public void textStartedFirstKeepsReadingBesideFrameAnalysis() throws Exception {
        bothKeepReading(true /* textFirst */);
    }

    /** Frame analysis first, then text. */
    @Test
    public void frameAnalysisStartedFirstKeepsReadingBesideText() throws Exception {
        bothKeepReading(false /* textFirst */);
    }

    private void bothKeepReading(boolean textFirst) throws Exception {
        AtomicInteger texts = new AtomicInteger();
        AtomicInteger frames = new AtomicInteger();
        CountDownLatch opened = new CountDownLatch(1);
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setOnCameraStateChangedListener(
                        new CameraView.OnCameraStateChangedListener() {
                            @Override
                            public void onCameraOpened() {
                                opened.countDown();
                            }

                            @Override
                            public void onCameraClosed() {}
                        });
                camera.open();
            });
            assertTrue("the camera should open on " + backend,
                    opened.await(OPEN_SECONDS, TimeUnit.SECONDS));

            boolean[] started = new boolean[2];
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                if (textFirst) {
                    started[0] = startText(camera, texts);
                    started[1] = startFrames(camera, frames);
                } else {
                    started[1] = startFrames(camera, frames);
                    started[0] = startText(camera, texts);
                }
            });
            assertTrue("text recognition should start on " + backend, started[0]);
            // The original camera API reads no frames for an app, and says so.
            assertEquals("frame analysis starts everywhere but the original camera API",
                    backend != CameraView.Backend.LEGACY, started[1]);

            SystemClock.sleep(WARM_MILLIS);
            int textsBefore = texts.get();
            int framesBefore = frames.get();
            SystemClock.sleep(COUNT_MILLIS);
            int textsRead = texts.get() - textsBefore;
            int framesRead = frames.get() - framesBefore;
            Log.i(TAG, backend + (textFirst ? " text first" : " frames first") + ": "
                    + textsRead + " texts and " + framesRead + " frames in the last "
                    + COUNT_MILLIS + " ms; " + texts.get() + " and " + frames.get() + " in all");

            boolean[] running = new boolean[2];
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                running[0] = camera.isRecognizingText();
                running[1] = camera.isAnalyzingFrames();
                camera.exitTextRecognizer();
                camera.stopFrameAnalysis();
                camera.close();
            });
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();

            assertTrue("text recognition should still read frames on " + backend
                    + " after " + WARM_MILLIS + " ms", textsRead > 0);
            assertTrue(running[0]);
            if (started[1]) {
                assertTrue("frame analysis should still be fed on " + backend
                        + " after " + WARM_MILLIS + " ms", framesRead > 0);
                assertTrue("frame analysis should still be running on " + backend,
                        running[1]);
            }
        }
    }

    private static boolean startText(CameraView camera, AtomicInteger texts) {
        return camera.enterTextRecognizer(text -> texts.incrementAndGet(),
                TextRecognizer.SCRIPT_LATIN);
    }

    private static boolean startFrames(CameraView camera, AtomicInteger frames) {
        // Capped, as a detector asks for its frames, so the two ask for different sizes.
        return camera.startFrameAnalysis(frame -> frames.incrementAndGet(),
                new FrameStream.Params().setMaxSize(new Size(640, 480)));
    }
}
