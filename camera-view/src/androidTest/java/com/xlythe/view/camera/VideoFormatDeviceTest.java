package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.test.CameraTestActivity;
import com.xlythe.view.camera.test.DeviceState;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A recording's frame rate, codec, bit rate and timecode on each backend, through the device's
 * own camera and encoder: the file is read back for each, its frames counted against their
 * times, its video bytes against its length, and its timecode track against the time it was
 * started.
 *
 * <p>The files are kept in the test app's external files, for ffprobe.</p>
 */
@RunWith(Parameterized.class)
public final class VideoFormatDeviceTest {
    private static final String TAG = "VideoFormatDevice";

    /** How long each recording runs. */
    private static final long RECORDING_MILLIS = 4_000;

    /** How long to wait for the camera or the recording. */
    private static final long TIMEOUT_MILLIS = 30_000;

    /** The bit rate asked for, which no camera's own rate for its size is near. */
    private static final int BIT_RATE = 1_500_000;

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

    private final CameraView.Backend backend;

    public VideoFormatDeviceTest(CameraView.Backend backend) {
        this.backend = backend;
    }

    @Before
    public void chooseTheBackend() {
        Context context = ApplicationProvider.getApplicationContext();
        Assume.assumeTrue("no camera on this device",
                context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY));
        DeviceState.assumeTheBackendCanRecord(backend);
        CameraView.setDefaultBackend(backend);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    /**
     * The slowest steady rate the camera lists, HEVC where the device encodes it, a low bit rate
     * and a timecode all reach the file.
     *
     * <p>The bit rate is checked against what the encoder was given, from the platform's media
     * metrics, since an encoder spends less than it is given on a still scene.</p>
     */
    @Test
    public void theVideoFormatReachesTheFile() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            open(scenario);
            AtomicReference<List<Integer>> rates = new AtomicReference<>();
            AtomicReference<Boolean> hevc = new AtomicReference<>(false);
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                rates.set(new ArrayList<>(camera.getSupportedVideoFrameRates()));
                hevc.set(camera.getSupportedVideoCodecs().contains(CameraView.VideoCodec.HEVC));
            });
            Log.i(TAG, backend + ": steady rates " + rates.get() + ", HEVC " + hevc.get());
            int rate = rates.get().isEmpty() ? CameraView.VIDEO_FRAME_RATE_AUTO
                    : rates.get().get(0);
            CameraView.VideoCodec codec = hevc.get()
                    ? CameraView.VideoCodec.HEVC : CameraView.VideoCodec.H264;
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setVideoFrameRate(rate);
                camera.setVideoCodec(codec);
                camera.setVideoBitRate(BIT_RATE);
                camera.setTimecodeEnabled(true);
            });
            String since = metricsTime();
            long startedMillisOfDay = VideoFormats.millisOfDay(System.currentTimeMillis());
            File recorded = record(scenario, file("format"));

            Track video = videoTrack(recorded);
            long[] timecode = Mp4Container.timecode(recorded);
            EncoderSettings encoder = encoderSettings(since);
            Log.i(TAG, String.format(Locale.US, "%s: asked %d fps %s %d bps; file %s, %.2f fps"
                            + " over %d frames in %.2f s, %.0f bps, timecode %s; encoder given %s",
                    backend, rate, codec, BIT_RATE, video.mime, video.frameRate(), video.frames,
                    video.seconds(), video.bitRate(), timecode == null ? "none"
                            : TimecodeTrack.format(timecode[1], (int) timecode[0]) + " at "
                            + timecode[0] + " fps", encoder));

            assertEquals(backend + "'s codec", VideoFormats.mimeType(codec), video.mime);
            if (encoder.bitRate != null) {
                assertEquals(backend + "'s bit rate", BIT_RATE, (long) encoder.bitRate);
            }
            if (rate != CameraView.VIDEO_FRAME_RATE_AUTO) {
                if (encoder.frameRate != null) {
                    assertEquals(backend + "'s recorder rate", rate, (long) encoder.frameRate);
                }
                assertTrue(backend + "'s frames came faster than " + rate + " fps",
                        video.frameRate() <= rate * 1.15);
            }
            assertNotNull(backend + " wrote no timecode", timecode);
            int timecodeRate = rate != CameraView.VIDEO_FRAME_RATE_AUTO ? rate
                    : (int) Math.round(video.frameRate());
            assertEquals(timecodeRate, timecode[0]);
            long expected = TimecodeTrack.framesSinceMidnight(startedMillisOfDay, timecodeRate);
            assertTrue("the timecode " + timecode[1] + " against " + expected,
                    Math.abs(timecode[1] - expected) <= 5L * timecodeRate);
        }
    }

    /**
     * With nothing asked for, a recording is made as before: the profile's codec, and no
     * timecode track.
     */
    @Test
    public void nothingAskedForRecordsAsBefore() throws Exception {
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            open(scenario);
            String since = metricsTime();
            File recorded = record(scenario, file("auto"));

            Track video = videoTrack(recorded);
            EncoderSettings encoder = encoderSettings(since);
            Log.i(TAG, String.format(Locale.US, "%s: nothing asked; file %s, %.2f fps over %d"
                            + " frames in %.2f s, %.0f bps; encoder given %s", backend,
                    video.mime, video.frameRate(), video.frames, video.seconds(),
                    video.bitRate(), encoder));
            assertNull(backend + " wrote a timecode no one asked for",
                    Mp4Container.timecode(recorded));
            assertTrue(backend + " recorded no frames", video.frames > 1);
        }
    }

    /** Where a recording is kept, in the test app's external files, for ffprobe. */
    @NonNull
    private File file(@NonNull String name) {
        return new File(InstrumentationRegistry.getInstrumentation().getTargetContext()
                .getExternalFilesDir(null), name + "-" + backend.name().toLowerCase(Locale.US)
                + ".mp4");
    }

    /** Opens the camera, with the flash and the shutter sound off. */
    private void open(@NonNull ActivityScenario<CameraTestActivity> scenario) throws Exception {
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            camera.setFlash(CameraView.Flash.OFF);
            camera.setShutterSoundEnabled(false);
            camera.setVideoConfirmationEnabled(false);
            if (!camera.isOpen()) {
                camera.open();
            }
        });
        assertTrue("the camera did not open on " + backend,
                waitFor(scenario, activity -> activity.getCameraView().isOpen()));
    }

    /** What the platform's media metrics say an encoder was given. Null where not logged. */
    private static final class EncoderSettings {
        /** The bit rate, in bits a second. */
        @Nullable Long bitRate;
        /** The frame rate, which only MediaRecorder logs. */
        @Nullable Long frameRate;

        @NonNull
        @Override
        public String toString() {
            return bitRate + " bps, " + frameRate + " fps";
        }
    }

    /** The time now, as media metrics write it, to find the items logged after it. */
    @NonNull
    private static String metricsTime() {
        return new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
    }

    /**
     * What the encoder of the recording made since a time was given, from the last MediaRecorder
     * item, or else the last video encoder item, in the platform's media metrics. They are
     * logged as each recorder or codec is released, which is just before the file is handed
     * over, so this waits a little for them.
     */
    @NonNull
    private static EncoderSettings encoderSettings(@NonNull String since) throws Exception {
        EncoderSettings settings = new EncoderSettings();
        long deadline = SystemClock.uptimeMillis() + 3_000;
        do {
            String recorder = null;
            String codec = null;
            for (String line : HdrDeviceEvidence.shell("dumpsys media.metrics").split("\n")) {
                Matcher time = METRICS_TIME.matcher(line);
                if (!time.find() || time.group(1).compareTo(since) < 0) {
                    continue;
                }
                if (line.contains("{recorder,")) {
                    recorder = line;
                } else if (line.contains("{codec,") && line.contains("mediacodec.encoder=1")
                        && line.contains("mediacodec.mime=video/")) {
                    codec = line;
                }
            }
            if (recorder != null) {
                settings.bitRate = number(recorder, "mediarecorder.video-bitrate");
                settings.frameRate = number(recorder, "mediarecorder.frame-rate");
                return settings;
            }
            if (codec != null) {
                Long original = number(codec, "mediacodec.original.bitrate");
                settings.bitRate = original != null ? original
                        : number(codec, "mediacodec.bitrate");
                return settings;
            }
            Thread.sleep(200);
        } while (SystemClock.uptimeMillis() < deadline);
        Log.w(TAG, "The media metrics logged no encoder for the recording");
        return settings;
    }

    /** When a media metrics item was logged, as it writes it. */
    private static final Pattern METRICS_TIME =
            Pattern.compile("\\((\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3})\\)");

    /** A whole number a media metrics item gives a key, or null. */
    @Nullable
    private static Long number(@NonNull String item, @NonNull String key) {
        Matcher matcher = Pattern.compile(Pattern.quote(key) + "=(-?\\d+)").matcher(item);
        return matcher.find() ? Long.parseLong(matcher.group(1)) : null;
    }

    /** What a file's video track holds. */
    private static final class Track {
        /** Its MIME type. */
        String mime;
        /** How many frames it has. */
        int frames;
        /** When its first and last frames show, in microseconds. */
        long firstUs;
        long lastUs;
        /** How many bytes its frames take. */
        long bytes;

        /** How long its frames show, the last for as long as the average. */
        double seconds() {
            return lastUs <= firstUs ? 0 : (lastUs - firstUs) / 1e6 * frames
                    / Math.max(1, frames - 1);
        }

        double frameRate() {
            return lastUs <= firstUs ? 0 : (frames - 1) * 1e6 / (lastUs - firstUs);
        }

        double bitRate() {
            double seconds = seconds();
            return seconds <= 0 ? 0 : bytes * 8 / seconds;
        }
    }

    /** Reads a file's video track: its type, frames, times and bytes. */
    @NonNull
    private static Track videoTrack(@NonNull File file) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getPath());
            Track track = new Track();
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    extractor.selectTrack(i);
                    track.mime = mime;
                    break;
                }
            }
            assertNotNull("no video track in " + file, track.mime);
            ByteBuffer buffer = ByteBuffer.allocate(8 << 20);
            track.firstUs = Long.MAX_VALUE;
            track.lastUs = Long.MIN_VALUE;
            int size;
            while ((size = extractor.readSampleData(buffer, 0)) >= 0) {
                long time = extractor.getSampleTime();
                track.firstUs = Math.min(track.firstUs, time);
                track.lastUs = Math.max(track.lastUs, time);
                track.bytes += size;
                track.frames++;
                extractor.advance();
            }
            return track;
        } finally {
            extractor.release();
        }
    }

    /** Records for a few seconds into a file, and returns it once it is written. */
    @NonNull
    private static File record(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull File file) throws Exception {
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<File> saved = new AtomicReference<>();
        scenario.onActivity(activity -> {
            CameraView camera = activity.getCameraView();
            camera.setOnVideoCapturedListener(new CameraView.OnVideoCapturedListener() {
                @Override public void onVideoConfirmation() {}

                @Override public void onVideoCaptured(File captured) {
                    saved.set(captured);
                    finished.countDown();
                }

                @Override public void onFailure() {
                    finished.countDown();
                }
            });
            camera.startRecording(file);
        });
        assertTrue("the recording did not start",
                waitFor(scenario, activity -> activity.getCameraView().isRecording()));
        SystemClock.sleep(RECORDING_MILLIS);
        scenario.onActivity(activity -> activity.getCameraView().stopRecording());
        assertTrue("the recording never finished",
                finished.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
        assertNotNull("the recording failed on " + file, saved.get());
        assertTrue("the recording is empty", saved.get().length() > 0);
        return saved.get();
    }

    private static boolean waitFor(@NonNull ActivityScenario<CameraTestActivity> scenario,
            @NonNull Predicate<CameraTestActivity> condition) throws InterruptedException {
        long deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS;
        while (SystemClock.uptimeMillis() < deadline) {
            AtomicReference<Boolean> met = new AtomicReference<>(false);
            scenario.onActivity(activity -> met.set(condition.test(activity)));
            if (met.get()) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }
}
