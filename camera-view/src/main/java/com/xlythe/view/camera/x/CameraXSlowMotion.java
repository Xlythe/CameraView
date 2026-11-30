package com.xlythe.view.camera.x;

import android.util.Log;
import android.util.Range;
import android.util.Size;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.DynamicRange;
import androidx.camera.core.Preview;
import androidx.camera.video.HighSpeedVideoSessionConfig;
import androidx.camera.video.Quality;
import androidx.camera.video.QualitySelector;
import androidx.camera.video.Recorder;
import androidx.camera.video.VideoCapabilities;
import androidx.camera.video.VideoCapture;

import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.SlowMotion;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.xlythe.view.camera.ICameraModule.DEBUG;
import static com.xlythe.view.camera.ICameraModule.TAG;

/**
 * What CameraX records slow motion at, asked of CameraX itself.
 *
 * <p>CameraX binds a slow-motion recording as a {@link HighSpeedVideoSessionConfig} and validates
 * it against its own idea of the camera, which is not always the set the camera publishes. So
 * the choices offered come from the same place the bind is checked against: the frame rate ranges
 * {@link CameraInfo#getSupportedFrameRateRanges} reports for a session at each quality
 * {@link Recorder#getHighSpeedVideoCapabilities} lists, or at each standard quality where it
 * lists none.</p>
 *
 * <p>Asked from API 23, where a constrained high-speed session exists, as Camera2 asks.</p>
 */
final class CameraXSlowMotion {
    /** Every standard quality, largest first, for a camera CameraX lists none for. */
    private static final List<Quality> STANDARD_QUALITIES =
            Arrays.asList(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD);

    private CameraXSlowMotion() {}

    /** One way of recording slow motion: a quality and the frame rate range to hold at it. */
    static final class Choice {
        /** The quality the recorder is built for, which is how CameraX is asked for a size. */
        @NonNull
        final Quality mQuality;
        /** The range the camera holds, ending at the frame rate recorded at. */
        @NonNull
        final Range<Integer> mFrameRateRange;

        Choice(@NonNull Quality quality, @NonNull Range<Integer> frameRateRange) {
            mQuality = quality;
            mFrameRateRange = frameRateRange;
        }
    }

    /**
     * The frame rate ranges CameraX records slow motion at on this camera, by quality, largest
     * quality first; empty for a camera that cannot.
     */
    @RequiresApi(23)
    @NonNull
    static Map<Quality, Set<Range<Integer>>> rangesByQuality(@NonNull CameraInfo cameraInfo) {
        Map<Quality, Set<Range<Integer>>> ranges = new LinkedHashMap<>();
        List<Quality> qualities;
        try {
            qualities = qualities(cameraInfo);
        } catch (IllegalArgumentException | IllegalStateException error) {
            Log.w(TAG, "CameraX could not say what this camera records slow motion at", error);
            return Collections.emptyMap();
        }
        for (Quality quality : qualities) {
            try {
                // The use cases are thrown away: the question can only be asked of a whole
                // session, and a session needs both.
                Set<Range<Integer>> forQuality = cameraInfo.getSupportedFrameRateRanges(
                        sessionConfig(videoCapture(quality), new Preview.Builder().build(), null));
                if (!forQuality.isEmpty()) {
                    ranges.put(quality, forQuality);
                }
            } catch (IllegalArgumentException | IllegalStateException refused) {
                // A quality CameraX will not build a session for is one it does not record.
                if (DEBUG) Log.d(TAG, "CameraX records no slow motion at " + quality, refused);
            }
        }
        return ranges;
    }

    /**
     * The qualities to ask about: those CameraX lists for high-speed recording, or, where it lists
     * none, every standard one. CameraX lists them from the device's high-speed encoder profiles,
     * and a phone can run a high-speed session without publishing those.
     */
    @RequiresApi(23)
    @NonNull
    private static List<Quality> qualities(@NonNull CameraInfo cameraInfo) {
        VideoCapabilities capabilities = Recorder.getHighSpeedVideoCapabilities(cameraInfo);
        List<Quality> listed = capabilities == null
                ? Collections.emptyList() : capabilities.getSupportedQualities(DynamicRange.SDR);
        return listed.isEmpty() ? STANDARD_QUALITIES : listed;
    }

