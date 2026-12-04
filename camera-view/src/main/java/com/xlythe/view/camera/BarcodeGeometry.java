package com.xlythe.view.camera;

import android.graphics.Path;

import androidx.annotation.NonNull;

import java.nio.ByteBuffer;

/**
 * The geometry of the barcode highlight: where a code's corners are in the camera's own frame,
 * how its pixels are cut out square, how it lifts from the scene to the card, and its brackets.
 *
 * <p>A code's corners are always four points, x then y, in order round the code from its own top
 * left: top left, top right, bottom right, bottom left, as the scanner reports them.</p>
 */
final class BarcodeGeometry {
    /** How far past its corners a code's highlight reaches, against its size: its quiet zone. */
    static final float PAD = 0.08f;
    /** The fewest pixels along the longer side of a lifted code. */
    static final int MIN_LIFT = 16;
    /** The most pixels along the longer side of a lifted code. */
    static final int MAX_LIFT = 512;
    /** How many points each of a code's four brackets is drawn through. */
    static final int BRACKET_POINTS = 11;

    /** A corner of the unit square, centred on the origin, for each corner of a code. */
    private static final float[] UNIT = {-0.5f, -0.5f, 0.5f, -0.5f, 0.5f, 0.5f, -0.5f, 0.5f};

    private BarcodeGeometry() {}

    /**
     * Turns points in a frame made upright back into the frame as the camera wrote it.
     *
     * @param points x then y, changed in place
     * @param rawWidth the frame's width as written
     * @param rawHeight the frame's height as written
     * @param rotation the clockwise turn that makes the frame upright: 0, 90, 180 or 270
     */
    static void uprightToRaw(@NonNull float[] points, int count, int rawWidth, int rawHeight,
            int rotation) {
        for (int i = 0; i < count; i++) {
            float u = points[i * 2];
            float v = points[i * 2 + 1];
            float x;
            float y;
            switch (TransformMath.within360(rotation)) {
                case 90:
                    x = v;
                    y = rawHeight - u;
                    break;
                case 180:
                    x = rawWidth - u;
                    y = rawHeight - v;
                    break;
                case 270:
                    x = rawWidth - v;
                    y = u;
                    break;
                default:
                    x = u;
                    y = v;
                    break;
            }
            points[i * 2] = x;
            points[i * 2 + 1] = y;
        }
    }

    /** Pushes a code's corners out from its middle by {@code amount} of its size on each side. */
    static void pad(@NonNull float[] quad, float amount) {
        float cx = (quad[0] + quad[2] + quad[4] + quad[6]) / 4f;
        float cy = (quad[1] + quad[3] + quad[5] + quad[7]) / 4f;
        float grow = 1f + 2f * amount;
        for (int i = 0; i < 4; i++) {
            quad[i * 2] = cx + (quad[i * 2] - cx) * grow;
            quad[i * 2 + 1] = cy + (quad[i * 2 + 1] - cy) * grow;
        }
    }

    /** How wide a code is along its own top and bottom, on average. */
    static float width(@NonNull float[] quad) {
        return (distance(quad, 0, 1) + distance(quad, 3, 2)) / 2f;
    }

    /** How tall a code is along its own sides, on average. */
    static float height(@NonNull float[] quad) {
        return (distance(quad, 0, 3) + distance(quad, 1, 2)) / 2f;
    }

    /**
     * The size of a code's lifted pixels: about a pixel of the frame to each, its longer side
     * between {@link #MIN_LIFT} and {@link #MAX_LIFT}.
     *
     * @return the width and height
     */
    @NonNull
    static int[] liftSize(float width, float height) {
        float longer = Math.max(width, height);
        if (longer <= 0f) {
            return new int[] {MIN_LIFT, MIN_LIFT};
        }
        float scale = Math.max(MIN_LIFT, Math.min(MAX_LIFT, longer)) / longer;
        return new int[] {
                Math.max(1, Math.round(width * scale)), Math.max(1, Math.round(height * scale))};
    }

