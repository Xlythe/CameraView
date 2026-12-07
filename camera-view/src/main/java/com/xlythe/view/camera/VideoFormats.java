package com.xlythe.view.camera;

import android.media.CamcorderProfile;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaRecorder;
import android.os.Build;
import android.util.Log;
import android.util.Range;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeSet;

/**
 * What every backend shares in setting up a recording's video format: the fixed frame rates a
 * camera lists, the codecs this device has an encoder for, a bit rate held to an encoder's
 * range, and the timecode written into a finished file.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public final class VideoFormats {
    private static final String TAG = VideoFormats.class.getSimpleName();

    /** The MIME types of the codecs, by {@link CameraView.VideoCodec}'s order; AUTO has none. */
    private static final String[] MIME_TYPES = {null, "video/avc", "video/hevc", "video/av01"};

    /** The API level each codec can be asked of MediaRecorder from, by the same order. */
    private static final int[] RECORDER_SDK = {1, 1, 24, 33};

    /** The milliseconds in a day. */
    private static final long DAY_MILLIS = 24L * 60 * 60 * 1000;

    /** The box an MP4 or 3GP starts with, written as the recording starts. */
    private static final String BOX_FILE_TYPE = "ftyp";

    /** The box a finished MP4 or 3GP holds its movie header in, written as the recording stops. */
    private static final String BOX_MOVIE = "moov";

    private VideoFormats() {}

    /**
     * The frame rates a camera holds steady: those of its ranges whose lower and upper bounds
     * are the same, slowest first, each once.
     *
     * @param ranges each range as {lower, upper}, in frames a second
     */
    @NonNull
    public static List<Integer> fixedFrameRates(@NonNull Iterable<int[]> ranges) {
        TreeSet<Integer> rates = new TreeSet<>();
        for (int[] range : ranges) {
            if (range.length >= 2 && range[0] == range[1] && range[0] > 0) {
                rates.add(range[0]);
            }
        }
        return Collections.unmodifiableList(new ArrayList<>(rates));
    }

    /** The MIME type of a codec, or null for AUTO. */
    @Nullable
    public static String mimeType(@NonNull CameraView.VideoCodec codec) {
        return MIME_TYPES[codec.ordinal()];
    }

    /** The codec of a MIME type, or null for one that is none of them, or null. */
    @Nullable
    public static CameraView.VideoCodec codecOf(@Nullable String mimeType) {
        for (CameraView.VideoCodec codec : CameraView.VideoCodec.values()) {
            String mime = mimeType(codec);
            if (mime != null && mime.equalsIgnoreCase(mimeType)) {
                return codec;
            }
        }
        return null;
    }

    /**
     * MediaRecorder's encoder for a codec, or its default for AUTO and for a codec this release
     * can't ask it for.
     */
    public static int mediaRecorderEncoder(@NonNull CameraView.VideoCodec codec) {
        if (codec == CameraView.VideoCodec.H264) {
            return MediaRecorder.VideoEncoder.H264;
        } else if (codec == CameraView.VideoCodec.HEVC && Build.VERSION.SDK_INT >= 24) {
            return MediaRecorder.VideoEncoder.HEVC;
        } else if (codec == CameraView.VideoCodec.AV1 && Build.VERSION.SDK_INT >= 33) {
            return MediaRecorder.VideoEncoder.AV1;
        }
        return MediaRecorder.VideoEncoder.DEFAULT;
    }

    /**
     * The codecs a recording can be asked for on this device: always AUTO, and each one with an
     * encoder here that MediaRecorder can be asked for on this release.
     */
    @NonNull
    public static Set<CameraView.VideoCodec> recordableCodecs() {
        Set<CameraView.VideoCodec> codecs = EnumSet.of(CameraView.VideoCodec.AUTO);
        for (CameraView.VideoCodec codec : CameraView.VideoCodec.values()) {
            String mime = mimeType(codec);
            if (mime != null && Build.VERSION.SDK_INT >= RECORDER_SDK[codec.ordinal()]
                    && Build.VERSION.SDK_INT >= 21 && encoderFor(mime) != null) {
                codecs.add(codec);
            }
        }
        return Collections.unmodifiableSet(codecs);
    }

    /**
     * A bit rate held to the range this device's encoder for a codec takes, or as it is where
     * the range isn't known. 0 stays 0, which asks for the encoder's own.
     */
    public static int clampBitRate(@NonNull CameraView.VideoCodec codec, int bitsPerSecond) {
        String mime = mimeType(codec == CameraView.VideoCodec.AUTO
                ? CameraView.VideoCodec.H264 : codec);
        if (bitsPerSecond <= 0 || mime == null || Build.VERSION.SDK_INT < 21) {
            return bitsPerSecond;
        }
        Range<Integer> range = bitRateRange(mime);
        return range == null ? bitsPerSecond : range.clamp(bitsPerSecond);
    }

    /** The bit rates the first encoder for a MIME type takes, or null for none. */
    @RequiresApi(21)
    @Nullable
    private static Range<Integer> bitRateRange(@NonNull String mime) {
        MediaCodecInfo encoder = encoderFor(mime);
        if (encoder == null) {
            return null;
        }
        try {
            MediaCodecInfo.VideoCapabilities video =
                    encoder.getCapabilitiesForType(mime).getVideoCapabilities();
            return video == null ? null : video.getBitrateRange();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The first encoder on this device for a MIME type, or null for none. */
    @RequiresApi(21)
    @Nullable
    private static MediaCodecInfo encoderFor(@NonNull String mime) {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .getCodecInfos()) {
            if (!info.isEncoder()) {
                continue;
            }
            for (String type : info.getSupportedTypes()) {
                if (type.equalsIgnoreCase(mime)) {
                    return info;
                }
            }
        }
        return null;
    }

    /**
     * Sets a recorder up the way {@link MediaRecorder#setProfile} would, but with an encoder
     * and a frame rate of its own: setProfile names the profile's, and allows no other encoder
     * after it.
     *
     * @param encoder the {@link MediaRecorder.VideoEncoder} to encode with
     * @param frameRate the frames a second to record at, or 0 for the profile's
     */
    public static void setProfile(@NonNull MediaRecorder recorder,
            @NonNull CamcorderProfile profile, int encoder, int frameRate) {
        setProfile(recorder, profile, encoder, frameRate, true);
    }

    /**
     * {@link #setProfile(MediaRecorder, CamcorderProfile, int, int)}, with the profile's sound
     * when {@code sound}, or the picture alone, for a recording whose sound is recorded apart.
     */
    public static void setProfile(@NonNull MediaRecorder recorder,
            @NonNull CamcorderProfile profile, int encoder, int frameRate, boolean sound) {
        recorder.setOutputFormat(profile.fileFormat);
        recorder.setVideoFrameRate(frameRate > 0 ? frameRate : profile.videoFrameRate);
        recorder.setVideoSize(profile.videoFrameWidth, profile.videoFrameHeight);
        recorder.setVideoEncodingBitRate(profile.videoBitRate);
        recorder.setVideoEncoder(encoder);
        if (!sound) {
            return;
        }
        recorder.setAudioEncodingBitRate(profile.audioBitRate);
        recorder.setAudioChannels(profile.audioChannels);
        recorder.setAudioSamplingRate(profile.audioSampleRate);
        recorder.setAudioEncoder(profile.audioCodec);
    }

    /** The time of day of a moment, in milliseconds since local midnight. */
    static long millisOfDay(long wallMillis) {
        long local = wallMillis + TimeZone.getDefault().getOffset(wallMillis);
        return ((local % DAY_MILLIS) + DAY_MILLIS) % DAY_MILLIS;
    }

    /**
     * Writes a timecode into a finished recording, counting from the time of day its recorder
     * started, at the frame rate asked for or, for the camera's own, at the file's, rounded to a
     * whole frame. A file it can't be written into is left as it is.
     *
     * @param framesPerSecond the frame rate asked for, or 0 for the camera's own
     */
    @WorkerThread
    static void writeTimecodeQuietly(@NonNull File file, int framesPerSecond,
            long startedMillisOfDay) {
        try {
            int rate = framesPerSecond > 0 ? framesPerSecond : fileFrameRate(file);
            if (rate <= 0 || !Mp4Container.addTimecode(file, rate,
                    TimecodeTrack.framesSinceMidnight(startedMillisOfDay, rate))) {
                Log.w(TAG, "No timecode could be written into " + file);
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Unable to write a timecode into " + file, e);
        }
    }

    /**
     * Whether a recording's file was started and never finished: it opens as an MP4 or 3GP, with
     * the ftyp box every recorder here writes as it starts, and has no moov box, the movie header
     * written as it stops. No player can open such a file, whatever the recorder said. A file
     * that doesn't open as one isn't judged. Reads only the top-level box headers, a few bytes
     * each, so the thread the recording ends on can ask.
     */
    @AnyThread
    static boolean isUnfinished(@NonNull File file) {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            byte[] header = new byte[16];
            long at = 0;
            while (at + 8 <= length) {
                raf.seek(at);
                raf.readFully(header, 0, (int) Math.min(header.length, length - at));
                String type = Bytes.fourCc(header, 4);
                if (at == 0 && !BOX_FILE_TYPE.equals(type)) {
                    return false;
                }
                long size = Bytes.u32(header, 0);
                if (size == 1) {
                    if (at + 16 > length) {
                        return true;
                    }
                    size = Bytes.u64(header, 8);
                } else if (size == 0) {
                    size = length - at;
                }
                // A media box whose size was never written runs past the end of the file.
                if (size < 8 || size > length - at) {
                    return true;
                }
                if (BOX_MOVIE.equals(type)) {
                    return false;
                }
                at += size;
            }
            return at > 0;
        } catch (IOException e) {
            Log.w(TAG, "Unable to read " + file, e);
            return false;
        }
    }

    /** A movie's frame rate, rounded to a whole one, from its frames' times, or 0. */
    @WorkerThread
    @VisibleForTesting
    static int fileFrameRate(@NonNull File file) throws IOException {
        long[] times = Mp4Container.videoFrameTimesUs(file);
        if (times == null || times.length < 2 || times[times.length - 1] <= times[0]) {
            return 0;
        }
        double perSecond = (times.length - 1) * 1e6 / (times[times.length - 1] - times[0]);
        return (int) Math.round(perSecond);
    }
}
