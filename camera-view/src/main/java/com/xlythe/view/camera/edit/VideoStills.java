package com.xlythe.view.camera.edit;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.MediaTags;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * Takes the frame of a video on screen at a moment and writes it as a picture, with the video's
 * metadata, for {@link PictureEditor} to edit.
 *
 * <p>The frame is the one a player shows at that moment: the last frame whose presentation time
 * is at or before it. The platform's {@link MediaMetadataRetriever#OPTION_CLOSEST} decodes the
 * frame nearest a time, which can be the next one, so the frame's own time is found first, from
 * the video's samples, and asked for exactly. The retriever turns the frame upright as the video
 * says to.</p>
 */
final class VideoStills {
    /** The tag this logs under. */
    private static final String TAG = "VideoStills";

    /**
     * How many samples past the next sync sample are read for frames shown before it, which an
     * open group of pictures puts after it in decoding order.
     */
    @VisibleForTesting
    static final int LEADING_SAMPLES = 8;

    private VideoStills() {}

    /**
     * Writes the frame of a video on screen at a moment as a lossless picture in a directory,
     * carrying the video's metadata with the moment as its capture time, and upright.
     *
     * @param timeMillis the moment, in milliseconds from the video's first frame
     * @return the picture, which the caller deletes
     * @throws IOException if the video cannot be read or has no frame there
     */
    @WorkerThread
    @NonNull
    static File write(@NonNull Context context, @NonNull Uri video, long timeMillis,
            @Nullable File directory) throws IOException {
        long frameUs = Build.VERSION.SDK_INT >= 16
                ? Extractor.frameShownAt(context, video, timeMillis * 1000) : timeMillis * 1000;
        Bitmap frame = retrieve(context, video, frameUs);
        File still = File.createTempFile("frame", ".png", directory);
        try {
            try (OutputStream out = new FileOutputStream(still)) {
                if (!frame.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw new IOException("Unable to write the frame of " + video);
                }
            } finally {
                frame.recycle();
            }
            describe(context, video, timeMillis, still);
            return still;
        } catch (IOException | RuntimeException e) {
            if (!still.delete()) {
                Log.w(TAG, "Unable to delete " + still);
            }
            throw e;
        }
    }

