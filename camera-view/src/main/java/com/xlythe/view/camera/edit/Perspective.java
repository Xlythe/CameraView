package com.xlythe.view.camera.edit;

import android.graphics.Matrix;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

/**
 * Squares up a rectangle photographed at an angle: from the four corners it shows in a picture,
 * the proportions it really has, and the warp that turns those corners into a rectangle of them.
 *
 * <p>The proportions come from the corners' perspective, as Zhang and He's whiteboard scanner
 * finds them: four corners seen leaning two ways fix the camera's focal length, taking the
 * picture's middle as where the lens points, and with it the rectangle's true shape. Seen
 * leaning one way only, they cannot fix it, and a phone's usual lens is taken instead, as wide
 * as {@link #FOCAL_LENGTH} of the picture's longer side. Proportions close to a page's or a
 * card's are taken to be that page or card.</p>
 */
final class Perspective {
    /** The picture's own corners, as fractions, which leave its perspective as it is. */
    static final float[] WHOLE = {0, 0, 1, 0, 1, 1, 0, 1};

    /** Width over height of the things photographed most often squared up: A4, Letter, a card. */
    @VisibleForTesting
    static final float[] KNOWN_PROPORTIONS = {
        210f / 297f, 297f / 210f, 8.5f / 11f, 11f / 8.5f, 85.6f / 54f, 54f / 85.6f,
    };

    /** How close, as a share, proportions must be to a known one to be taken as it. */
    private static final float KNOWN_TOLERANCE = 0.025f;

    /**
     * The focal length taken when the corners cannot fix it, as a share of the picture's longer
     * side: a phone's main camera, about 26 mm as a 35 mm camera counts.
     */
    @VisibleForTesting
    static final double FOCAL_LENGTH = 0.75;

    /** The least and most focal length believed, as shares of the picture's longer side. */
    private static final double MIN_FOCAL = 0.2;
    private static final double MAX_FOCAL = 5;

    /** Below this, a vanishing point is taken to be at infinity: those sides are parallel. */
    private static final double EPSILON = 1e-6;

    private Perspective() {}

    /**
     * Whether corners, as fractions, make a perspective: eight fractions of the picture making
     * a convex shape, clockwise from the top left, that is not too thin to square up.
     */
    @AnyThread
    static boolean isValid(@NonNull float[] corners) {
        if (corners.length != 8) {
            return false;
        }
        for (float value : corners) {
            if (!(value >= 0f && value <= 1f)) {
                return false;
            }
        }
        double area = 0;
        for (int i = 0; i < 4; i++) {
            int a = i * 2;
            int b = ((i + 1) % 4) * 2;
            int c = ((i + 2) % 4) * 2;
            double cross = (corners[b] - corners[a]) * (corners[c + 1] - corners[b + 1])
                    - (corners[b + 1] - corners[a + 1]) * (corners[c] - corners[b]);
            if (cross <= 0) {
                return false;
            }
            area += corners[a] * corners[b + 1] - corners[b] * corners[a + 1];
        }
        return area / 2 > 1e-4;
    }

    /**
     * The size, in pixels, of the rectangle the corners show, at about the resolution the
     * picture shows it: as long on each side as the longer of the two sides the picture shows.
     *
     * @param corners the corners, in pixels of the picture: top left, top right, bottom right,
     *     bottom left
     * @param width the picture's width
     * @param height the picture's height
     * @return {width, height}
     */
    @AnyThread
    @NonNull
    static int[] outputSize(@NonNull float[] corners, float width, float height) {
        double aspect = knownOr(proportions(corners, width, height));
        double across = Math.max(distance(corners, 0, 1), distance(corners, 3, 2));
        double down = Math.max(distance(corners, 0, 3), distance(corners, 1, 2));
        double outWidth = down * aspect;
        double outHeight = down;
        if (outWidth < across) {
            outWidth = across;
            outHeight = across / aspect;
        }
        return new int[] {
            (int) Math.max(1, Math.round(outWidth)), (int) Math.max(1, Math.round(outHeight))
        };
    }

    /**
     * Maps the picture so the corners land on the corners of a rectangle of a size.
     *
     * @param corners the corners, in pixels of the picture, clockwise from the top left
     */
    @AnyThread
    @NonNull
    static Matrix toRectangle(@NonNull float[] corners, float width, float height) {
        Matrix matrix = new Matrix();
        matrix.setPolyToPoly(corners, 0, new float[] {0, 0, width, 0, width, height, 0, height},
                0, 4);
        return matrix;
    }

