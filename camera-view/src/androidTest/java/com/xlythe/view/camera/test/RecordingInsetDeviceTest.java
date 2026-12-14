package com.xlythe.view.camera.test;

import static com.xlythe.view.camera.test.DeviceState.onMain;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.RectF;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.RecordingInsetAccess;
import com.xlythe.view.camera.gl.RecordingInset;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A recording inset through the real pipeline: the back camera records with the front camera's
 * preview drawn into its top right corner. It measures what reading the front preview costs the
 * main thread, checks that the inset is in the file and that the recording keeps its frame rate,
 * and puts the inset through a reopen, the app going to the background, and a turn of the screen.
 *
 * <p>Only numbers are logged: the recordings and the frames read from them are deleted.</p>
 */
@RunWith(Parameterized.class)
public final class RecordingInsetDeviceTest {
    private static final String TAG = "RecordingInsetDevice";

    /** Long enough for a camera to open, converge and deliver. */
    private static final long TIMEOUT_SECONDS = 30;

    /** How long the read cost is measured over, and each recording runs. */
    private static final long MEASURE_MILLIS = 5_000;

    /** Where the inset goes: the top right corner, a third of the frame across. */
    private static final RectF CORNER = new RectF(0.6f, 0.05f, 0.95f, 0.35f);

    /**
     * How much more the inset's corner must change than the rest of the frame when the inset is
     * drawn, between a frame recorded without it and one with it: the corner shows another
     * camera, the rest the same scene.
     */
    private static final double MIN_CORNER_CHANGE_RATIO = 2;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<CameraView.Backend> backends() {
        return Arrays.asList(CameraView.Backend.CAMERA2, CameraView.Backend.CAMERA_X,
                CameraView.Backend.LEGACY);
    }

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    /** The backend under test. */
    private final CameraView.Backend mBackend;

    /** The recordings this test made, deleted after it. */
    private final List<File> mFiles = new ArrayList<>();

    public RecordingInsetDeviceTest(@NonNull CameraView.Backend backend) {
        mBackend = backend;
    }

