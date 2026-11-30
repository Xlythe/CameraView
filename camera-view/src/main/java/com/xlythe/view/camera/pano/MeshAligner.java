package com.xlythe.view.camera.pano;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import java.util.ArrayList;
import java.util.List;

/**
 * Bends each frame a little, once the frames are turned into place, so that what parallax still
 * leaves out of line comes into line where frames overlap.
 *
 * <p>Points are matched across every overlap by their brightness: each patch of one frame is
 * looked for in the other, turned into the first frame's view by the rotations found, within a
 * few pixels of where those rotations put it. What is left between the pair is parallax, or a
 * little of the rotations' own error. Then one mesh per frame ({@link FrameMesh}) is solved for
 * at once, by least squares: every matched pair of points should land on one ray once both
 * frames are bent, each mesh should bend smoothly, and none should bend without need. The
 * correction is shared out between the two frames of each overlap rather than given to one,
 * which is what lets three or more frames that disagree meet halfway.</p>
 *
 * <p>The meshes are solved by conjugate gradients on the normal equations, multiplied out match
 * by match rather than stored, which for a hundred frames is a few thousand unknowns.</p>
 */
@WorkerThread
final class MeshAligner {
    /** Grid points across each frame. */
    static final int COLUMNS = 8;

    /** Grid points down each frame. */
    static final int ROWS = 6;

    /** How far either way a patch is looked for, in pixels of the brightness matched on. */
    static final int SEARCH = 12;

    /** Half the side of a patch, in the same pixels. */
    static final int PATCH = 7;

    /** The spacing of the points matched in each overlap. */
    static final int STEP = 18;

    /** The lowest correlation a match is taken at. */
    static final double MIN_CORRELATION = 0.85;

    /**
     * How much better a match must be than the best a few pixels from it: planks and tiles repeat,
     * and a match that would fit one plank along as well proves nothing.
     */
    static final double MIN_MARGIN = 0.04;

    /** The least contrast a patch needs, out of 255, to be matched at all. */
    static final double MIN_CONTRAST = 4;

    /** How much a mesh's bending counts against the matches, per pair of neighbouring points. */
    static final double SMOOTHNESS = 2;

    /** How much any displacement counts, which keeps a mesh no match reaches flat. */
    static final double DAMPING = 0.02;

    /** Beyond this many pixels a match's error counts linearly, so a wrong one cannot pull. */
    static final double HUBER_PIXELS = 2;

    /** A point of one frame and where its match lies in another, in each frame's own pixels. */
    static final class Match {
        /** The first frame. */
        final int first;

        /** The point in the first frame, across. */
        final double ax;

        /** The point in the first frame, down. */
        final double ay;

        /** The second frame. */
        final int second;

        /** Where it lies in the second frame, across. */
        final double bx;

        /** Where it lies in the second frame, down. */
        final double by;

        Match(int first, double ax, double ay, int second, double bx, double by) {
            this.first = first;
            this.ax = ax;
            this.ay = ay;
            this.second = second;
            this.bx = bx;
            this.by = by;
        }
    }

    private MeshAligner() {}

    /**
     * Matches points across every pair of frames that overlap.
     *
     * @param lumas each frame's brightness, shrunk by {@code shrink} each way
     * @param reach the widest angle between two frames' lines of sight worth matching, radians
     * @return the matches, in the frames' own pixels
     */
    @NonNull
    static List<Match> match(@NonNull StitchFrame[] frames, @NonNull byte[][] lumas, int shrink,
            double reach) {
        List<Match> matches = new ArrayList<>();
        double[] fi = new double[3];
        double[] fj = new double[3];
        for (int i = 0; i < frames.length; i++) {
            if (lumas[i] == null) {
                continue;
            }
            frames[i].forward(fi);
            for (int j = i + 1; j < frames.length; j++) {
                if (lumas[j] == null) {
                    continue;
                }
                frames[j].forward(fj);
                double angle = Math.acos(Math.max(-1, Math.min(1,
                        fi[0] * fj[0] + fi[1] * fj[1] + fi[2] * fj[2])));
                if (angle <= reach) {
                    matchPair(frames, lumas, shrink, i, j, matches);
                }
            }
        }
        return matches;
    }

