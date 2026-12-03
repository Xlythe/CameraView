package com.xlythe.view.camera.viewer;

import androidx.annotation.NonNull;

/** Reaches MediaView's test hooks from tests in other packages. */
public final class MediaViewTestHooks {
    private MediaViewTestHooks() {}

    /**
     * Has a view work out what each file is on the calling thread, so it has read and closed the
     * file before setFile returns. A test that then deletes the file does not race a worker still
     * reading it, which a host that will not delete an open file, as Windows will not, fails.
     */
    public static void workInline(@NonNull MediaView view) {
        view.setExecutor(Runnable::run);
    }
}