    /**
     * The projective map from the unit square onto a code's corners: (0, 0) to its top left,
     * (1, 0) to its top right, (1, 1) to its bottom right and (0, 1) to its bottom left.
     *
     * @param out a, b, c, d, e, f, g, h, where a point (u, v) lands at
     *     ((a u + b v + c) / w, (d u + e v + f) / w) with w = g u + h v + 1
     */
    static void squareToQuad(@NonNull float[] quad, @NonNull double[] out) {
        double x0 = quad[0];
        double y0 = quad[1];
        double x1 = quad[2];
        double y1 = quad[3];
        double x2 = quad[4];
        double y2 = quad[5];
        double x3 = quad[6];
        double y3 = quad[7];
        double sx = x0 - x1 + x2 - x3;
        double sy = y0 - y1 + y2 - y3;
        double g = 0;
        double h = 0;
        double dx1 = x1 - x2;
        double dx2 = x3 - x2;
        double dy1 = y1 - y2;
        double dy2 = y3 - y2;
        double den = dx1 * dy2 - dx2 * dy1;
        if ((Math.abs(sx) > 1e-9 || Math.abs(sy) > 1e-9) && Math.abs(den) > 1e-12) {
            g = (sx * dy2 - dx2 * sy) / den;
            h = (dx1 * sy - sx * dy1) / den;
        }
        out[0] = x1 - x0 + g * x1;
        out[1] = x3 - x0 + h * x3;
        out[2] = x0;
        out[3] = y1 - y0 + g * y1;
        out[4] = y3 - y0 + h * y3;
        out[5] = y0;
        out[6] = g;
        out[7] = h;
    }

    /** Where a point of the unit square lands under {@link #squareToQuad}'s map, into out. */
    static void map(@NonNull double[] m, float u, float v, @NonNull float[] out, int at) {
        double w = m[6] * u + m[7] * v + 1;
        out[at] = (float) ((m[0] * u + m[1] * v + m[2]) / w);
        out[at + 1] = (float) ((m[3] * u + m[4] * v + m[5]) / w);
    }

    /**
     * Cuts a code out of a YUV 4:2:0 frame and squares it up: each pixel of the result is the
     * frame's nearest pixel under the code's corners, so nothing is smoothed.
     *
     * @param quad the code's corners in the frame as written
     * @param out the result, ARGB, {@code outWidth} by {@code outHeight}, the code's top left
     *     first
     */
    static void cut(@NonNull ByteBuffer y, int yRowStride, int yPixelStride,
            @NonNull ByteBuffer u, @NonNull ByteBuffer v, int uvRowStride, int uvPixelStride,
            int width, int height, @NonNull float[] quad, int outWidth, int outHeight,
            @NonNull int[] out) {
        double[] m = new double[8];
        squareToQuad(quad, m);
        for (int row = 0; row < outHeight; row++) {
            double sv = (row + 0.5) / outHeight;
            for (int column = 0; column < outWidth; column++) {
                double su = (column + 0.5) / outWidth;
                double w = m[6] * su + m[7] * sv + 1;
                int x = clamp((int) Math.floor((m[0] * su + m[1] * sv + m[2]) / w), width);
                int yy = clamp((int) Math.floor((m[3] * su + m[4] * sv + m[5]) / w), height);
                int luma = y.get(yy * yRowStride + x * yPixelStride) & 0xFF;
                int chroma = (yy / 2) * uvRowStride + (x / 2) * uvPixelStride;
                int cb = (u.get(chroma) & 0xFF) - 128;
                int cr = (v.get(chroma) & 0xFF) - 128;
                // BT.601 at full range, which is what a camera's YUV is.
                int r = luma + ((91881 * cr) >> 16);
                int g = luma - ((22554 * cb + 46802 * cr) >> 16);
                int b = luma + ((116130 * cb) >> 16);
                out[row * outWidth + column] = 0xFF000000 | (channel(r) << 16)
                        | (channel(g) << 8) | channel(b);
            }
        }
    }