    /** Fractions of a picture as its pixels. */
    @AnyThread
    @NonNull
    static float[] toPixels(@NonNull float[] fractions, float width, float height) {
        float[] pixels = new float[8];
        for (int i = 0; i < 8; i += 2) {
            pixels[i] = fractions[i] * width;
            pixels[i + 1] = fractions[i + 1] * height;
        }
        return pixels;
    }

    /**
     * Width over height of the rectangle the corners show, read from their perspective.
     *
     * @param corners the corners, in pixels, clockwise from the top left
     * @param width the picture's width, whose middle the lens is taken to point at
     * @param height the picture's height
     */
    @VisibleForTesting
    static double proportions(@NonNull float[] corners, float width, float height) {
        // Zhang and He name the corners m1 to m4 with m1, m2 along the top and m3 below m1.
        double[] m1 = {corners[0], corners[1], 1};
        double[] m2 = {corners[2], corners[3], 1};
        double[] m4 = {corners[4], corners[5], 1};
        double[] m3 = {corners[6], corners[7], 1};
        double[] m1m4 = cross(m1, m4);
        double k2 = dot(m1m4, m3) / dot(cross(m2, m4), m3);
        double k3 = dot(m1m4, m2) / dot(cross(m3, m4), m2);
        double[] n2 = {k2 * m2[0] - m1[0], k2 * m2[1] - m1[1], k2 - 1};
        double[] n3 = {k3 * m3[0] - m1[0], k3 * m3[1] - m1[1], k3 - 1};
        double u0 = width / 2.0;
        double v0 = height / 2.0;
        double longer = Math.max(width, height);
        double focal2 = Double.NaN;
        if (Math.abs(n2[2]) > EPSILON && Math.abs(n3[2]) > EPSILON) {
            focal2 = -((n2[0] * n3[0] - (n2[0] * n3[2] + n2[2] * n3[0]) * u0
                    + n2[2] * n3[2] * u0 * u0)
                    + (n2[1] * n3[1] - (n2[1] * n3[2] + n2[2] * n3[1]) * v0
                    + n2[2] * n3[2] * v0 * v0)) / (n2[2] * n3[2]);
        }
        if (!(focal2 >= MIN_FOCAL * MIN_FOCAL * longer * longer
                && focal2 <= MAX_FOCAL * MAX_FOCAL * longer * longer)) {
            focal2 = FOCAL_LENGTH * FOCAL_LENGTH * longer * longer;
        }
        double ratio = Math.sqrt(normThroughLens(n2, u0, v0, focal2)
                / normThroughLens(n3, u0, v0, focal2));
        return Double.isNaN(ratio) || Double.isInfinite(ratio) || ratio <= 0
                ? fallback(corners) : ratio;
    }

    /** n's squared length once the lens is taken out: |A^-1 n|^2. */
    private static double normThroughLens(@NonNull double[] n, double u0, double v0,
            double focal2) {
        double x = n[0] - u0 * n[2];
        double y = n[1] - v0 * n[2];
        return (x * x + y * y) / focal2 + n[2] * n[2];
    }

    /** The proportions of the sides themselves, for a shape whose perspective cannot be read. */
    private static double fallback(@NonNull float[] corners) {
        double across = (distance(corners, 0, 1) + distance(corners, 3, 2)) / 2;
        double down = (distance(corners, 0, 3) + distance(corners, 1, 2)) / 2;
        return down > 0 ? across / down : 1;
    }

    /** Proportions taken as a page's or a card's when they are close to one. */
    @VisibleForTesting
    static double knownOr(double aspect) {
        for (float known : KNOWN_PROPORTIONS) {
            if (Math.abs(aspect - known) / known < KNOWN_TOLERANCE) {
                return known;
            }
        }
        return aspect;
    }

    private static double distance(@NonNull float[] corners, int a, int b) {
        return Math.hypot(corners[b * 2] - corners[a * 2],
                corners[b * 2 + 1] - corners[a * 2 + 1]);
    }

    @NonNull
    private static double[] cross(@NonNull double[] a, @NonNull double[] b) {
        return new double[] {
            a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]
        };
    }

    private static double dot(@NonNull double[] a, @NonNull double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }
}
