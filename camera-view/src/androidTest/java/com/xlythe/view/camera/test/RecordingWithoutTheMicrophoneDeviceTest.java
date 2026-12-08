package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraError;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResult;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A recording asked for without the microphone permission, on every backend. A recording with
 * sound is refused, saying which permission is missing, and the camera stays open and goes on
 * taking pictures (#529, #538). A time-lapse or slow motion records no sound, so it goes ahead:
 * its file plays and has no audio track.
 *
 * <p>Runs only with the permission revoked, which a test can't do to its own running process:
 * {@code adb shell pm revoke com.xlythe.view.camera.test android.permission.RECORD_AUDIO} after
 * the install. Otherwise it skips.</p>
 */
@RunWith(Parameterized.class)
public final class RecordingWithoutTheMicrophoneDeviceTest {
    private static final String TAG = "NoMicrophoneDeviceTest";

    /** How long the camera has to open, and a capture to be reported. */
    private static final long TIMEOUT_SECONDS = 30;

    /** How long a recording that isn't refused runs before it is stopped. */
    private static final long RECORD_MILLIS = 2_000;

    /** How many times faster than it was recorded the time-lapse plays. */
    private static final int TIME_LAPSE_SPEED = 10;

    /** How long the time-lapse is recorded for: long enough to keep a couple of dozen frames. */
    private static final long TIME_LAPSE_MILLIS = 8_000;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(
                CameraView.Backend.CAMERA2,
                CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions =
            GrantPermissionRule.grant(Manifest.permission.CAMERA);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend backend;

    public RecordingWithoutTheMicrophoneDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue("runs with RECORD_AUDIO revoked",
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED);
        DeviceState.assumeATestableCamera();
        DeviceState.assumeTheBackendCanRecord(backend);
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void theCameraStaysOpenAndTakesPictures() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File video = File.createTempFile("nomic", ".mp4", context.getCacheDir());
        File picture = File.createTempFile("nomic", ".jpg", context.getCacheDir());
        AtomicInteger closes = new AtomicInteger();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario, closes);
            try {
                CaptureResult recording = record(camera, video, RECORD_MILLIS);
                Log.i(TAG, backend + " recording: " + recording);
                assertTrue(backend + " refuses the recording: " + recording,
                        recording instanceof CaptureResult.Failure);
                CameraError error = ((CaptureResult.Failure) recording).getError();
                assertTrue(backend + " says why: " + error,
                        error instanceof CameraError.PermissionDenied);
                assertEquals(Manifest.permission.RECORD_AUDIO,
                        ((CameraError.PermissionDenied) error).getPermission());

                assertTrue(backend + " stays open", onMain(camera::isOpen));
                CaptureResult taken = takePicture(camera, picture);
                Log.i(TAG, backend + " picture after: " + taken);
                assertTrue(backend + " takes a picture after: " + taken,
                        taken instanceof CaptureResult.Success);
                assertEquals(backend + " never closed", 0, closes.get());
            } finally {
                scenario.onActivity(activity -> activity.getCameraView().close());
            }
        } finally {
            video.delete();
            picture.delete();
        }
    }

    /**
     * A time-lapse, which records no sound, records without the permission: the file has frames
     * that decode and no audio track, and the camera stays open.
     */
    @Test
    public void aTimeLapseRecordsWithoutSound() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File video = File.createTempFile("nomic", ".mp4", context.getCacheDir());
        AtomicInteger closes = new AtomicInteger();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario, closes);
            try {
                onMain(() -> camera.setTimeLapseSpeed(TIME_LAPSE_SPEED));
                CaptureResult recording = record(camera, video, TIME_LAPSE_MILLIS);
                Log.i(TAG, backend + " time-lapse: " + recording);
                assertTrue(backend + " records the time-lapse: " + recording,
                        recording instanceof CaptureResult.Success);

                int frames = videoFrames(video);
                int audioTracks = audioTracks(video);
                Bitmap frame = firstFrame(video);
                Log.i(TAG, backend + " time-lapse file: " + video.length() + " bytes, " + frames
                        + " frames, " + audioTracks + " audio tracks, first frame "
                        + (frame == null ? "none" : frame.getWidth() + "x" + frame.getHeight()));
                assertTrue(backend + " wrote frames", frames > 0);
                assertNotNull(backend + "'s first frame decodes", frame);
                assertEquals(backend + " wrote no sound", 0, audioTracks);
                assertTrue(backend + " stays open", onMain(camera::isOpen));
                assertEquals(backend + " never closed", 0, closes.get());
            } finally {
                scenario.onActivity(activity -> {
                    activity.getCameraView().setTimeLapseSpeed(1);
                    activity.getCameraView().close();
                });
            }
        } finally {
            video.delete();
        }
    }

    /**
     * Slow motion, which records no sound either, records without the permission where the
     * camera has it: the file has frames that decode and no audio track, and the camera stays
     * open. Skips where the camera offers no slow motion.
     */
    @Test
    public void aSlowMotionRecordsWithoutSound() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File video = File.createTempFile("nomic", ".mp4", context.getCacheDir());
        AtomicInteger closes = new AtomicInteger();
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            CameraView camera = open(scenario, closes);
            try {
                List<Integer> rates = onMain(camera::getSupportedSlowMotionFrameRates);
                Log.i(TAG, backend + " slow-motion rates: " + rates);
                Assume.assumeFalse(backend + " records no slow motion here", rates.isEmpty());
                int rate = Collections.max(rates);
                onMain(() -> camera.setSlowMotionFrameRate(rate));
                CaptureResult recording = record(camera, video, RECORD_MILLIS);
                Log.i(TAG, backend + " slow motion at " + rate + " fps: " + recording);
                assertTrue(backend + " records the slow motion: " + recording,
                        recording instanceof CaptureResult.Success);

                int frames = videoFrames(video);
                int audioTracks = audioTracks(video);
                Bitmap frame = firstFrame(video);
                Log.i(TAG, backend + " slow-motion file: " + video.length() + " bytes, " + frames
                        + " frames, " + audioTracks + " audio tracks, first frame "
                        + (frame == null ? "none" : frame.getWidth() + "x" + frame.getHeight()));
                assertTrue(backend + " wrote frames", frames > 0);
                assertNotNull(backend + "'s first frame decodes", frame);
                assertEquals(backend + " wrote no sound", 0, audioTracks);
                assertTrue(backend + " stays open", onMain(camera::isOpen));
                assertEquals(backend + " never closed", 0, closes.get());
            } finally {
                scenario.onActivity(activity -> {
                    activity.getCameraView().setSlowMotionFrameRate(0);
                    activity.getCameraView().close();
                });
            }
        } finally {
            video.delete();
        }
    }

    /**
     * Starts a recording, stops it after {@code recordMillis} if it is still going, and returns
     * its report.
     */
    @NonNull
    private CaptureResult record(@NonNull CameraView camera, @NonNull File file,
            long recordMillis) throws Exception {
        CountDownLatch reported = new CountDownLatch(1);
        AtomicReference<CaptureResult> result = new AtomicReference<>();
        onMain(() -> camera.startRecording(file, captured -> {
            result.set(captured);
            reported.countDown();
        }));
        if (!reported.await(recordMillis, TimeUnit.MILLISECONDS)) {
            onMain(() -> {
                if (camera.isRecording()) {
                    camera.stopRecording();
                }
            });
        }
        assertTrue(backend + " never reported the recording",
                reported.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        CaptureResult captured = result.get();
        assertNotNull(captured);
        return captured;
    }

    /** Takes a picture and returns its report. */
    @NonNull
    private CaptureResult takePicture(@NonNull CameraView camera, @NonNull File file)
            throws Exception {
        CountDownLatch reported = new CountDownLatch(1);
        AtomicReference<CaptureResult> result = new AtomicReference<>();
        onMain(() -> camera.takePicture(file, captured -> {
            result.set(captured);
            reported.countDown();
        }));
        assertTrue(backend + " never reported the picture",
                reported.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        CaptureResult captured = result.get();
        assertNotNull(captured);
        return captured;
    }

    /** How many samples the file's video track holds, or 0 if it has none. */
    private static int videoFrames(@NonNull File file) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    extractor.selectTrack(i);
                    int frames = 0;
                    while (extractor.getSampleTime() >= 0) {
                        frames++;
                        extractor.advance();
                    }
                    return frames;
                }
            }
            return 0;
        } finally {
            extractor.release();
        }
    }

    /** How many audio tracks the file holds. */
    private static int audioTracks(@NonNull File file) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            int audio = 0;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audio++;
                }
            }
            return audio;
        } finally {
            extractor.release();
        }
    }

    /** The file's first frame, decoded, or null if none decodes. */
    @Nullable
    private static Bitmap firstFrame(@NonNull File file) throws Exception {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            return retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
        } finally {
            retriever.release();
        }
    }

    /**
     * Opens the activity's camera on the backend under test, waits until it is usable, and
     * counts each close from then on.
     */
    @NonNull
    private CameraView open(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull AtomicInteger closes) throws InterruptedException {
        CountDownLatch opened = new CountDownLatch(1);
        AtomicReference<CameraView> held = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            held.set(camera);
            camera.setShutterSoundEnabled(false);
            camera.setImageConfirmationEnabled(false);
            camera.setVideoConfirmationEnabled(false);
            camera.setOnCameraStateChangedListener(
                    new CameraView.OnCameraStateChangedListener() {
                        @Override public void onCameraOpened() {
                            opened.countDown();
                        }

                        @Override public void onCameraClosed() {
                            if (opened.getCount() == 0) {
                                closes.incrementAndGet();
                            }
                        }
                    });
            if (camera.isOpen()) {
                opened.countDown();
            } else {
                camera.open();
            }
        });
        assertTrue("the " + backend + " backend did not open "
                        + DeviceState.whyTheCameraMightNotOpen(),
                opened.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        CameraView camera = held.get();
        assertNotNull(camera);
        DeviceState.turnTheFlashOff(camera);
        return camera;
    }
}