    @Before
    public void setUp() {
        DeviceState.assumeATestableCamera();
        DeviceState.assumeTheBackendCanRecord(mBackend);
        CameraView.setDefaultBackend(mBackend);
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
     * Measures the read, and checks that a recording with the inset holds it in its corner and
     * keeps the frame rate of one without.
     */
    @Test
    public void theInsetIsRecordedAndWhatItCosts() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            Pair pair = openBoth(scenario);
            try {
                Recorded without = record(pair.back);
                setInset(pair);
                RecordingInset inset = onMain(() -> RecordingInsetAccess.inset(pair.back));
                Cost cost = measure(inset);
                Log.i(TAG, mBackend + " reading the other preview: " + cost);
                assertTrue(mBackend + " read the other preview at " + cost.readsPerSecond()
                        + " a second", cost.readsPerSecond() >= 10);

                int uploadsBefore = inset.getUploads();
                Recorded with = record(pair.back);
                Log.i(TAG, mBackend + " uploads while recording: "
                        + (inset.getUploads() - uploadsBefore));
                Cost after = measure(inset);
                Log.i(TAG, mBackend + " reading the other preview after recording: " + after);
                Log.i(TAG, String.format(Locale.US, "%s recording fps without the inset %.1f,"
                        + " with it %.1f", mBackend, without.fps, with.fps));
                assertTrue(mBackend + " recorded at " + with.fps + " fps with the inset, "
                        + without.fps + " without", with.fps >= without.fps * 0.8);
                double[] change = cornerChange(without.middle, with.middle);
                Log.i(TAG, String.format(Locale.US, "%s mean change in the corner %.1f, elsewhere"
                        + " %.1f", mBackend, change[0], change[1]));
                assertTrue(mBackend + " changed the corner by " + change[0] + " and the rest by "
                                + change[1] + ": the inset is not in the file",
                        change[0] >= MIN_CORNER_CHANGE_RATIO * Math.max(1, change[1]));
            } finally {
                closeBoth(pair);
            }
        }
    }

    /**
     * The inset stays through the recording camera closing and opening again, and through the
     * app going to the background and coming back, and reads the other preview again each time.
     */
    @Test
    public void theInsetStaysThroughAReopenAndTheBackground() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            Pair pair = openBoth(scenario);
            try {
                setInset(pair);
                RecordingInset inset = onMain(() -> RecordingInsetAccess.inset(pair.back));
                awaitReads(inset, "once set");

                onMain(pair.back::close);
                int closedAt = inset.getReads();
                SystemClock.sleep(1_000);
                assertEquals(mBackend + " read the other preview while closed",
                        closedAt, inset.getReads());
                onMain(pair.back::open);
                awaitOpen(pair.back);
                awaitReads(inset, "after a reopen");

                // An app closes its cameras as it goes to the background; the activity's own
                // view is closed by the activity.
                onMain(pair.front::close);
                scenario.moveToState(Lifecycle.State.CREATED);
                scenario.moveToState(Lifecycle.State.RESUMED);
                onMain(pair.back::open);
                onMain(pair.front::open);
                awaitOpen(pair.back);
                awaitOpen(pair.front);
                assertEquals("the inset is kept through the background", inset,
                        onMain(() -> RecordingInsetAccess.inset(pair.back)));
                awaitReads(inset, "back from the background");
                record(pair.back);
            } finally {
                closeBoth(pair);
            }
        }
    }

    /** A turn of the screen during a recording with the inset leaves both reading and recording. */
    @Test
    public void theInsetStaysThroughATurn() throws Exception {
        try (ActivityScenario<TurnInPlaceCameraTestActivity> scenario =
                     ActivityScenario.launch(TurnInPlaceCameraTestActivity.class)) {
            Pair pair = openBoth(scenario);
            try {
                setInset(pair);
                RecordingInset inset = onMain(() -> RecordingInsetAccess.inset(pair.back));
                awaitReads(inset, "once set");
                File file = startRecording(pair);
                SystemClock.sleep(1_500);
                scenario.onActivity(activity -> activity.setRequestedOrientation(
                        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE));
                SystemClock.sleep(1_500);
                assertTrue(mBackend + " stopped recording as the screen turned",
                        onMain(pair.back::isRecording));
                awaitReads(inset, "after the turn");
                assertPlays(stop(pair, file));
                scenario.onActivity(activity -> activity.setRequestedOrientation(
                        ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED));
            } finally {
                closeBoth(pair);
            }
        }
    }

    /** The back camera in the activity's view, the front in a small view over its corner. */
    private static final class Pair {
        /** The view recording, on the back camera. */
        CameraView back;
        /** The view inset into it, on the front camera. */
        CameraView front;
        /** Counted down once the back view's latest recording has reported. */
        CountDownLatch finished = new CountDownLatch(1);
        /** The file the back view's latest recording reported, or null for a failure. */
        final AtomicReference<File> saved = new AtomicReference<>();
    }

    /**
     * Opens the back camera, then the front in a view beside it, and skips where the inset is
     * not supported, which the backend and device decide and the log says.
     */
    @NonNull
    private <A extends CameraTestActivity> Pair openBoth(@NonNull ActivityScenario<A> scenario) {
        Pair pair = new Pair();
        scenario.onActivity(activity -> {
            pair.back = activity.getCameraView();
            prepare(pair.back, pair);
            pair.back.setLensFacing(CameraView.LensFacing.BACK);
            if (!pair.back.isOpen()) {
                pair.back.open();
            }
        });
        awaitOpen(pair.back);
        Assume.assumeTrue("this device has no front camera",
                onMain(() -> pair.back.hasCamera(CameraView.LensFacing.FRONT)));
        scenario.onActivity(activity -> {
            CameraView front = new CameraView(activity);
            pair.front = front;
            int side = activity.getResources().getDisplayMetrics().widthPixels / 3;
            activity.addContentView(front, new FrameLayout.LayoutParams(
                    side, side * 4 / 3, Gravity.TOP | Gravity.END));
            front.setLensFacing(CameraView.LensFacing.FRONT);
            DeviceState.turnTheFlashOff(front);
            front.setShutterSoundEnabled(false);
            front.open();
        });
        awaitOpen(pair.front);
        boolean supported = onMain(() -> pair.back.isRecordingInsetSupported(pair.front));
        Log.i(TAG, mBackend + ": isRecordingInsetSupported(front) is " + supported);
        Assume.assumeTrue(mBackend + " can't record the front camera into the back one here",
                supported);
        return pair;
    }

    /** Turns off what a test must not do, and listens for the back view's recordings. */
    private static void prepare(@NonNull CameraView camera, @NonNull Pair pair) {
        // The flash would light the room for every recording.
        DeviceState.turnTheFlashOff(camera);
        // A recording's start and stop tones, where the law does not require them.
        camera.setShutterSoundEnabled(false);
        camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
            @Override public void onVideoConfirmation() {}

            @Override public void onVideoCaptured(File file) {
                pair.saved.set(file);
                pair.finished.countDown();
            }

            @Override public void onFailure() {
                pair.finished.countDown();
            }
        });
    }

    /** Sets the inset, which both cameras open side by side must allow. */
    private void setInset(@NonNull Pair pair) {
        assertTrue(mBackend + " streams both cameras but refuses the inset",
                onMain(() -> pair.back.isRecordingInsetSupported(pair.front)));
        onMain(() -> pair.back.setRecordingInset(pair.front, CORNER));
        // The old API reopens its camera for the inset where its frames were not drawn through
        // GL, and a recording asked for before the camera is back fails as not open (#696).
        assertTrue(mBackend + " never got its camera back after the inset was set",
                waitFor(() -> RecordingInsetAccess.isCameraReady(pair.back)));
    }

    /** Closes both cameras, even after a failure. */
    private static void closeBoth(@NonNull Pair pair) {
        onMain(() -> {
            if (pair.back != null) {
                pair.back.setRecordingInset(null, null);
                pair.back.close();
            }
            if (pair.front != null) {
                pair.front.close();
            }
        });
    }

    /** What reading the other preview cost over the measuring window. */
    private static final class Cost {
        /** How many reads there were. */
        int reads;
        /** How many of them were uploaded to be drawn. */
        int uploads;
        /** Their total time on the main thread, in nanoseconds. */
        long nanos;
        /** The longest one, in nanoseconds, since the inset was set. */
        long longestNanos;
        /** The window, in milliseconds. */
        long millis;

        double readsPerSecond() {
            return reads * 1000.0 / millis;
        }

        @NonNull
        @Override
        public String toString() {
            return String.format(Locale.US, "%.1f reads a second, %.2f ms each on average,"
                            + " longest %.2f ms, %.1f uploads a second, %.1f%% of the main thread",
                    readsPerSecond(), reads == 0 ? 0 : nanos / 1e6 / reads, longestNanos / 1e6,
                    uploads * 1000.0 / millis, nanos / 1e4 / millis);
        }
    }

    /** Measures the read over a window, once the inset has started reading. */
    @NonNull
    private Cost measure(@NonNull RecordingInset inset) {
        awaitReads(inset, "once set");
        Cost cost = new Cost();
        int reads = inset.getReads();
        int uploads = inset.getUploads();
        long nanos = inset.getReadNanos();
        long start = SystemClock.uptimeMillis();
        SystemClock.sleep(MEASURE_MILLIS);
        cost.millis = SystemClock.uptimeMillis() - start;
        cost.reads = inset.getReads() - reads;
        cost.uploads = inset.getUploads() - uploads;
        cost.nanos = inset.getReadNanos() - nanos;
        cost.longestNanos = inset.getLongestReadNanos();
        return cost;
    }

    /** A finished recording's frame rate and a frame from its middle. */
    private static final class Recorded {
        /** The recording. */
        File file;
        /** Frames a second over the whole file. */
        double fps;
        /** A frame from the middle, scaled down. */
        Bitmap middle;
    }

    /** Records on the back view for the measuring window. */
    @NonNull
    private Recorded record(@NonNull CameraView back) throws Exception {
        Pair pair = new Pair();
        pair.back = back;
        onMain(() -> prepare(back, pair));
        File file = startRecording(pair);
        SystemClock.sleep(MEASURE_MILLIS);
        Recorded recorded = new Recorded();
        recorded.file = stop(pair, file);
        assertPlays(recorded.file);
        MediaExtractor extractor = new MediaExtractor();
        int frames = 0;
        long last = 0;
        try {
            extractor.setDataSource(recorded.file.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    extractor.selectTrack(i);
                    while (extractor.getSampleTime() >= 0) {
                        frames++;
                        last = Math.max(last, extractor.getSampleTime());
                        extractor.advance();
                    }
                }
            }
        } finally {
            extractor.release();
        }
        recorded.fps = last == 0 ? 0 : (frames - 1) * 1e6 / last;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(recorded.file.getAbsolutePath());
            Bitmap frame = retriever.getFrameAtTime(last / 2,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            assertNotNull(mBackend + " recorded no frame to read back", frame);
            recorded.middle = Bitmap.createScaledBitmap(frame, 64, 64 * frame.getHeight()
                    / frame.getWidth(), true);
            frame.recycle();
        } finally {
            retriever.release();
        }
        return recorded;
    }

    /** Starts a recording on the back view into a new file, and waits for its first bytes. */
    @NonNull
    private File startRecording(@NonNull Pair pair) throws Exception {
        File file = File.createTempFile("inset", ".mp4",
                ApplicationProvider.getApplicationContext().getCacheDir());
        mFiles.add(file);
        pair.finished = new CountDownLatch(1);
        pair.saved.set(null);
        onMain(() -> pair.back.startRecording(file));
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (file.length() == 0 && SystemClock.uptimeMillis() < deadline) {
            assertTrue(mBackend + " stopped recording before writing anything",
                    onMain(pair.back::isRecording));
            Thread.sleep(50);
        }
        assertTrue(mBackend + " never wrote the recording", file.length() > 0);
        return file;
    }

    /** Stops the back view's recording and returns the file it reported. */
    @NonNull
    private File stop(@NonNull Pair pair, @NonNull File file) throws Exception {
        onMain(pair.back::stopRecording);
        assertTrue(mBackend + " never reported the recording",
                pair.finished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        File saved = pair.saved.get();
        assertNotNull(mBackend + " reported a failure for the recording into " + file, saved);
        return saved;
    }

    /** Checks that a recording has a video track with frames in it. */
    private void assertPlays(@NonNull File file) throws Exception {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            String frames = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT);
            assertTrue(mBackend + " recorded no frames",
                    frames != null && Integer.parseInt(frames) > 10);
        } finally {
            retriever.release();
        }
    }

    /**
     * The mean change of each pixel's channels between two frames, in the inset's corner and in
     * the rest of the frame.
     */
    @NonNull
    private static double[] cornerChange(@NonNull Bitmap before, @NonNull Bitmap after) {
        double corner = 0;
        double rest = 0;
        int cornerCount = 0;
        int restCount = 0;
        int width = Math.min(before.getWidth(), after.getWidth());
        int height = Math.min(before.getHeight(), after.getHeight());
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int a = before.getPixel(x, y);
                int b = after.getPixel(x, y);
                double change = (Math.abs(((a >> 16) & 0xff) - ((b >> 16) & 0xff))
                        + Math.abs(((a >> 8) & 0xff) - ((b >> 8) & 0xff))
                        + Math.abs((a & 0xff) - (b & 0xff))) / 3.0;
                float fx = (x + 0.5f) / width;
                float fy = (y + 0.5f) / height;
                // A margin round the corner, since the frames are small and scaled.
                if (fx > CORNER.left + 0.03f && fx < CORNER.right - 0.03f
                        && fy > CORNER.top + 0.03f && fy < CORNER.bottom - 0.03f) {
                    corner += change;
                    cornerCount++;
                } else if (!CORNER.contains(fx, fy)) {
                    rest += change;
                    restCount++;
                }
            }
        }
        return new double[] {corner / Math.max(1, cornerCount), rest / Math.max(1, restCount)};
    }

    /** Waits for the inset to read the other preview again. */
    private void awaitReads(@NonNull RecordingInset inset, @NonNull String when) {
        int reads = inset.getReads();
        assertTrue(mBackend + " never read the other preview " + when,
                waitFor(() -> inset.getReads() >= reads + 3));
    }

    /** Waits for the camera to open. */
    private void awaitOpen(@NonNull CameraView camera) {
        assertTrue(mBackend + " never opened: " + DeviceState.whyTheCameraMightNotOpen(),
                waitFor(camera::isOpen));
    }

    /** Waits, up to the timeout, for the condition to hold on the main thread. */
    private static boolean waitFor(@NonNull Callable<Boolean> condition) {
        long deadline = SystemClock.uptimeMillis() + TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS);
        while (SystemClock.uptimeMillis() < deadline) {
            if (onMain(condition)) {
                return true;
            }
            SystemClock.sleep(50);
        }
        return false;
    }
}
