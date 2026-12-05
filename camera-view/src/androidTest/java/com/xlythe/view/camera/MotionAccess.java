package com.xlythe.view.camera;

import androidx.annotation.NonNull;
import androidx.annotation.UiThread;

import java.lang.reflect.Field;
import java.util.Arrays;

/** Reaches what a CameraView's motion recorder heard, from the test package's device tests. */
public final class MotionAccess {
    private MotionAccess() {}

    /**
     * When the camera captured each frame its backend told the motion recorder of during the
     * last recording, on the elapsed-realtime clock, rising: the camera's own timestamps, as they
     * were before anything was timed from them. Frames heard of during a pause are among them.
     */
    @UiThread
    @NonNull
    public static long[] framesHeard(@NonNull CameraView view) {
        ICameraModule module = (ICameraModule) read(CameraView.class, view, "mCameraModule");
        MotionRecorder motion = (MotionRecorder) read(ICameraModule.class, module, "mMotion");
        if (motion == null) {
            throw new AssertionError("the camera recorded no motion");
        }
        synchronized (motion) {
            long[] frames = (long[]) read(MotionRecorder.class, motion, "mFrames");
            int count = (int) read(MotionRecorder.class, motion, "mFrameCount");
            long[] heard = Arrays.copyOf(frames, count);
            Arrays.sort(heard);
            return heard;
        }
    }

    private static Object read(@NonNull Class<?> owner, @NonNull Object instance,
            @NonNull String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(instance);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("no " + name + " in " + owner.getSimpleName(), e);
        }
    }
}
