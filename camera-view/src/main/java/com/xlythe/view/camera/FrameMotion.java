package com.xlythe.view.camera;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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

    /**
     * How far from the exposure the nearest reading on either side of it is looked for, where
     * none falls inside the margin: 100 ms, so a sensor read ten times a second still brackets
     * an exposure, and one that has stopped isn't taken for the picture's motion.
     */
    static final long BRACKET_NS = 100_000_000L;

    private FrameMotion() {}

    /**
     * The samples for a picture's exposure, from the readings kept around it: every reading
     * within {@link #MARGIN_NS} of it, and for each sensor the nearest reading on either side of
     * it within {@link #BRACKET_NS}, so the motion at its edges can be interpolated even from a
     * sensor read less often than the margin.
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
        long exposureEndNs = exposureStartNs + Math.max(0, skewNs) + Math.max(0, exposureNs);
        long fromNs = exposureStartNs - MARGIN_NS;
        long toNs = exposureEndNs + MARGIN_NS;
        // For each sensor, the nearest reading at or before the first row's exposure and at or
        // after the last row's, within reach.
        Map<Integer, MotionHistory.Reading> before = new HashMap<>();
        Map<Integer, MotionHistory.Reading> after = new HashMap<>();
        List<MotionHistory.Reading> kept = new ArrayList<>();
        for (MotionHistory.Reading reading : readings) {
            if (reading.timeNs <= exposureStartNs
                    && reading.timeNs >= exposureStartNs - BRACKET_NS) {
                before.put(reading.type, reading);
            }
            if (reading.timeNs >= exposureEndNs && reading.timeNs <= exposureEndNs + BRACKET_NS
                    && !after.containsKey(reading.type)) {
                after.put(reading.type, reading);
            }
            if (reading.timeNs >= fromNs && reading.timeNs <= toNs) {
                kept.add(reading);
            }
        }
        // A sensor read less often than the margin can leave an edge, or the whole exposure,
        // without a reading: the nearest one beyond the margin brackets it.
        for (MotionHistory.Reading reading : before.values()) {
            if (reading.timeNs < fromNs) {
                kept.add(0, reading);
            }
        }
        for (MotionHistory.Reading reading : after.values()) {
            if (reading.timeNs > toNs) {
                kept.add(reading);
            }
        }
        Collections.sort(kept, (a, b) -> Long.compare(a.timeNs, b.timeNs));
        for (MotionHistory.Reading reading : kept) {
            long sinceNs = reading.timeNs - exposureStartNs;
            // Rounded down, so a reading just before the exposure stays before it.
            long timeUs = sinceNs >= 0 ? sinceNs / 1000 : -((999 - sinceNs) / 1000);
            samples.add(new MediaTags.MotionSample(reading.type, timeUs, MotionRecorder.turned(
                    MotionRecorder.toCamera(axes, reading.values), pictureTurn)));
        }
        return samples;
    }
}