    /** Matches the points of one frame on a grid that the other frame also sees. */
    private static void matchPair(@NonNull StitchFrame[] frames, @NonNull byte[][] lumas,
            int shrink, int i, int j, @NonNull List<Match> out) {
        StitchFrame a = frames[i];
        StitchFrame b = frames[j];
        int w = a.width / shrink;
        int h = a.height / shrink;
        int bw = b.width / shrink;
        int bh = b.height / shrink;
        double fa = a.focal / shrink;
        double fb = b.focal / shrink;
        // From the first camera's axes into the second's.
        double[] turn = Rotations.multiply(Rotations.transpose(b.toWorld), a.toWorld);
        int reach = PATCH + SEARCH;
        int side = 2 * reach + 1;
        float[] warped = new float[side * side];
        float[] patch = new float[(2 * PATCH + 1) * (2 * PATCH + 1)];
        double[] ray = new double[3];
        double[] point = new double[2];
        for (int y = reach; y < h - reach; y += STEP) {
            for (int x = reach; x < w - reach; x += STEP) {
                // The first frame's patch, which must have something to match.
                if (!patch(lumas[i], w, x, y, patch)) {
                    continue;
                }
                // The second frame drawn into the first's view around the point.
                boolean inside = true;
                for (int dy = -reach; dy <= reach && inside; dy++) {
                    for (int dx = -reach; dx <= reach; dx++) {
                        rayOf(x + dx, y + dy, w, h, fa, ray);
                        if (!project(turn, ray, bw, bh, fb, point)
                                || point[0] < 0 || point[1] < 0
                                || point[0] > bw - 1.001 || point[1] > bh - 1.001) {
                            inside = false;
                            break;
                        }
                        warped[(dy + reach) * side + dx + reach] =
                                sample(lumas[j], bw, point[0], point[1]);
                    }
                }
                if (!inside) {
                    continue;
                }
                double[] found = search(patch, warped, side);
                if (found == null) {
                    continue;
                }
                // The first frame's point, and where its match is in the second.
                rayOf(x + found[0], y + found[1], w, h, fa, ray);
                project(turn, ray, bw, bh, fb, point);
                out.add(new Match(i, (x + 0.5) * shrink, (y + 0.5) * shrink, j,
                        (point[0] + 0.5) * shrink, (point[1] + 0.5) * shrink));
            }
        }
    }

    /**
     * Where the patch matches best in the drawn neighbourhood, to a fraction of a pixel, as an
     * offset from its middle; null if nowhere matches well and uniquely.
     */
    @Nullable
    static double[] search(@NonNull float[] patch, @NonNull float[] warped, int side) {
        int reach = (side - 1) / 2;
        int range = reach - PATCH;
        double[] scores = new double[(2 * range + 1) * (2 * range + 1)];
        int span = 2 * range + 1;
        double best = -2;
        int bestX = 0;
        int bestY = 0;
        // Every other offset first, then every offset round the best of those.
        for (int dy = -range; dy <= range; dy += 2) {
            for (int dx = -range; dx <= range; dx += 2) {
                double score = correlation(patch, warped, side, reach + dx, reach + dy);
                scores[(dy + range) * span + dx + range] = score;
                if (score > best) {
                    best = score;
                    bestX = dx;
                    bestY = dy;
                }
            }
        }
        int coarseX = bestX;
        int coarseY = bestY;
        for (int dy = coarseY - 1; dy <= coarseY + 1; dy++) {
            for (int dx = coarseX - 1; dx <= coarseX + 1; dx++) {
                if (Math.abs(dx) > range || Math.abs(dy) > range) {
                    continue;
                }
                double score = correlation(patch, warped, side, reach + dx, reach + dy);
                scores[(dy + range) * span + dx + range] = score;
                if (score > best) {
                    best = score;
                    bestX = dx;
                    bestY = dy;
                }
            }
        }
        if (best < MIN_CORRELATION || Math.abs(bestX) == range || Math.abs(bestY) == range) {
            return null;
        }
        // Unique: nothing three or more pixels away scores nearly as well.
        double runnerUp = -2;
        for (int dy = -range; dy <= range; dy++) {
            for (int dx = -range; dx <= range; dx++) {
                double score = scores[(dy + range) * span + dx + range];
                if (score != 0 && Math.max(Math.abs(dx - bestX), Math.abs(dy - bestY)) >= 3) {
                    runnerUp = Math.max(runnerUp, score);
                }
            }
        }
        if (best - runnerUp < MIN_MARGIN) {
            return null;
        }
        // A parabola through each axis's neighbours puts the peak between pixels.
        double left = correlation(patch, warped, side, reach + bestX - 1, reach + bestY);
        double right = correlation(patch, warped, side, reach + bestX + 1, reach + bestY);
        double up = correlation(patch, warped, side, reach + bestX, reach + bestY - 1);
        double down = correlation(patch, warped, side, reach + bestX, reach + bestY + 1);
        return new double[] {bestX + peak(left, best, right), bestY + peak(up, best, down)};
    }

