package com.xlythe.view.camera.ar;

import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.ArAnchor;
import com.xlythe.view.camera.CameraView;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.List;

/**
 * What AR knew of one frame, copied out for code that reads it off the render thread: the
 * shared Compose API's AR session, which keeps ARCore's types out of its own.
 *
 * <p>Everything is in the buffer's terms, as {@link ArMath} works in them: the part of the camera
 * image the texture shows, held the way the image is read out, which is the way the camera's pose
 * is held.</p>
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public final class ArFrameData {
    /** A flat surface facing up or down. */
    public static final int SURFACE_HORIZONTAL = 0;
    /** A flat surface standing upright. */
    public static final int SURFACE_VERTICAL = 1;
    /** A point AR has measured, on no plane it has found. */
    public static final int SURFACE_POINT = 2;

    /** What a {@link Hit} found. */
    @Retention(RetentionPolicy.SOURCE)
    @IntDef({SURFACE_HORIZONTAL, SURFACE_VERTICAL, SURFACE_POINT})
    public @interface Surface {}

    /** Hears each frame AR follows. */
    public interface Listener {
        /** Called on AR's render thread for every new frame, once anchors are updated. */
        @WorkerThread
        void onArFrame(@NonNull ArFrameData frame);
    }

    /** A surface found under a point of the buffer. */
    public static final class Hit {
        /** Where the point lies on the surface, facing out of it: 4x4, column-major. */
        @NonNull
        public final float[] pose;

        /** How far the point is from the camera, in metres. */
        public final float distance;

        /** What was found. */
        @Surface
        public final int surface;

        Hit(@NonNull float[] pose, float distance, @Surface int surface) {
            this.pose = pose;
            this.distance = distance;
            this.surface = surface;
        }
    }

    /** When the camera took the frame. */
    public final long timestampNanos;

    /** How AR followed the frame. */
    @NonNull
    public final CameraView.ArTracking tracking;

    /** The camera's pose in the world, camera-to-world, or null while not tracking. */
    @Nullable
    public final float[] cameraPose;

    /** The buffer's intrinsics, as {@link com.xlythe.view.camera.gl.GlMath#projection} takes them. */
    @Nullable
    public final float[] intrinsics;

    /** Where the buffer's coordinates, counted up from its bottom, read the texture and the depth. */
    @NonNull
    public final float[] bufferToTexture;

    /** Every anchor followed, each told where it is for this frame. */
    @NonNull
    public final List<ArAnchor> anchors;

    /** Columns of {@link #depthMillimetres}, or 0 with none. */
    public final int depthWidth;

    /** Rows of {@link #depthMillimetres}, or 0 with none. */
    public final int depthHeight;

    /**
     * The newest depth, in millimetres along the camera's view direction, unsigned, row by row
     * as the texture holds them from its first row; 0 where unknown. Null with none.
     */
    @Nullable
    public final short[] depthMillimetres;

    /** When {@link #depthMillimetres} was measured, or 0 with none. */
    public final long depthTimestampNanos;

    ArFrameData(long timestampNanos, @NonNull CameraView.ArTracking tracking,
            @Nullable float[] cameraPose, @Nullable float[] intrinsics,
            @NonNull float[] bufferToTexture, @NonNull List<ArAnchor> anchors, int depthWidth,
            int depthHeight, @Nullable short[] depthMillimetres, long depthTimestampNanos) {
        this.timestampNanos = timestampNanos;
        this.tracking = tracking;
        this.cameraPose = cameraPose;
        this.intrinsics = intrinsics;
        this.bufferToTexture = bufferToTexture;
        this.anchors = anchors;
        this.depthWidth = depthWidth;
        this.depthHeight = depthHeight;
        this.depthMillimetres = depthMillimetres;
        this.depthTimestampNanos = depthTimestampNanos;
    }
}