    /**
     * Where a code's corners are on its way from the scene to the card. It turns, grows and
     * moves as one, while how the scene skewed it fades out; a mirrored preview flips it round
     * on the way, so the card shows the code as printed.
     *
     * @param scene its corners in the view, where it sits in the picture
     * @param lift how far lifted: 0 in the scene, 1 on the card, a spring's swing past either
     *     allowed
     * @param cardX the card's middle, across
     * @param cardY the card's middle, down
     * @param out its corners, in the view
     */
    static void lift(@NonNull float[] scene, float lift, float cardX, float cardY,
            float cardWidth, float cardHeight, @NonNull float[] out) {
        float cx = (scene[0] + scene[2] + scene[4] + scene[6]) / 4f;
        float cy = (scene[1] + scene[3] + scene[5] + scene[7]) / 4f;
        // Along the code's own top, and down its own side.
        float ax = (scene[2] - scene[0] + scene[4] - scene[6]) / 2f;
        float ay = (scene[3] - scene[1] + scene[5] - scene[7]) / 2f;
        float bx = (scene[6] - scene[0] + scene[4] - scene[2]) / 2f;
        float by = (scene[7] - scene[1] + scene[5] - scene[3]) / 2f;
        float flip = isMirrored(scene) ? -1f : 1f;
        double fromAcross = Math.atan2(flip * ay, flip * ax);
        double fromDown = Math.atan2(-bx, by);
        double angle = fromAcross + wrap(fromDown - fromAcross) / 2;
        float width = (float) Math.hypot(ax, ay);
        float height = (float) Math.hypot(bx, by);

        float t = lift;
        float settle = Math.max(0f, 1f - t);
        double turn = angle + wrap(-angle) * t;
        float mirror = flip + (1f - flip) * t;
        float w = width + (cardWidth - width) * t;
        float h = height + (cardHeight - height) * t;
        float x = cx + (cardX - cx) * t;
        float y = cy + (cardY - cy) * t;
        float cos = (float) Math.cos(turn);
        float sin = (float) Math.sin(turn);
        float cos0 = (float) Math.cos(angle);
        float sin0 = (float) Math.sin(angle);
        for (int i = 0; i < 4; i++) {
            float ux = UNIT[i * 2];
            float uy = UNIT[i * 2 + 1];
            // How far the scene's corner is from a true rectangle, which fades as it lifts.
            float px = flip * width * ux;
            float py = height * uy;
            float restX = scene[i * 2] - (cx + cos0 * px - sin0 * py);
            float restY = scene[i * 2 + 1] - (cy + sin0 * px + cos0 * py);
            float qx = mirror * w * ux;
            float qy = h * uy;
            out[i * 2] = x + cos * qx - sin * qy + restX * settle;
            out[i * 2 + 1] = y + sin * qx + cos * qy + restY * settle;
        }
    }

