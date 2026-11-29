package com.xlythe.view.camera;

import android.view.SurfaceView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/** Reaches VideoView's test hooks from the viewer package's device tests. */
public final class VideoViewAccess {
    private VideoViewAccess() {}

    /** Whether the video is showing on the HDR surface. */
    public static boolean isShowingHdr(@NonNull VideoView view) {
        return view.isShowingHdr();
    }

    /** Whether the video is showing on the HDR surface, drawn turned through GL. */
    public static boolean isRelayingHdr(@NonNull VideoView view) {
        return view.isRelayingHdr();
    }

    /** The HDR surface's view, or null before an HDR video has asked for one. */
    @Nullable
    public static SurfaceView hdrSurfaceView(@NonNull VideoView view) {
        return view.getHdrSurface().getSurfaceView();
    }
}