    private static double peak(double before, double at, double after) {
        double curve = before - 2 * at + after;
        return curve < 0 ? Math.max(-0.5, Math.min(0.5, (before - after) / (2 * curve))) : 0;
    }

    /** The patch round a point, if it has the contrast to be matched. */
    private static boolean patch(@NonNull byte[] luma, int w, int x, int y,
            @NonNull float[] out) {
        int n = 0;
        double sum = 0;
        double squares = 0;
        for (int dy = -PATCH; dy <= PATCH; dy++) {
            for (int dx = -PATCH; dx <= PATCH; dx++) {
                float v = luma[(y + dy) * w + x + dx] & 0xFF;
                out[n++] = v;
                sum += v;
                squares += v * v;
            }
        }
        double mean = sum / n;
        return Math.sqrt(Math.max(0, squares / n - mean * mean)) >= MIN_CONTRAST;
    }

    /** The normalised correlation of the patch with the neighbourhood centred at (cx, cy). */
    private static double correlation(@NonNull float[] patch, @NonNull float[] warped, int side,
            int cx, int cy) {
        double st = 0;
        double sw = 0;
        double stt = 0;
        double sww = 0;
        double stw = 0;
        int n = 0;
        for (int dy = -PATCH; dy <= PATCH; dy++) {
            int row = (cy + dy) * side + cx;
            for (int dx = -PATCH; dx <= PATCH; dx++) {
                double t = patch[n++];
                double v = warped[row + dx];
                st += t;
                sw += v;
                stt += t * t;
                sww += v * v;
                stw += t * v;
            }
        }
        double vt = stt - st * st / n;
        double vw = sww - sw * sw / n;
        if (vt <= 1e-9 || vw <= 1e-9) {
            return -1;
        }
        return (stw - st * sw / n) / Math.sqrt(vt * vw);
    }

    /** The brightness between pixel centres. */
    private static float sample(@NonNull byte[] luma, int w, double x, double y) {
        int x0 = (int) x;
        int y0 = (int) y;
        double fx = x - x0;
        double fy = y - y0;
        int p = y0 * w + x0;
        double top = (luma[p] & 0xFF) + fx * ((luma[p + 1] & 0xFF) - (luma[p] & 0xFF));
        double bottom = (luma[p + w] & 0xFF)
                + fx * ((luma[p + w + 1] & 0xFF) - (luma[p + w] & 0xFF));
        return (float) (top + fy * (bottom - top));
    }

    /** The unit ray through a pixel, counted from the first pixel's centre. */
    private static void rayOf(double x, double y, int w, int h, double f, @NonNull double[] out) {
        double rx = (x + 0.5 - w / 2.0) / f;
        double ry = (y + 0.5 - h / 2.0) / f;
        double length = Math.sqrt(rx * rx + ry * ry + 1);
        out[0] = rx / length;
        out[1] = ry / length;
        out[2] = 1 / length;
    }

    /** Where a ray of the first camera falls in the second, counted from its first pixel. */
    private static boolean project(@NonNull double[] turn, @NonNull double[] ray, int w, int h,
            double f, @NonNull double[] out) {
        double x = turn[0] * ray[0] + turn[1] * ray[1] + turn[2] * ray[2];
        double y = turn[3] * ray[0] + turn[4] * ray[1] + turn[5] * ray[2];
        double z = turn[6] * ray[0] + turn[7] * ray[1] + turn[8] * ray[2];
        if (z < 0.2) {
            return false;
        }
        out[0] = f * x / z + w / 2.0 - 0.5;
        out[1] = f * y / z + h / 2.0 - 0.5;
        return true;
    }

