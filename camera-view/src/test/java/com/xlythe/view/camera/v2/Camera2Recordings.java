package com.xlythe.view.camera.v2;

/** Sets what a Camera2 recording session reports, for tests outside this package. */
public final class Camera2Recordings {
    private Camera2Recordings() {}

    /** Says whether the recording just made was stored mirrored, as its session would. */
    public static void setMirrored(Camera2Module module, boolean mirrored) {
        module.setRecordingMirrored(mirrored);
    }
}
