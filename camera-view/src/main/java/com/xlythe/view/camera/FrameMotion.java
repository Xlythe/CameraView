package com.xlythe.view.camera;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.List;

/**
 * The camera's motion over one picture's exposure, as CAMM lays samples out: first the exposure
 * itself, how long each row was exposed and how long the rolling shutter took from the first row
 * to the last, then each gyroscope and accelerometer reading from a little before the first row
 * was exposed to a little after the last row was, timed from the first row's exposure.
 *
 * <p>The readings are turned into the axes of the picture as it is stored: x to its right, y
 * down it and z out of the lens, as a recording's motion track has them.</p>
 */
final class FrameMotion {
    /**
     * How far either side of the exposure readings are kept: 10 ms, a reading or two of a
     * gyroscope read 200 times a second, so the motion at either edge can be interpolated.
     */
    static final long MARGIN_NS = 10_000_000L;

    private FrameMotion() {}

    /**
     * The samples for a picture's exposure, from the readings kept around it.
     *
     * @param readings readings in the device's axes, on the elapsed-realtime clock
     * @param exposureStartNs when the first row's exposure started, on the elapsed-realtime
     *     clock
     * @param exposureNs how long each row was exposed
     * @param skewNs how long the rolling shutter took from the first row to the last, or 0 where
     *     the camera does not say
     * @param axes the sensor picture's axes in the device's, as {@link MotionRecorder#axes} has
     *     them for the camera that took it
     * @param pictureTurn how far the stored picture is turned clockwise from the sensor's
     */
    @AnyThread
    @NonNull
    static List<MediaTags.MotionSample> over(@NonNull List<MotionHistory.Reading> readings,
            long exposureStartNs, long exposureNs, long skewNs, @NonNull int[][] axes,
            int pictureTurn) {
        List<MediaTags.MotionSample> samples = new ArrayList<>();
        samples.add(new MediaTags.MotionSample(MediaTags.MotionSample.TYPE_EXPOSURE, 0,
                new double[] {Math.max(0, exposureNs), Math.max(0, skewNs)}));
        long fromNs = exposureStartNs - MARGIN_NS;
        long toNs = exposureStartNs + Math.max(0, skewNs) + Math.max(0, exposureNs) + MARGIN_NS;
        for (MotionHistory.Reading reading : readings) {
            if (reading.timeNs < fromNs || reading.timeNs > toNs) {
                continue;
            }
            long sinceNs = reading.timeNs - exposureStartNs;
            // Rounded down, so a reading just before the exposure stays before it.
            long timeUs = sinceNs >= 0 ? sinceNs / 1000 : -((999 - sinceNs) / 1000);
            samples.add(new MediaTags.MotionSample(reading.type, timeUs, MotionRecorder.turned(
                    MotionRecorder.toCamera(axes, reading.values), pictureTurn)));
        }
        return samples;
    }
}
