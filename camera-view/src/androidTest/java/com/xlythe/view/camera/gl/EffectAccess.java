package com.xlythe.view.camera.gl;

import androidx.annotation.NonNull;

/** Reaches what an effect has been handed by the camera from the test package's device tests. */
public final class EffectAccess {
    private EffectAccess() {}

    /**
     * Whether the camera finds faces for the mask and has handed it at least one frame's faces:
     * its model has loaded and reads the camera's frames.
     */
    public static boolean hasTrackedAFrame(@NonNull FaceMask mask) {
        // Untracked, a mask is ready for any moment; tracked, only once faces have come.
        return !mask.hasFacesFor(Long.MAX_VALUE) && mask.hasFacesFor(1);
    }

    /**
     * Whether the camera segments its frames for the replacer and has handed it at least one
     * mask: its segmenter reads the camera's frames.
     */
    public static boolean hasSegmentedAFrame(@NonNull BackgroundReplacer replacer) {
        return !replacer.hasMaskFor(Long.MAX_VALUE) && replacer.hasMaskFor(1);
    }
}