    /** Decodes the frame that starts at a presentation time, upright. */
    @WorkerThread
    @NonNull
    private static Bitmap retrieve(@NonNull Context context, @NonNull Uri video, long frameUs)
            throws IOException {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, video);
            Bitmap frame = retriever.getFrameAtTime(frameUs,
                    MediaMetadataRetriever.OPTION_CLOSEST);
            if (frame == null) {
                throw new IOException(video + " has no frame at " + frameUs + " us");
            }
            return frame;
        } catch (RuntimeException e) {
            throw new IOException("Unable to read a frame of " + video, e);
        } finally {
            release(retriever);
        }
    }

    private static void release(@NonNull MediaMetadataRetriever retriever) {
        try {
            retriever.release();
        } catch (IOException | RuntimeException e) {
            // Declared to throw from Android 10, though nothing it releases can fail to close.
            Log.w(TAG, "Unable to release a retriever", e);
        }
    }

    /**
     * Copies the video's metadata to the still: where, the device and the rest, with the
     * moment of the frame as when it was captured, and no turn, since the retriever turned the
     * frame already. A video that cannot be read leaves a still without metadata.
     */
    @WorkerThread
    private static void describe(@NonNull Context context, @NonNull Uri video, long timeMillis,
            @NonNull File still) throws IOException {
        MediaTags source;
        try {
            source = MediaTags.open(context, video);
        } catch (IOException e) {
            Log.w(TAG, "Unable to read the metadata of " + video, e);
            return;
        }
        MediaTags tags = MediaTags.open(still);
        source.copyTo(tags);
        long captured = source.getCaptureTime();
        if (captured != -1) {
            tags.setCaptureTime(captured + timeMillis);
        }
        tags.setOrientation(0, source.isMirrored());
        tags.save();
    }

    /**
     * The presentation time of the frame on screen at a moment: the latest at or before it, or
     * the earliest if the moment comes before every one.
     *
     * @param timesUs the frames' presentation times, in any order, such as decoding order
     * @param count how many of them to read
     * @return the time, or {@code timeUs} itself if there are none
     */
    @VisibleForTesting
    static long frameShownAt(@NonNull long[] timesUs, int count, long timeUs) {
        long shown = Long.MIN_VALUE;
        long earliest = Long.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            long time = timesUs[i];
            if (time <= timeUs && time > shown) {
                shown = time;
            }
            earliest = Math.min(earliest, time);
        }
        if (shown != Long.MIN_VALUE) {
            return shown;
        }
        return count == 0 ? timeUs : earliest;
    }

    /** A video track's samples, in decoding order. */
    interface Samples {
        /** Moves to the sync sample at or before a presentation time. */
        void seekTo(long timeUs);

        /** The current sample's presentation time, or -1 past the last. */
        long timeUs();

        /** Whether the current sample decodes on its own. */
        boolean isSync();

        /** Moves to the next sample, returning false past the last. */
        boolean advance();
    }

    /**
     * The presentation time of the frame on screen at a moment, counted from the first frame:
     * every frame from the sync sample before the moment to the next, and any shown before that
     * next one though decoded after it, is read for the latest at or before the moment.
     */
    @VisibleForTesting
    static long frameShownAt(@NonNull Samples samples, long timeUs) {
        samples.seekTo(0);
        long firstUs = samples.timeUs();
        if (firstUs < 0) {
            return timeUs;
        }
        // The first frame shown can be decoded after the first sample, as a B frame is.
        long[] times = new long[1024];
        int count = read(samples, times, Long.MAX_VALUE);
        firstUs = frameShownAt(times, count, Long.MIN_VALUE);
        long targetUs = firstUs + timeUs;
        samples.seekTo(targetUs);
        count = read(samples, times, targetUs);
        return frameShownAt(times, count, targetUs);
    }

    /**
     * Reads the samples' times from the current one through the next sync sample after a time,
     * plus the frames that can follow that one while showing before it.
     */
    private static int read(@NonNull Samples samples, @NonNull long[] times, long afterUs) {
        int count = 0;
        int pastSync = -1;
        while (count < times.length) {
            long time = samples.timeUs();
            if (time < 0) {
                break;
            }
            if (count > 0 && samples.isSync() && pastSync < 0
                    && (time > afterUs || afterUs == Long.MAX_VALUE)) {
                pastSync = 0;
            }
            if (pastSync >= 0 && pastSync++ > LEADING_SAMPLES) {
                break;
            }
            times[count++] = time;
            if (!samples.advance()) {
                break;
            }
        }
        return count;
    }

    /** Reads a video's samples through the platform's extractor. */
    @RequiresApi(16)
    private static final class Extractor implements Samples {
        /** The extractor, with the video track chosen. */
        @NonNull private final MediaExtractor mExtractor;

        private Extractor(@NonNull MediaExtractor extractor) {
            mExtractor = extractor;
        }

        /**
         * The presentation time of the frame on screen at a moment of a video, or the moment
         * itself if the video's samples cannot be read, for the retriever to find.
         */
        @WorkerThread
        static long frameShownAt(@NonNull Context context, @NonNull Uri video, long timeUs) {
            MediaExtractor extractor = new MediaExtractor();
            try {
                extractor.setDataSource(context, video, null);
                for (int track = 0; track < extractor.getTrackCount(); track++) {
                    String mime = extractor.getTrackFormat(track).getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("video/")) {
                        extractor.selectTrack(track);
                        return VideoStills.frameShownAt(new Extractor(extractor), timeUs);
                    }
                }
                Log.w(TAG, video + " has no video track to time");
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Unable to read the frames of " + video, e);
            } finally {
                extractor.release();
            }
            return timeUs;
        }

        @Override
        public void seekTo(long timeUs) {
            mExtractor.seekTo(timeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        }

        @Override
        public long timeUs() {
            return mExtractor.getSampleTime();
        }

        @Override
        public boolean isSync() {
            return (mExtractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0;
        }

        @Override
        public boolean advance() {
            return mExtractor.advance();
        }
    }
}