    /**
     * Solves for every frame's mesh.
     *
     * @return each frame's mesh, flat for a frame no match reaches
     */
    @NonNull
    static FrameMesh[] solve(@NonNull StitchFrame[] frames, @NonNull List<Match> matches) {
        int n = frames.length;
        FrameMesh[] meshes = new FrameMesh[n];
        for (int i = 0; i < n; i++) {
            meshes[i] = new FrameMesh(COLUMNS, ROWS, frames[i].width, frames[i].height);
        }
        int perFrame = COLUMNS * ROWS * 2;
        int unknowns = n * perFrame;
        double[] x = new double[unknowns];
        // Each match's Jacobian rows: 3 rows of 8 coefficients for the 8 unknowns it touches
        // through each frame's four surrounding grid points, two displacements each.
        int count = matches.size();
        int[] index = new int[count * 16];
        double[] jacobian = new double[count * 3 * 16];
        double[] residual = new double[count * 3];
        double[] weight = new double[count];
        // A few rounds of reweighting, each linearised about where the last left the meshes.
        for (int round = 0; round < 3; round++) {
            for (int k = 0; k < count; k++) {
                linearise(frames, meshes, matches.get(k), k, perFrame, index, jacobian, residual);
                double e = Math.sqrt(sq(residual[k * 3]) + sq(residual[k * 3 + 1])
                        + sq(residual[k * 3 + 2]));
                weight[k] = e <= HUBER_PIXELS ? 1 : HUBER_PIXELS / e;
            }
            double[] step = conjugateGradients(n, perFrame, count, index, jacobian, residual,
                    weight, x);
            for (int u = 0; u < unknowns; u++) {
                x[u] += step[u];
            }
            for (int i = 0; i < n; i++) {
                for (int v = 0; v < COLUMNS * ROWS; v++) {
                    meshes[i].dx[v] = (float) x[i * perFrame + v * 2];
                    meshes[i].dy[v] = (float) x[i * perFrame + v * 2 + 1];
                }
            }
        }
        return meshes;
    }

    /** One match's error, in pixels, and how it moves with the displacements it touches. */
    private static void linearise(@NonNull StitchFrame[] frames, @NonNull FrameMesh[] meshes,
            @NonNull Match m, int k, int perFrame, @NonNull int[] index,
            @NonNull double[] jacobian, @NonNull double[] residual) {
        double[] na = new double[9];
        double[] nb = new double[9];
        double[] da = new double[2];
        double[] db = new double[2];
        meshes[m.first].at(m.ax, m.ay, da);
        meshes[m.second].at(m.bx, m.by, db);
        StitchFrame a = frames[m.first];
        StitchFrame b = frames[m.second];
        double focal = a.focal;
        // The rays through the displaced points, and how each moves with its point.
        ray(a, m.ax + da[0], m.ay + da[1], na);
        ray(b, m.bx + db[0], m.by + db[1], nb);
        double[] wa = new double[3];
        double[] wb = new double[3];
        Rotations.apply(a.toWorld, na[0], na[1], na[2], wa);
        Rotations.apply(b.toWorld, nb[0], nb[1], nb[2], wb);
        for (int r = 0; r < 3; r++) {
            residual[k * 3 + r] = focal * (wa[r] - wb[r]);
        }
        int[] vertices = new int[4];
        double[] weights = new double[4];
        double[] column = new double[3];
        for (int side = 0; side < 2; side++) {
            StitchFrame frame = side == 0 ? a : b;
            double[] n = side == 0 ? na : nb;
            double sign = side == 0 ? 1 : -1;
            meshes[side == 0 ? m.first : m.second].weights(side == 0 ? m.ax : m.bx,
                    side == 0 ? m.ay : m.by, vertices, weights);
            int base = (side == 0 ? m.first : m.second) * perFrame;
            for (int axis = 0; axis < 2; axis++) {
                // How the world ray moves with the point, across (axis 0) or down (axis 1).
                Rotations.apply(frame.toWorld, n[3 + axis * 3], n[4 + axis * 3],
                        n[5 + axis * 3], column);
                for (int v = 0; v < 4; v++) {
                    int slot = side * 8 + v * 2 + axis;
                    index[k * 16 + slot] = base + vertices[v] * 2 + axis;
                    for (int r = 0; r < 3; r++) {
                        jacobian[(k * 3 + r) * 16 + slot] =
                                sign * focal * column[r] * weights[v];
                    }
                }
            }
        }
    }

    /**
     * The unit ray through a point of a frame, then its derivatives across and down: nine
     * doubles, in the camera's axes.
     */
    private static void ray(@NonNull StitchFrame frame, double x, double y, @NonNull double[] out) {
        double f = frame.focal;
        double ux = (x - frame.width / 2.0) / f;
        double uy = (y - frame.height / 2.0) / f;
        double length = Math.sqrt(ux * ux + uy * uy + 1);
        double nx = ux / length;
        double ny = uy / length;
        double nz = 1 / length;
        out[0] = nx;
        out[1] = ny;
        out[2] = nz;
        // d(u/|u|) = (I - n n^T) du / |u|, with du = (1/f, 0, 0) across and (0, 1/f, 0) down.
        double s = 1 / (f * length);
        out[3] = (1 - nx * nx) * s;
        out[4] = -ny * nx * s;
        out[5] = -nz * nx * s;
        out[6] = -nx * ny * s;
        out[7] = (1 - ny * ny) * s;
        out[8] = -nz * ny * s;
    }

