package com.xlythe.view.camera;

import android.graphics.Rect;

import java.io.File;
import java.util.List;

/**
 * Reaches a module's motion history, burst pictures' motion, motion streams and frames' lens
 * calibrations, for tests in other packages.
 */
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

    /** Starts a motion stream on a module, as CameraView does. */
    public static MotionStream startMotionStream(ICameraModule module,
            MotionStream.Listener listener) {
        MotionStream stream = new MotionStream(module, listener);
        stream.start();
        return stream;
    }

    /** Stops a motion stream, as CameraView does. */
    public static void stopMotionStream(MotionStream stream) {
        stream.close();
    }

    /** The lens calibration of a frame the module was told of, as a frame stream asks it. */
    public static LensCalibration lensCalibration(ICameraModule module, long timestampNs,
            int width, int height) {
        return module.getLensCalibration(timestampNs, width, height);
    }

    /** What the camera read as it captured a frame the module was told of, or null. */
    public static CameraReadings capturedReadings(ICameraModule module, long timestampNs) {
        ICameraModule.CapturedFrame captured = module.getCapturedFrame(timestampNs);
        return captured == null ? null : captured.readings();
    }

    /** A frame's place among those the module was told of, or -1 for one it wasn't. */
    public static long capturedSequence(ICameraModule module, long timestampNs) {
        ICameraModule.CapturedFrame captured = module.getCapturedFrame(timestampNs);
        return captured == null ? -1 : captured.sequence;
    }

    /** Sets how long a frame's lens calibration waits for what the camera says of the frame. */
    public static void setFrameDetailsWait(ICameraModule module, long millis) {
        module.setFrameDetailsWaitForTesting(millis);
    }

    /** Tells the module what the camera said of a frame: when, and the sensor it shows. */
    public static void frameDetails(ICameraModule module, long timestampNs,
            Rect cropRegion) {
        module.onFrameDetails(new FrameCalibration.Frame(timestampNs, cropRegion, 1, false, 0, 0,
                null, null, null, null));
    }

    /** A burst picture's motion, as a file that is not turned stores it. */
    public static List<MediaTags.MotionSample> pictureMotion(ICameraModule module, File file) {
        return module.pictureMotion(file, 0, 0);
    }
}
