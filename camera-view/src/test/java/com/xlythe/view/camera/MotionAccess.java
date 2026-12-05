package com.xlythe.view.camera;

import java.io.File;
import java.util.List;

/** Reaches a module's motion history and burst pictures' motion, for tests in other packages. */
public final class MotionAccess {
    private MotionAccess() {}

    /** Holds the module's motion history and notes its camera, as a burst does. */
    public static void hold(ICameraModule module) {
        module.motionHistory().hold();
        module.noteBurstCamera();
    }

    /** Lets go of the module's motion history. */
    public static void release(ICameraModule module) {
        module.motionHistory().release();
    }

    /** Keeps a gyroscope reading at a moment on the elapsed-realtime clock. */
    public static void record(ICameraModule module, long timeNs) {
        module.motionHistory().record(MediaTags.MotionSample.TYPE_GYROSCOPE, timeNs,
                new float[] {1, 0, 0});
    }

    /** A burst picture's motion, as a file that is not turned stores it. */
    public static List<MediaTags.MotionSample> pictureMotion(ICameraModule module, File file) {
        return module.pictureMotion(file, 0, 0);
    }
}
