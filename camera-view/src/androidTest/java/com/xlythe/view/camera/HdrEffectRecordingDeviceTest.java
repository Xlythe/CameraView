package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.DynamicRangeProfiles;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import com.xlythe.view.camera.gl.ColorFilter;
import com.xlythe.view.camera.gl.ColorMatrix;
import com.xlythe.view.camera.test.CameraTestActivity;
import com.xlythe.view.camera.test.DeviceState;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * A recording through the library's colour filter with HDR asked for, on Camera2: the camera
 * streams HLG into the effect while it records, and the effect draws it into an HLG recorder,
 * which writes HEVC Main 10 tagged BT.2020 HLG, as the camera's own HDR recording is, with its
 * audio in time and MediaRecorder's limits kept.
 *
 * <p>The files are read back with MediaExtractor: their tags, and when each track starts and
 * ends, against an SDR recording MediaRecorder made through the same filter. A duration limit
 * and a size limit each end a recording on its own. A back camera's recordings are kept under
 * the test's external files for ffprobe; any other lens's are measured and deleted, since a
 * front camera sees the room. Skipped below Android 14, without a Main 10 encoder, and where no
 * lens lists HLG10 beside an 8-bit stream, which between them cover every emulator.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class HdrEffectRecordingDeviceTest {
    private static final String TAG = "HdrEffectRecording";
    /** How long a bind, a rebind or a recording's end is given. */
    private static final long TIMEOUT_MILLIS = 15_000;
    /** How long each recording runs. */
    private static final long RECORDING_MILLIS = 3_000;
    /** The duration limit a recording is given, in milliseconds. */
    private static final int DURATION_LIMIT_MILLIS = 2_000;
    /** The size limit a recording is given, in bytes. */
    private static final int SIZE_LIMIT_BYTES = 1_000_000;
    /**
     * How far apart the audio and the video may start or end, in microseconds. A frame at 30
     * frames a second is 33ms; an AAC frame at 48kHz is 21ms.
     */
    private static final long TRACK_SLACK_US = 100_000;

    @Rule
    public final GrantPermissionRule permissions = GrantPermissionRule.grant(
            Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);

    /** Skips, rather than fails, a test that the emulator's camera HAL stalled under. */
    @Rule
    public final TestRule cameraHal = DeviceState.skipWhenTheEmulatorCameraHalStalls();

    @Before
    public void useCamera2() {
        Assume.assumeTrue("an HDR recording through an effect is Android 14 and up",
                Build.VERSION.SDK_INT >= 34);
        CameraView.setDefaultBackend(CameraView.Backend.CAMERA2);
    }

    @After
    public void restoreTheDefault() {
        CameraView.setDefaultBackend(CameraView.Backend.AUTO);
    }

    @Test
    public void aFilteredRecordingIsHevcMain10InHlg() throws Exception {
        boolean ran = false;
        AssertionError failed = null;
        for (CameraView.LensFacing lens : CameraView.LensFacing.values()) {
            if (!streamsHlgBesideSdr(lens)) {
                Log.i(TAG, lens + " streams no HLG10 beside an 8-bit stream");
                continue;
            }
            ran = true;
            try {
                recordsHlg(lens);
            } catch (AssertionError error) {
                // The other lens is still measured, so a run says what each of them does.
                Log.e(TAG, lens + " failed", error);
                if (failed == null) {
                    failed = error;
                }
            }
        }
        Assume.assumeTrue("no camera streams HLG10 beside an 8-bit stream", ran);
        if (failed != null) {
            throw failed;
        }
    }

    private void recordsHlg(@NonNull CameraView.LensFacing lens) throws Exception {
        String name = lens.name().toLowerCase(Locale.US);
        boolean keep = lens == CameraView.LensFacing.BACK;
        File directory = keep
                ? InstrumentationRegistry.getInstrumentation().getTargetContext()
                        .getExternalFilesDir(null)
                : InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir();
        File sdrFile = new File(directory, "filtered-sdr-" + name + ".mp4");
        File hdrFile = new File(directory, "filtered-hdr-" + name + ".mp4");
        File durationFile = new File(directory, "filtered-hdr-duration-limit-" + name + ".mp4");
        File sizeFile = new File(directory, "filtered-hdr-size-limit-" + name + ".mp4");
        try (ActivityScenario<CameraTestActivity> scenario =
                     ActivityScenario.launch(CameraTestActivity.class)) {
            scenario.onActivity(activity -> {
                CameraView camera = activity.getCameraView();
                camera.setLensFacing(lens);
                camera.setFlash(CameraView.Flash.OFF);
                camera.setShutterSoundEnabled(false);
                camera.setVideoConfirmationEnabled(false);
                camera.setFrameRenderer(new ColorFilter(ColorMatrix.identity()));
                camera.open();
            });
            assertTrue("the camera did not open",
                    waitFor(scenario, activity -> activity.getCameraView().isOpen()));
            try {
                AtomicReference<Boolean> supported = new AtomicReference<>(false);
                scenario.onActivity(activity -> supported.set(activity.getCameraView()
                        .isDynamicRangeSupported(CameraView.DynamicRange.HDR)));
                Assume.assumeTrue("no HDR recording through an effect here", supported.get());

                File sdr = record(scenario, sdrFile);
                MediaFormat sdrFormat = videoFormat(sdr);
                Log.i(TAG, name + " sdr recording: " + describe(sdrFormat));

                scenario.onActivity(activity -> activity.getCameraView()
                        .setDynamicRange(CameraView.DynamicRange.HDR));
                SystemClock.sleep(2_000);
                File hdr = record(scenario, hdrFile);
                MediaFormat hdrFormat = videoFormat(hdr);
                Log.i(TAG, name + " hdr recording: " + describe(hdrFormat));
                HdrDeviceEvidence.cameraStreams(TAG, name + " after recording");

                assertEquals("an HDR recording through a filter is HEVC",
                        MediaFormat.MIMETYPE_VIDEO_HEVC, hdrFormat.getString(MediaFormat.KEY_MIME));
                assertEquals("in BT.2020", Integer.valueOf(MediaFormat.COLOR_STANDARD_BT2020),
                        integer(hdrFormat, MediaFormat.KEY_COLOR_STANDARD));
                assertEquals("with the HLG transfer",
                        Integer.valueOf(MediaFormat.COLOR_TRANSFER_HLG),
                        integer(hdrFormat, MediaFormat.KEY_COLOR_TRANSFER));
                Integer profile = integer(hdrFormat, MediaFormat.KEY_PROFILE);
                if (profile != null) {
                    assertEquals("Main 10", MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                            (int) profile);
                }
                Integer sdrTransfer = integer(sdrFormat, MediaFormat.KEY_COLOR_TRANSFER);
                assertTrue("the SDR recording says HLG",
                        sdrTransfer == null || sdrTransfer != MediaFormat.COLOR_TRANSFER_HLG);

                Timing sdrTiming = timing(sdr);
                Timing hdrTiming = timing(hdr);
                Log.i(TAG, name + " sdr (MediaRecorder) tracks: " + sdrTiming);
                Log.i(TAG, name + " hdr (HlgRecorder) tracks: " + hdrTiming);
                assertTrue(name + ": the audio and the video start apart: " + hdrTiming,
                        Math.abs(hdrTiming.audioStartUs - hdrTiming.videoStartUs)
                                <= TRACK_SLACK_US);
                assertTrue(name + ": the audio and the video end apart: " + hdrTiming,
                        Math.abs(hdrTiming.audioEndUs - hdrTiming.videoEndUs) <= TRACK_SLACK_US);

                // The limits, each ending a recording on its own.
                scenario.onActivity(activity -> activity.getCameraView()
                        .setMaxVideoDuration(DURATION_LIMIT_MILLIS));
                File limited = recordUntilItStops(scenario, durationFile);
                Timing limitedTiming = timing(limited);
                Log.i(TAG, name + " duration-limited tracks: " + limitedTiming);
                long limitedUs = limitedTiming.videoEndUs - limitedTiming.videoStartUs;
                assertTrue(name + ": a recording limited to 2s ran " + limitedUs + "us",
                        limitedUs >= (DURATION_LIMIT_MILLIS - 300) * 1_000L
                                && limitedUs <= (DURATION_LIMIT_MILLIS + 500) * 1_000L);
                scenario.onActivity(activity -> {
                    activity.getCameraView().setMaxVideoDuration(
                            CameraView.INDEFINITE_VIDEO_DURATION);
                    activity.getCameraView().setMaxVideoSize(SIZE_LIMIT_BYTES);
                });
                File small = recordUntilItStops(scenario, sizeFile);
                Log.i(TAG, name + " size-limited recording is " + small.length() + " bytes");
                assertTrue(name + ": a recording limited to 1MB is " + small.length(),
                        small.length() <= SIZE_LIMIT_BYTES);
                scenario.onActivity(activity -> activity.getCameraView()
                        .setMaxVideoSize(CameraView.INDEFINITE_VIDEO_SIZE));

                // How the platform shows each, tone-mapped to SDR, for the numbers only.
                Log.i(TAG, String.format(Locale.US, "%s frame brightness: sdr %.1f, filtered hdr"
                        + " %.1f", name, brightness(sdr), brightness(hdr)));
            } finally {
                scenario.onActivity(activity -> {
                    activity.getCameraView().setFrameRenderer(null);
                    activity.getCameraView().close();
                });
                if (!keep) {
                    delete(sdrFile);
                    delete(hdrFile);
                    delete(durationFile);
                    delete(sizeFile);
                }
            }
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
        assertNotNull("the recording failed", saved.get());
        assertTrue("the recording is empty", saved.get().length() > 0);
        return saved.get();
    }

    /**
     * Records until the recording ends on its own, which a limit makes it do, and returns the
     * file once it is written.
     */
    @NonNull
    private static File recordUntilItStops(
            @NonNull ActivityScenario<CameraTestActivity> scenario, @NonNull File file)
            throws Exception {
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
        assertTrue("the recording never ended on its own",
                finished.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
        assertNotNull("the limited recording failed", saved.get());
        return saved.get();
    }

    /** When a file's video and audio tracks start and end, in microseconds. */
    private static final class Timing {
        /** The first video sample's time. */
        final long videoStartUs;
        /** The last video sample's time. */
        final long videoEndUs;
        /** The first audio sample's time, or -1 with no audio track. */
        final long audioStartUs;
        /** The last audio sample's time, or -1. */
        final long audioEndUs;

        Timing(long videoStartUs, long videoEndUs, long audioStartUs, long audioEndUs) {
            this.videoStartUs = videoStartUs;
            this.videoEndUs = videoEndUs;
            this.audioStartUs = audioStartUs;
            this.audioEndUs = audioEndUs;
        }

        @NonNull
        @Override
        public String toString() {
            return String.format(Locale.US, "video %d to %d, audio %d to %d", videoStartUs,
                    videoEndUs, audioStartUs, audioEndUs);
        }
    }

    /** Reads every sample's time in each track of a file. */
    @NonNull
    private static Timing timing(@NonNull File file) throws IOException {
        long[] video = {-1, -1};
        long[] audio = {-1, -1};
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                long[] times = mime != null && mime.startsWith("video/") ? video
                        : mime != null && mime.startsWith("audio/") ? audio : null;
                if (times == null) {
                    continue;
                }
                extractor.selectTrack(i);
                extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                while (extractor.getSampleTime() >= 0) {
                    long time = extractor.getSampleTime();
                    if (times[0] < 0 || time < times[0]) {
                        times[0] = time;
                    }
                    times[1] = Math.max(times[1], time);
                    extractor.advance();
                }
                extractor.unselectTrack(i);
            }
        } finally {
            extractor.release();
        }
        assertTrue(file + " has no video", video[0] >= 0);
        assertTrue(file + " has no audio", audio[0] >= 0);
        return new Timing(video[0], video[1], audio[0], audio[1]);
    }

    /** The format of a file's video track. */
    @NonNull
    private static MediaFormat videoFormat(@NonNull File file) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    return format;
                }
            }
        } finally {
            extractor.release();
        }
        throw new AssertionError(file + " has no video track");
    }

    @Nullable
    private static Integer integer(@NonNull MediaFormat format, @NonNull String key) {
        return format.containsKey(key) ? format.getInteger(key) : null;
    }

    @NonNull
    private static String describe(@NonNull MediaFormat format) {
        return format.getString(MediaFormat.KEY_MIME) + " profile "
                + integer(format, MediaFormat.KEY_PROFILE) + " standard "
                + integer(format, MediaFormat.KEY_COLOR_STANDARD) + " transfer "
                + integer(format, MediaFormat.KEY_COLOR_TRANSFER) + " range "
                + integer(format, MediaFormat.KEY_COLOR_RANGE);
    }

    /** The mean of a frame a second in, as the platform shows it in SDR, out of 255. */
    private static float brightness(@NonNull File file) throws IOException {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            Bitmap frame = retriever.getFrameAtTime(1_000_000);
            if (frame == null) {
                return -1;
            }
            float sum = 0;
            int count = 0;
            for (int y = 0; y < frame.getHeight(); y += 16) {
                for (int x = 0; x < frame.getWidth(); x += 16) {
                    int pixel = frame.getPixel(x, y);
                    sum += (Color.red(pixel) + Color.green(pixel) + Color.blue(pixel)) / 3f;
                    count++;
                }
            }
            frame.recycle();
            return sum / Math.max(1, count);
        } finally {
            retriever.release();
        }
    }

    private static void delete(@NonNull File file) {
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Unable to delete " + file);
        }
    }

    /** Whether the first camera facing this way lists HLG10 beside an 8-bit stream. */
    private static boolean streamsHlgBesideSdr(@NonNull CameraView.LensFacing lens) {
        if (Build.VERSION.SDK_INT < 33) {
            return false;
        }
        int facing = lens == CameraView.LensFacing.FRONT
                ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        CameraManager manager = (CameraManager) InstrumentationRegistry.getInstrumentation()
                .getTargetContext().getSystemService(Context.CAMERA_SERVICE);
        try {
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
                Integer lensFacing = characteristics.get(CameraCharacteristics.LENS_FACING);
                if (lensFacing != null && lensFacing == facing) {
                    return streamsHlgBesideSdr(characteristics);
                }
            }
        } catch (CameraAccessException error) {
            Log.w(TAG, "Unable to read the cameras", error);
        }
        return false;
    }

    @RequiresApi(33)
    private static boolean streamsHlgBesideSdr(@NonNull CameraCharacteristics characteristics) {
        DynamicRangeProfiles profiles = characteristics.get(
                CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES);
        if (profiles == null
                || !profiles.getSupportedProfiles().contains(DynamicRangeProfiles.HLG10)) {
            return false;
        }
        Set<Long> beside =
                profiles.getProfileCaptureRequestConstraints(DynamicRangeProfiles.HLG10);
        return beside.isEmpty() || beside.contains(DynamicRangeProfiles.STANDARD);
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
