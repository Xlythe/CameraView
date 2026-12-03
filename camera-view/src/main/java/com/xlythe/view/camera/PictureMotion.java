package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The camera's motion over a picture's exposure, as a picture's XMP keeps it: an ordered array,
 * CameraView:MotionSamples in the library's namespace, of one entry per sample. Each entry is
 * the sample's CAMM type, its time in microseconds from the first row's exposure, and its values
 * in the order CAMM gives them, separated by spaces. XMP fits JPEG, HEIF and DNG alike, which a
 * CAMM track, being an MP4 track, does not.
 */
final class PictureMotion {
    /** The property's name, in {@link Xmp#NS_CAMERA_VIEW}. */
    static final String PROPERTY = "MotionSamples";

    private PictureMotion() {}

    /** Each sample as its entry in the array. */
    @NonNull
    static List<String> format(@NonNull List<MediaTags.MotionSample> samples) {
        List<String> entries = new ArrayList<>(samples.size());
        for (MediaTags.MotionSample sample : samples) {
            StringBuilder entry = new StringBuilder();
            entry.append(sample.getType()).append(' ')
                    .append(sample.getTime(TimeUnit.MICROSECONDS));
            for (double value : sample.getValues()) {
                entry.append(' ');
                // An exposure's values are whole nanoseconds; a sensor's, floats as it read them.
                if (sample.getType() == MediaTags.MotionSample.TYPE_EXPOSURE) {
                    entry.append(Math.round(value));
                } else {
                    entry.append((float) value);
                }
            }
            entries.add(entry.toString());
        }
        return entries;
    }

    /**
     * The samples an array's entries hold, in order, leaving out any entry that is not a whole
     * sample of a type CAMM defines.
     */
    @NonNull
    static List<MediaTags.MotionSample> parse(@NonNull List<String> entries) {
        List<MediaTags.MotionSample> samples = new ArrayList<>(entries.size());
        for (String entry : entries) {
            MediaTags.MotionSample sample = parse(entry);
            if (sample != null) {
                samples.add(sample);
            }
        }
        return samples;
    }

    /** The sample an entry holds, or null for one that holds none. */
    @Nullable
    private static MediaTags.MotionSample parse(@NonNull String entry) {
        String[] fields = entry.trim().split("\\s+");
        if (fields.length < 2) {
            return null;
        }
        try {
            int type = Integer.parseInt(fields[0]);
            int count = CameraMotionTrack.valueCount(type);
            if (count < 0 || fields.length != 2 + count) {
                return null;
            }
            long timeUs = Long.parseLong(fields[1]);
            double[] values = new double[count];
            for (int i = 0; i < count; i++) {
                values[i] = Double.parseDouble(fields[2 + i]);
            }
            return new MediaTags.MotionSample(CameraMotionTrack.typeOf(type), timeUs, values);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