    /** Whether a code's corners run anticlockwise on screen, as in a mirrored picture. */
    static boolean isMirrored(@NonNull float[] quad) {
        float area = 0f;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            area += quad[i * 2] * quad[j * 2 + 1] - quad[j * 2] * quad[i * 2 + 1];
        }
        return area < 0f;
    }

    /** How far a point is outside a code's corners, or 0 inside them. */
    static float distanceOutside(@NonNull float[] quad, float x, float y) {
        boolean mirrored = isMirrored(quad);
        boolean inside = true;
        float nearest = Float.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            float ax = quad[i * 2];
            float ay = quad[i * 2 + 1];
            float ex = quad[j * 2] - ax;
            float ey = quad[j * 2 + 1] - ay;
            float cross = ex * (y - ay) - ey * (x - ax);
            if (mirrored ? cross > 0 : cross < 0) {
                inside = false;
            }
            float length = ex * ex + ey * ey;
            float along = length <= 0f ? 0f
                    : Math.max(0f, Math.min(1f, ((x - ax) * ex + (y - ay) * ey) / length));
            nearest = Math.min(nearest,
                    (float) Math.hypot(x - (ax + ex * along), y - (ay + ey * along)));
        }
        return inside ? 0f : nearest;
    }

    /**
     * Lays out a code's four brackets as runs of points, one per corner: an arm back along the
     * side before it, a rounded bend, and an arm on along the side after it. At {@code arms} of
     * 0.5 and no clamp, neighbouring arms meet, and the brackets are the whole outline.
     *
     * @param arms how far along its side each arm reaches, against the side
     * @param minArm the shortest an arm may be, in pixels, at a clamp of 1
     * @param maxArm the longest an arm may be, in pixels, at a clamp of 1
     * @param clamp how much the arms are held between {@code minArm} and {@code maxArm}
     * @param radius the bend's radius, in pixels
     * @param out the points, x then y, from point {@code offset}
     * @return how many points were laid out: four runs of {@link #BRACKET_POINTS}
     */
    static int brackets(@NonNull float[] quad, float arms, float minArm, float maxArm,
            float clamp, float radius, @NonNull float[] out, int offset) {
        for (int corner = 0; corner < 4; corner++) {
            int before = (corner + 3) % 4;
            int after = (corner + 1) % 4;
            float px = quad[corner * 2];
            float py = quad[corner * 2 + 1];
            float bx = quad[before * 2] - px;
            float by = quad[before * 2 + 1] - py;
            float ax = quad[after * 2] - px;
            float ay = quad[after * 2 + 1] - py;
            float backLength = (float) Math.hypot(bx, by);
            float onLength = (float) Math.hypot(ax, ay);
            float back = arm(backLength, arms, minArm, maxArm, clamp);
            float on = arm(onLength, arms, minArm, maxArm, clamp);
            float bend = Math.min(radius, Math.min(back, on) * 0.9f);
            float backX = backLength > 0f ? bx / backLength : 0f;
            float backY = backLength > 0f ? by / backLength : 0f;
            float onX = onLength > 0f ? ax / onLength : 0f;
            float onY = onLength > 0f ? ay / onLength : 0f;
            int at = (offset + corner * BRACKET_POINTS) * 2;
            // Back along the side before, in to the bend.
            for (int k = 0; k < 3; k++) {
                float d = back + (bend - back) * k / 3f;
                out[at++] = px + backX * d;
                out[at++] = py + backY * d;
            }
            // Round the bend, the corner pulling it as a quadratic curve does.
            for (int k = 0; k <= 4; k++) {
                float s = k / 4f;
                float startX = px + backX * bend;
                float startY = py + backY * bend;
                float endX = px + onX * bend;
                float endY = py + onY * bend;
                float r = 1f - s;
                out[at++] = r * r * startX + 2 * r * s * px + s * s * endX;
                out[at++] = r * r * startY + 2 * r * s * py + s * s * endY;
            }
            // On along the side after.
            for (int k = 1; k <= 3; k++) {
                float d = bend + (on - bend) * k / 3f;
                out[at++] = px + onX * d;
                out[at++] = py + onY * d;
            }
        }
        return 4 * BRACKET_POINTS;
    }

    /** A code's corners as a closed shape with rounded corners, for its pixels to fill. */
    static void roundedQuad(@NonNull Path path, @NonNull float[] quad, float radius) {
        path.rewind();
        for (int corner = 0; corner < 4; corner++) {
            int before = (corner + 3) % 4;
            int after = (corner + 1) % 4;
            float px = quad[corner * 2];
            float py = quad[corner * 2 + 1];
            float backLength = distance(quad, corner, before);
            float onLength = distance(quad, corner, after);
            float bend = Math.min(radius, Math.min(backLength, onLength) * 0.45f);
            float startX = backLength > 0f
                    ? px + (quad[before * 2] - px) / backLength * bend : px;
            float startY = backLength > 0f
                    ? py + (quad[before * 2 + 1] - py) / backLength * bend : py;
            float endX = onLength > 0f ? px + (quad[after * 2] - px) / onLength * bend : px;
            float endY = onLength > 0f ? py + (quad[after * 2 + 1] - py) / onLength * bend : py;
            if (corner == 0) {
                path.moveTo(startX, startY);
            } else {
                path.lineTo(startX, startY);
            }
            path.quadTo(px, py, endX, endY);
        }
        path.close();
    }

    /** How long a bracket's arm is on a side this long. */
    private static float arm(float side, float arms, float minArm, float maxArm, float clamp) {
        float free = side * arms;
        float held = Math.max(Math.min(minArm, side * 0.5f),
                Math.min(Math.min(maxArm, side * 0.5f), free));
        return held + (free - held) * (1f - clamp);
    }

    private static float distance(@NonNull float[] quad, int a, int b) {
        return (float) Math.hypot(quad[b * 2] - quad[a * 2], quad[b * 2 + 1] - quad[a * 2 + 1]);
    }

    /** An angle brought within half a turn either way. */
    private static double wrap(double radians) {
        double turn = Math.PI * 2;
        double wrapped = radians % turn;
        if (wrapped > Math.PI) {
            wrapped -= turn;
        } else if (wrapped <= -Math.PI) {
            wrapped += turn;
        }
        return wrapped;
    }

    private static int clamp(int value, int size) {
        return Math.max(0, Math.min(size - 1, value));
    }

    private static int channel(int value) {
        return Math.max(0, Math.min(255, value));
    }
}
