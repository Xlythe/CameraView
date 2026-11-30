package com.xlythe.view.camera.pano;

import androidx.annotation.NonNull;

/**
 * How far each part of a frame is from where a rotation alone puts it: a coarse grid of
 * displacements over the frame, in its own pixels, read between grid points bilinearly.
 *
 * <p>A phone swept by hand turns about the hand or the shoulder, not about its lens, so between
 * one frame and the next the lens moves a few centimetres and nearby things shift against far
 * ones. No rotation lines both up. Each frame is bent a little instead, smoothly, as the mesh says
 * (Zaragoza et al.'s as-projective-as-possible warps, solved for every frame at once).</p>
 *
 * <p>A pixel p of the frame shows what lies along the ray through p + d(p) under the frame's
 * rotation. Drawing the frame asks the inverse: the pixel that shows a given point.</p>
 */
final class FrameMesh {
    /** Grid points across the frame. */
    final int columns;

    /** Grid points down it. */
    final int rows;

    /** The frame's width, in the pixels the displacements are in. */
    final int width;

    /** The frame's height. */
    final int height;

    /** Each grid point's displacement across, row by row. */
    final float[] dx;

    /** Each grid point's displacement down. */
    final float[] dy;

    FrameMesh(int columns, int rows, int width, int height) {
        this.columns = columns;
        this.rows = rows;
        this.width = width;
        this.height = height;
        dx = new float[columns * rows];
        dy = new float[columns * rows];
    }

    /** Where a grid point sits in the frame, across. */
    double x(int column) {
        return (double) column * width / (columns - 1);
    }

    /** Where a grid point sits in the frame, down. */
    double y(int row) {
        return (double) row * height / (rows - 1);
    }

    /**
     * The four grid points around a point of the frame and their bilinear weights.
     *
     * @param index the points' indexes, four
     * @param weight their weights, four, adding to one
     */
    void weights(double x, double y, @NonNull int[] index, @NonNull double[] weight) {
        double gx = Math.max(0, Math.min(columns - 1 - 1e-9, x / width * (columns - 1)));
        double gy = Math.max(0, Math.min(rows - 1 - 1e-9, y / height * (rows - 1)));
        int c = (int) gx;
        int r = (int) gy;
        double fx = gx - c;
        double fy = gy - r;
        index[0] = r * columns + c;
        index[1] = r * columns + c + 1;
        index[2] = (r + 1) * columns + c;
        index[3] = (r + 1) * columns + c + 1;
        weight[0] = (1 - fx) * (1 - fy);
        weight[1] = fx * (1 - fy);
        weight[2] = (1 - fx) * fy;
        weight[3] = fx * fy;
    }

    /** The displacement at a point of the frame, into out: across, then down. */
    void at(double x, double y, @NonNull double[] out) {
        double gx = Math.max(0, Math.min(columns - 1 - 1e-9, x / width * (columns - 1)));
        double gy = Math.max(0, Math.min(rows - 1 - 1e-9, y / height * (rows - 1)));
        int c = (int) gx;
        int r = (int) gy;
        double fx = gx - c;
        double fy = gy - r;
        int i = r * columns + c;
        double w00 = (1 - fx) * (1 - fy);
        double w01 = fx * (1 - fy);
        double w10 = (1 - fx) * fy;
        double w11 = fx * fy;
        out[0] = w00 * dx[i] + w01 * dx[i + 1] + w10 * dx[i + columns]
                + w11 * dx[i + columns + 1];
        out[1] = w00 * dy[i] + w01 * dy[i + 1] + w10 * dy[i + columns]
                + w11 * dy[i + columns + 1];
    }

    /**
     * The pixel of the frame that shows what a rotation alone puts at (x, y): the p with
     * p + d(p) = (x, y), found by a few steps from (x, y), which the displacements' smoothness
     * makes converge at once.
     *
     * @param scratch two doubles of scratch
     */
    void source(double x, double y, @NonNull double[] out, @NonNull double[] scratch) {
        double px = x;
        double py = y;
        for (int i = 0; i < 3; i++) {
            at(px, py, scratch);
            px = x - scratch[0];
            py = y - scratch[1];
        }
        out[0] = px;
        out[1] = py;
    }

    /** The largest displacement anywhere, in pixels. */
    double largest() {
        double largest = 0;
        for (int i = 0; i < dx.length; i++) {
            largest = Math.max(largest, Math.hypot(dx[i], dy[i]));
        }
        return largest;
    }
}
