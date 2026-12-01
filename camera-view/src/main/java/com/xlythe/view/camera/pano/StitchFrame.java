package com.xlythe.view.camera.pano;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * One frame kept from a sweep for stitching: how it was taken, and where it ends up pointing once
 * the frames are aligned against each other.
 *
 * <p>The camera's own axes are x across the frame as the sensor wrote it, y down it and z out
 * through the lens, as in {@link CameraPose}; its rotation into the world is the matrix whose
 * columns are those three axes in the world.</p>
 */
final class StitchFrame {
    /** The frame's width as kept. */
    final int width;

    /** Its height. */
    final int height;

    /**
     * The focal length in the frame's pixels as kept: as calibrated, then as refined by aligning
     * the frames.
     */
    float focal;

    /** The clockwise turn that stands the frame upright. */
    final int sensorRotation;

    /** Whether it came from a lens facing the user. */
    final boolean frontFacing;

    /** The camera's rotation into the world, as the sensor put it. */
    final double[] sensorToWorld;

    /** The camera's rotation into the world, once aligned. Starts as the sensor's. */
    double[] toWorld;

    /** When it was taken, in wall-clock milliseconds. */
    final long timeMillis;

    /** Each colour channel's gain, red, green and blue, once exposure is matched. */
    final float[] gains = {1f, 1f, 1f};

    /** The lens's falloff towards the corners, as {@link Vignetting} fits it; none at first. */
    double[] vignetting = Vignetting.NONE;

    /** How the frame is bent against parallax, as {@link MeshAligner} finds; null for none. */
    @Nullable FrameMesh mesh;

    StitchFrame(@NonNull CameraPose pose, long timeMillis) {
        this.width = pose.width;
        this.height = pose.height;
        this.focal = pose.focal;
        this.sensorRotation = pose.sensorRotation;
        this.frontFacing = pose.frontFacing;
        this.sensorToWorld = new double[] {
                pose.right[0], pose.down[0], pose.forward[0],
                pose.right[1], pose.down[1], pose.forward[1],
                pose.right[2], pose.down[2], pose.forward[2]};
        this.toWorld = sensorToWorld.clone();
        this.timeMillis = timeMillis;
    }

    /**
     * The pixel of the frame that shows a world direction, as continuous coordinates from its
     * top left corner, bent by its mesh.
     *
     * @param toCamera the transpose of {@link #toWorld}, which a caller drawing many pixels has
     * @param scratch two doubles of scratch
     * @return false when the direction is behind the camera
     */
    boolean pixel(@NonNull double[] toCamera, double east, double north, double up,
            @NonNull double[] out, @NonNull double[] scratch) {
        double x = toCamera[0] * east + toCamera[1] * north + toCamera[2] * up;
        double y = toCamera[3] * east + toCamera[4] * north + toCamera[5] * up;
        double z = toCamera[6] * east + toCamera[7] * north + toCamera[8] * up;
        if (z <= 1e-6) {
            return false;
        }
        out[0] = width / 2.0 + focal * x / z;
        out[1] = height / 2.0 + focal * y / z;
        if (mesh != null) {
            mesh.source(out[0], out[1], out, scratch);
        }
        return true;
    }

    /** The world direction the lens looks along, once aligned. */
    void forward(@NonNull double[] out) {
        out[0] = toWorld[2];
        out[1] = toWorld[5];
        out[2] = toWorld[8];
    }

    /** The aligned pose, scaled to a frame of the given width, for drawing with. */
    @NonNull
    CameraPose pose(int scaledWidth, int scaledHeight) {
        float scale = (float) scaledWidth / width;
        // The device-to-world matrix the pose is built from, undoing the camera's axes.
        CameraPose pose = new CameraPose(new float[] {1, 0, 0, 0, 1, 0, 0, 0, 1}, sensorRotation,
                frontFacing, scaledWidth, scaledHeight, focal * scale);
        for (int i = 0; i < 3; i++) {
            pose.right[i] = (float) toWorld[i * 3];
            pose.down[i] = (float) toWorld[i * 3 + 1];
            pose.forward[i] = (float) toWorld[i * 3 + 2];
        }
        return pose;
    }
}
