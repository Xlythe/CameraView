package com.xlythe.view.camera;

import com.xlythe.view.camera.gl.BackgroundBlur;

import java.lang.reflect.Field;

/**
 * Reaches the library's photo mode test switch, and what a camera runs a mode through, from
 * device tests in other packages, which is the only reason it is public.
 */
public final class PhotoModeTesting {
    private PhotoModeTesting() {}

    /**
     * Has background blur go through the library's own blur on every camera, the ones with a blur
     * of their own included, until called again with false.
     */
    public static void forceBlurFallback(boolean forced) {
        ICameraModule.setBlurFallbackForced(forced);
    }

    /** The mode the camera's own processing runs now, or NONE. */
    @CameraView.PhotoMode
    public static int ownPhotoMode(CameraView camera) {
        return module(camera).getOwnPhotoMode();
    }

    /**
     * The mode the library processes pictures in itself after taking them, or NONE: with no mode
     * on, one the camera runs, and background blur drawn live.
     */
    @CameraView.PhotoMode
    public static int processedPhotoMode(CameraView camera) {
        return module(camera).getProcessedPhotoMode();
    }

    /** Whether the library is drawing background blur live, through the segmenter. */
    public static boolean isBlurringLive(CameraView camera) {
        return module(camera).getDrawingRenderer() instanceof BackgroundBlur;
    }

    private static ICameraModule module(CameraView camera) {
        try {
            Field field = CameraView.class.getDeclaredField("mCameraModule");
            field.setAccessible(true);
            return (ICameraModule) field.get(camera);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }
}