    /** Every frame rate the ranges reach, slowest first. */
    @NonNull
    static List<Integer> frameRates(@NonNull Map<Quality, Set<Range<Integer>>> ranges) {
        List<Range<Integer>> all = new ArrayList<>();
        for (Set<Range<Integer>> forQuality : ranges.values()) {
            all.addAll(forQuality);
        }
        return SlowMotion.frameRates(all);
    }

    /**
     * How to record at a frame rate: the largest quality that reaches it within the requested
     * quality, as {@link SlowMotion#sizeFor} picks among their sizes, and the range that holds
     * it there. Null where no quality reaches it.
     */
    @RequiresApi(23)
    @Nullable
    static Choice choose(@NonNull CameraInfo cameraInfo,
            @NonNull Map<Quality, Set<Range<Integer>>> ranges, int frameRate,
            @NonNull CameraView.Quality requested) {
        VideoCapabilities capabilities = Recorder.getHighSpeedVideoCapabilities(cameraInfo);
        Map<Size, Quality> bySize = new LinkedHashMap<>();
        for (Map.Entry<Quality, Set<Range<Integer>>> entry : ranges.entrySet()) {
            if (SlowMotion.rangeFor(entry.getValue(), frameRate) == null) {
                continue;
            }
            Size size = capabilities == null ? null
                    : capabilities.getResolution(entry.getKey(), DynamicRange.SDR);
            bySize.put(size != null ? size : nominalSize(entry.getKey()), entry.getKey());
        }
        Size size = SlowMotion.sizeFor(bySize.keySet(), requested);
        if (size == null) {
            return null;
        }
        Quality quality = bySize.get(size);
        Range<Integer> range = SlowMotion.rangeFor(ranges.get(quality), frameRate);
        return range == null ? null : new Choice(quality, range);
    }

    /** The size a quality stands for, where CameraX has no resolution to say for it. */
    @NonNull
    private static Size nominalSize(@NonNull Quality quality) {
        if (quality == Quality.UHD) {
            return new Size(3840, 2160);
        }
        if (quality == Quality.FHD) {
            return new Size(1920, 1080);
        }
        if (quality == Quality.HD) {
            return new Size(1280, 720);
        }
        return new Size(720, 480);
    }

    /**
     * The recording use case for a slow-motion session, at one quality.
     *
     * <p>Bare otherwise: the session refuses a recording that names a mirror mode or a frame rate
     * of its own.</p>
     */
    @RequiresApi(23)
    @NonNull
    static VideoCapture<Recorder> videoCapture(@NonNull Quality quality) {
        Recorder recorder = new Recorder.Builder()
                .setQualitySelector(QualitySelector.from(quality))
                .build();
        return new VideoCapture.Builder<>(recorder).build();
    }

    /**
     * The session a slow-motion recording is bound with.
     *
     * <p>Slow motion on, which holds the file at thirty frames a second while the camera runs at
     * the rate the range ends at - the same arrangement Camera2 makes with MediaRecorder.</p>
     *
     * @param frameRateRange the range to hold, or null to leave it to CameraX, which is how its
     *     ranges are asked for
     */
    @RequiresApi(23)
    @NonNull
    static HighSpeedVideoSessionConfig sessionConfig(@NonNull VideoCapture<Recorder> videoCapture,
            @NonNull Preview preview, @Nullable Range<Integer> frameRateRange) {
        HighSpeedVideoSessionConfig.Builder builder =
                new HighSpeedVideoSessionConfig.Builder(videoCapture)
                        .setPreview(preview)
                        .setSlowMotionEnabled(true);
        if (frameRateRange != null) {
            builder.setFrameRateRange(frameRateRange);
        }
        return builder.build();
    }
}