    /**
     * Solves (J^T W J + smoothness + damping) dx = -(J^T W r + their pull on x) by conjugate
     * gradients, multiplying out by match rather than storing the matrix.
     */
    @NonNull
    private static double[] conjugateGradients(int frames, int perFrame, int count,
            @NonNull int[] index, @NonNull double[] jacobian, @NonNull double[] residual,
            @NonNull double[] weight, @NonNull double[] x) {
        int unknowns = frames * perFrame;
        double[] b = new double[unknowns];
        // The gradient: the matches', and the smoothness's and damping's at the current meshes.
        for (int k = 0; k < count; k++) {
            for (int slot = 0; slot < 16; slot++) {
                double sum = 0;
                for (int r = 0; r < 3; r++) {
                    sum += jacobian[(k * 3 + r) * 16 + slot] * residual[k * 3 + r];
                }
                b[index[k * 16 + slot]] -= weight[k] * sum;
            }
        }
        double[] regular = new double[unknowns];
        regularise(frames, perFrame, x, regular);
        for (int u = 0; u < unknowns; u++) {
            b[u] -= regular[u];
        }
        double[] dx = new double[unknowns];
        double[] r = b.clone();
        double[] p = r.clone();
        double[] ap = new double[unknowns];
        double rr = dot(r, r);
        double target = 1e-10 * Math.max(rr, 1e-30);
        for (int iteration = 0; iteration < 300 && rr > target; iteration++) {
            multiply(frames, perFrame, count, index, jacobian, weight, p, ap);
            double alpha = rr / Math.max(1e-30, dot(p, ap));
            for (int u = 0; u < unknowns; u++) {
                dx[u] += alpha * p[u];
                r[u] -= alpha * ap[u];
            }
            double next = dot(r, r);
            double beta = next / rr;
            rr = next;
            for (int u = 0; u < unknowns; u++) {
                p[u] = r[u] + beta * p[u];
            }
        }
        return dx;
    }

    /** out = (J^T W J + smoothness + damping) v. */
    private static void multiply(int frames, int perFrame, int count, @NonNull int[] index,
            @NonNull double[] jacobian, @NonNull double[] weight, @NonNull double[] v,
            @NonNull double[] out) {
        regularise(frames, perFrame, v, out);
        double[] jv = new double[3];
        for (int k = 0; k < count; k++) {
            jv[0] = 0;
            jv[1] = 0;
            jv[2] = 0;
            for (int slot = 0; slot < 16; slot++) {
                double value = v[index[k * 16 + slot]];
                for (int r = 0; r < 3; r++) {
                    jv[r] += jacobian[(k * 3 + r) * 16 + slot] * value;
                }
            }
            for (int slot = 0; slot < 16; slot++) {
                double sum = 0;
                for (int r = 0; r < 3; r++) {
                    sum += jacobian[(k * 3 + r) * 16 + slot] * jv[r];
                }
                out[index[k * 16 + slot]] += weight[k] * sum;
            }
        }
    }

    /** out = (smoothness + damping) v: each mesh's grid Laplacian, and a pull towards none. */
    private static void regularise(int frames, int perFrame, @NonNull double[] v,
            @NonNull double[] out) {
        for (int i = 0; i < frames; i++) {
            int base = i * perFrame;
            for (int row = 0; row < ROWS; row++) {
                for (int column = 0; column < COLUMNS; column++) {
                    int vertex = row * COLUMNS + column;
                    for (int axis = 0; axis < 2; axis++) {
                        int u = base + vertex * 2 + axis;
                        double sum = DAMPING * v[u];
                        if (column + 1 < COLUMNS) {
                            sum += SMOOTHNESS * (v[u] - v[u + 2]);
                        }
                        if (column > 0) {
                            sum += SMOOTHNESS * (v[u] - v[u - 2]);
                        }
                        if (row + 1 < ROWS) {
                            sum += SMOOTHNESS * (v[u] - v[u + COLUMNS * 2]);
                        }
                        if (row > 0) {
                            sum += SMOOTHNESS * (v[u] - v[u - COLUMNS * 2]);
                        }
                        out[u] = sum;
                    }
                }
            }
        }
    }

    private static double dot(@NonNull double[] a, @NonNull double[] b) {
        double sum = 0;
        for (int i = 0; i < a.length; i++) {
            sum += a[i] * b[i];
        }
        return sum;
    }

    private static double sq(double v) {
        return v * v;
    }
}
