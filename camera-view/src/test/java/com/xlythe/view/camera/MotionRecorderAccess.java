package com.xlythe.view.camera;

import static org.junit.Assert.assertNotNull;

import androidx.annotation.NonNull;

import org.robolectric.util.ReflectionHelpers;

import java.util.List;

/** Reaches a module's motion recorder from the backends' tests, which live in other packages. */
public final class MotionRecorderAccess {
    private MotionRecorderAccess() {}

    /** Starts recording the module's motion, as CameraView does when a recording starts. */
    public static void startRecordingMotion(@NonNull ICameraModule module) {
        module.startRecordingMotion();
    }

    /** Gives the module's motion recorder a gyroscope reading, taken at a moment on the clock. */
    public static void read(@NonNull ICameraModule module, long elapsedNs) {
        motion(module).record(MediaTags.MotionSample.TYPE_GYROSCOPE, elapsedNs, new float[3]);
    }

    /**
     * When each reading the recording keeps was taken, on the recording's own clock, which
     * leaves out its pauses. Stops reading the sensors.
     */
    @NonNull
    public static long[] takeReadingTimes(@NonNull ICameraModule module) {
        List<MotionRecorder.Reading> readings = motion(module).takeReadings();
        long[] times = new long[readings.size()];
        for (int i = 0; i < times.length; i++) {
            times[i] = readings.get(i).timeNs;
        }
        return times;
    }

    @NonNull
    private static MotionRecorder motion(@NonNull ICameraModule module) {
        MotionRecorder motion = ReflectionHelpers.getField(module, "mMotion");
        assertNotNull("the module records no motion", motion);
        return motion;
    }
}
