package com.xlythe.view.camera.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.camera.core.Preview;
import androidx.camera.video.VideoCapture;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A steadied CameraX recording on a phone where CameraX shares one stream between the preview
 * and the recording (#525). The first is drawn twice, by CameraX's sharing node and then by our
 * host; the library notes the sharing, and draws the next one once, into an encoder of its own
 * from the preview's stream. The two files are compared, and each recording's start and end are
 * logged so that a sampler on the host can tell the CPU and GPU each cost.
 *
 * <p>Each recording runs for the {@code recordSeconds} instrumentation argument, 4 s by default.
 * A phone where CameraX shares no stream skips the comparison.</p>
 */
@RunWith(AndroidJUnit4.class)
public class SharedStreamRecordingDeviceTest {
    private static final String TAG = "SharedStreamRecording";

    /** How long the camera and each recording are given to start or finish. */
    private static final long TIMEOUT_SECONDS = 20;

    /** How long the camera is left to settle after opening, and between recordings. */
    private static final long SETTLE_MILLIS = 2_000;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** The recordings this test made, deleted after it. */
    private final List<File> mFiles = new ArrayList<>();

    @Before
    public void setUp() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeTheBackendCanRecord(CameraView.Backend.CAMERA_X);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA_X);
    }

    @After
    public void tearDown() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
        for (File file : mFiles) {
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Unable to delete " + file);
            }
        }
        mFiles.clear();
    }

    /**
     * A recording found sharing a stream is followed by one drawn into our encoder, with the
     * same size, codec, frame rate, orientation, sound and stabilization as CameraX's.
     */
    @Test
    public void aRecordingAfterASharedOneIsDrawnOnce() throws Exception {
        long seconds = Long.parseLong(InstrumentationRegistry.getArguments()
                .getString("recordSeconds", "4"));
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            AtomicReference<CameraView> held = new AtomicReference<>();
            scenario.onActivity(activity -> held.set(activity.getCameraView()));
            CameraView camera = held.get();
            Object module = field(CameraView.class, camera, "mCameraModule");
            reset(module);
            Recording listener = new Recording();
            DeviceState.onMain(() -> {
                DeviceState.turnTheFlashOff(camera);
                camera.setShutterSoundEnabled(false);
                camera.setOnVideoCapturedListener(listener);
                camera.setStabilizationEnabled(true);
                if (!camera.isOpen()) {
                    camera.open();
                }
            });
            assertTrue("never opened", waitFor(camera::isOpen));
            Assume.assumeTrue("this camera can't steady a recording",
                    DeviceState.onMain(camera::isStabilizationSupported));
            SystemClock.sleep(SETTLE_MILLIS);

            File first = record(camera, listener, seconds, "first");
            Boolean fromCamera = listener.fromCamera;
            String firstSteadied = listener.steadied;
            SystemClock.sleep(SETTLE_MILLIS);
            File second = record(camera, listener, seconds, "second");
            String secondSteadied = listener.steadied;

            Tracks a = Tracks.of(first);
            Tracks b = Tracks.of(second);
            Log.i(TAG, "PROOF first fromCamera=" + fromCamera + " steadied=" + firstSteadied
                    + " " + a);
            Log.i(TAG, "PROOF second steadied=" + secondSteadied + " " + b);
            Assume.assumeTrue("CameraX shares no stream for this recording here",
                    Boolean.FALSE.equals(fromCamera));
            assertTrue("the second wasn't drawn into our encoder: " + secondSteadied,
                    secondSteadied.startsWith("own"));
            assertTrue("the first wasn't CameraX's: " + firstSteadied,
                    firstSteadied.startsWith("recorder"));
            assertEquals("size", a.size, b.size);
            assertEquals("codec", a.videoMime, b.videoMime);
            assertEquals("orientation", a.rotation, b.rotation);
            assertEquals("sound channels", a.audioChannels, b.audioChannels);
            assertEquals("sound rate", a.audioRate, b.audioRate);
            assertTrue("frame rate " + a.fps() + " then " + b.fps(),
                    Math.abs(a.fps() - b.fps()) < 0.1 * a.fps());
            assertEquals("steadied the same way", firstSteadied.contains("preview:true"),
                    secondSteadied.contains("preview:true"));
        }
    }

    /** Records into a new file for a while, logging when, and returns the file reported. */
    @NonNull
    private File record(@NonNull CameraView camera, @NonNull Recording listener, long seconds,
            @NonNull String name) throws Exception {
        File file = File.createTempFile(name, ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        mFiles.add(file);
        listener.reset();
        DeviceState.onMain(() -> camera.startRecording(file));
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (file.length() == 0 && SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertTrue("never wrote the " + name + " recording", file.length() > 0);
        Object module = field(CameraView.class, camera, "mCameraModule");
        listener.steadied = DeviceState.onMain(() -> steadied(module));
        listener.fromCamera = DeviceState.onMain(() -> inputFromCamera(module));
        // Read by the host's sampler: the window this recording's CPU and GPU are averaged in.
        Log.i(TAG, "WINDOW " + name + " start bootMs=" + SystemClock.elapsedRealtime());
        SystemClock.sleep(TimeUnit.SECONDS.toMillis(seconds));
        Log.i(TAG, "WINDOW " + name + " end bootMs=" + SystemClock.elapsedRealtime());
        DeviceState.onMain(camera::stopRecording);
        assertTrue("never reported the " + name + " recording",
                listener.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        File saved = listener.saved.get();
        assertNotNull("the " + name + " recording failed", saved);
        return saved;
    }

    /** Forgets what an earlier test taught the module about shared streams. */
    private static void reset(@NonNull Object module) throws Exception {
        Method reset = module.getClass().getDeclaredMethod("resetSharedStreamsForTesting");
        reset.invoke(null);
    }

    /** Whether the recording host's frames came straight from the camera, or null. */
    private static Boolean inputFromCamera(@NonNull Object module) throws Exception {
        Object host = field(module.getClass(), module, "mRecordingHost");
        if (host == null) {
            return null;
        }
        Method method = host.getClass().getDeclaredMethod("isInputFromCamera");
        method.setAccessible(true);
        return (Boolean) method.invoke(host);
    }

    /**
     * Who records, and how the bind is steadied: {@code own} or {@code recorder}, then whether
     * the preview and the VideoCapture bound are stabilized.
     */
    @NonNull
    private static String steadied(@NonNull Object module) throws Exception {
        boolean preview = false;
        boolean video = false;
        for (Object useCase : (List<?>) field(module.getClass(), module, "mBoundUseCases")) {
            if (useCase instanceof Preview) {
                preview |= ((Preview) useCase).isPreviewStabilizationEnabled();
            } else if (useCase instanceof VideoCapture) {
                video |= ((VideoCapture<?>) useCase).isVideoStabilizationEnabled();
            }
        }
        return (field(module.getClass(), module, "mOwnRecording") != null ? "own" : "recorder")
                + "/preview:" + preview + "/video:" + video;
    }

    /** Reads a private field. */
    private static Object field(@NonNull Class<?> type, @NonNull Object owner,
            @NonNull String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    /** Waits for a condition, asked on the main thread. */
    private static boolean waitFor(@NonNull Callable<Boolean> condition) {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (SystemClock.uptimeMillis() < deadline) {
            if (DeviceState.onMain(condition)) {
                return true;
            }
            SystemClock.sleep(100);
        }
        return false;
    }

    /** Hears how each recording ended. */
    private static final class Recording implements CameraView.OnVideoCapturedListener {
        /** Counted down once the latest recording has reported, either way. */
        volatile CountDownLatch finished = new CountDownLatch(1);
        /** The file the latest recording reported, or null for a failure. */
        final AtomicReference<File> saved = new AtomicReference<>();
        /** How the latest recording was made: see {@link #steadied}. */
        volatile String steadied = "?";
        /** Whether our host drew the latest recording from the camera's own frames, or null. */
        volatile Boolean fromCamera;

        /** Forgets the last recording's report, for a new one. */
        void reset() {
            finished = new CountDownLatch(1);
            saved.set(null);
            steadied = "?";
            fromCamera = null;
        }

        @Override public void onVideoConfirmation() {}

        @Override public void onVideoCaptured(File file) {
            saved.set(file);
            finished.countDown();
        }

        @Override public void onFailure() {
            finished.countDown();
        }
    }

    /** What a file holds: its video's size, type, turn, frames and bytes, and its sound. */
    private static final class Tracks {
        /** WIDTHxHEIGHT. */
        String size = "?";
        /** The video's type. */
        String videoMime = "?";
        /** The turn the file asks players for, in degrees. */
        int rotation;
        /** How many frames the video holds. */
        int frames;
        /** The video's first and last frame times, in microseconds. */
        long firstUs = -1;
        long lastUs;
        /** How many bytes the video's samples hold. */
        long videoBytes;
        /** The sound's type, channels and rate, or 0 channels without sound. */
        String audioMime = "none";
        int audioChannels;
        int audioRate;

        /** Frames a second over the video's length. */
        double fps() {
            return lastUs > firstUs ? (frames - 1) * 1e6 / (lastUs - firstUs) : 0;
        }

        @NonNull
        static Tracks of(@NonNull File file) throws Exception {
            Tracks tracks = new Tracks();
            MediaExtractor extractor = new MediaExtractor();
            try {
                extractor.setDataSource(file.getAbsolutePath());
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    MediaFormat format = extractor.getTrackFormat(i);
                    String mime = format.getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("video/")) {
                        tracks.videoMime = mime;
                        tracks.size = format.getInteger(MediaFormat.KEY_WIDTH) + "x"
                                + format.getInteger(MediaFormat.KEY_HEIGHT);
                        if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                            tracks.rotation = format.getInteger(MediaFormat.KEY_ROTATION);
                        }
                        extractor.selectTrack(i);
                        while (extractor.getSampleTime() >= 0) {
                            long time = extractor.getSampleTime();
                            if (tracks.firstUs < 0) tracks.firstUs = time;
                            tracks.lastUs = Math.max(tracks.lastUs, time);
                            tracks.frames++;
                            tracks.videoBytes += Math.max(0, extractor.getSampleSize());
                            extractor.advance();
                        }
                        extractor.unselectTrack(i);
                    } else if (mime != null && mime.startsWith("audio/")) {
                        tracks.audioMime = mime;
                        tracks.audioChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        tracks.audioRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                }
            } finally {
                extractor.release();
            }
            return tracks;
        }

        @NonNull
        @Override
        public String toString() {
            long lengthUs = Math.max(1, lastUs - firstUs);
            return String.format(Locale.US, "size=%s video=%s rotation=%d fps=%.1f"
                            + " bitRate=%d audio=%s/%dch/%dHz", size, videoMime, rotation, fps(),
                    videoBytes * 8 * 1_000_000 / lengthUs, audioMime, audioChannels, audioRate);
        }
    }
}
