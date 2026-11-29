package com.xlythe.view.camera.edit;

import android.graphics.Bitmap;
import android.graphics.Color;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

/**
 * Cleans a photographed page up as a scanner would: the light falling across the paper is
 * measured and divided out, so shadows and a warm lamp leave it white, and then the ink is
 * darkened against it.
 *
 * <p>The paper's light is read from a coarse grid of the picture: in each cell the brightest
 * pixels, which on a page are paper rather than ink, then spread to its neighbours so a block of
 * ink takes the paper round it. Each pixel is divided by that light, smoothly interpolated,
 * channel by channel, which also takes out a tint.</p>
 */
final class DocumentCleanup {
    /** How many cells the grid has along the picture's longer side. */
    @VisibleForTesting
    static final int GRID = 32;

    /** What share of a cell's brightest pixels count as its paper. */
    private static final float PAPER_SHARE = 0.1f;

    /** Divided by the paper, values below this are ink at full black. */
    private static final float INK = 0.25f;

    /** Divided by the paper, values above this are paper at full white. */
    private static final float PAPER = 0.85f;

    private DocumentCleanup() {}

    /** Cleans a picture up in place. It must be mutable. */
    @WorkerThread
    static void apply(@NonNull Bitmap bitmap) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        float[][] paper = paper(bitmap);
        int columns = paper[0].length / 3;
        int rows = paper.length;
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            bitmap.getPixels(row, 0, width, 0, y, width, 1);
            float gy = Math.max(0, Math.min(rows - 1, (y + 0.5f) * rows / height - 0.5f));
            int y0 = (int) gy;
            int y1 = Math.min(rows - 1, y0 + 1);
            float fy = gy - y0;
            for (int x = 0; x < width; x++) {
                float gx = Math.max(0,
                        Math.min(columns - 1, (x + 0.5f) * columns / width - 0.5f));
                int x0 = (int) gx;
                int x1 = Math.min(columns - 1, x0 + 1);
                float fx = gx - x0;
                int color = row[x];
                int red = tone(Color.red(color) / light(paper, y0, y1, fy, x0, x1, fx, 0));
                int green = tone(Color.green(color) / light(paper, y0, y1, fy, x0, x1, fx, 1));
                int blue = tone(Color.blue(color) / light(paper, y0, y1, fy, x0, x1, fx, 2));
                row[x] = Color.argb(Color.alpha(color), red, green, blue);
            }
            bitmap.setPixels(row, 0, width, 0, y, width, 1);
        }
    }

    /**
     * The paper's light in each cell of the grid, as {red, green, blue} per column, each the
     * mean of the cell's brightest pixels, taking the brighter of its neighbours' where ink
     * fills a cell.
     */
    @NonNull
    @VisibleForTesting
    static float[][] paper(@NonNull Bitmap bitmap) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int columns = width >= height ? GRID
                : Math.max(1, Math.round(GRID * width / (float) height));
        int rows = height >= width ? GRID
                : Math.max(1, Math.round(GRID * height / (float) width));
        columns = Math.min(columns, width);
        rows = Math.min(rows, height);
        float[][] paper = new float[rows][columns * 3];
        int[] cell = new int[0];
        for (int r = 0; r < rows; r++) {
            int top = r * height / rows;
            int bottom = (r + 1) * height / rows;
            for (int c = 0; c < columns; c++) {
                int left = c * width / columns;
                int right = (c + 1) * width / columns;
                int count = (right - left) * (bottom - top);
                if (cell.length < count) {
                    cell = new int[count];
                }
                bitmap.getPixels(cell, 0, right - left, left, top, right - left, bottom - top);
                brightest(cell, count, paper[r], c * 3);
            }
        }
        // A cell all ink reads dark; its neighbours' paper is the better guess. Two passes of
        // the brighter of each cell and its neighbours carry paper over a block of ink.
        for (int pass = 0; pass < 2; pass++) {
            float[][] spread = new float[rows][columns * 3];
            for (int r = 0; r < rows; r++) {
                for (int c = 0; c < columns; c++) {
                    float best = -1;
                    int bestR = r;
                    int bestC = c;
                    for (int dr = -1; dr <= 1; dr++) {
                        for (int dc = -1; dc <= 1; dc++) {
                            int nr = r + dr;
                            int nc = c + dc;
                            if (nr < 0 || nc < 0 || nr >= rows || nc >= columns) {
                                continue;
                            }
                            float lum = paper[nr][nc * 3] + paper[nr][nc * 3 + 1]
                                    + paper[nr][nc * 3 + 2];
                            if (lum > best) {
                                best = lum;
                                bestR = nr;
                                bestC = nc;
                            }
                        }
                    }
                    float own = paper[r][c * 3] + paper[r][c * 3 + 1] + paper[r][c * 3 + 2];
                    // Only a cell much darker than its brightest neighbour is taken as ink.
                    boolean ink = own < best * 0.7f;
                    for (int k = 0; k < 3; k++) {
                        spread[r][c * 3 + k] = ink ? paper[bestR][bestC * 3 + k]
                                : paper[r][c * 3 + k];
                    }
                }
            }
            paper = spread;
        }
        return paper;
    }

    /** Writes the mean colour of the brightest pixels among the first count into out. */
    private static void brightest(@NonNull int[] pixels, int count, @NonNull float[] out,
            int at) {
        int[] histogram = new int[766];
        for (int i = 0; i < count; i++) {
            int color = pixels[i];
            histogram[Color.red(color) + Color.green(color) + Color.blue(color)]++;
        }
        int wanted = Math.max(1, Math.round(count * PAPER_SHARE));
        int threshold = 765;
        for (int seen = 0; threshold > 0; threshold--) {
            seen += histogram[threshold];
            if (seen >= wanted) {
                break;
            }
        }
        double red = 0;
        double green = 0;
        double blue = 0;
        int taken = 0;
        for (int i = 0; i < count; i++) {
            int color = pixels[i];
            if (Color.red(color) + Color.green(color) + Color.blue(color) >= threshold) {
                red += Color.red(color);
                green += Color.green(color);
                blue += Color.blue(color);
                taken++;
            }
        }
        out[at] = (float) (red / taken);
        out[at + 1] = (float) (green / taken);
        out[at + 2] = (float) (blue / taken);
    }

    /** A value divided by the paper's light, as a channel: ink black, paper white. */
    @VisibleForTesting
    static int tone(float lit) {
        float value = (lit - INK) / (PAPER - INK);
        value = Math.max(0f, Math.min(1f, value));
        // A gentle S, so strokes keep their edges rather than turning to blocks.
        value = value * value * (3 - 2 * value);
        return Math.round(value * 255);
    }

    /** The paper's light in a channel at a point between four cells of the grid. */
    private static float light(@NonNull float[][] paper, int y0, int y1, float fy, int x0, int x1,
            float fx, int channel) {
        float light = lerp(lerp(paper[y0][x0 * 3 + channel], paper[y0][x1 * 3 + channel], fx),
                lerp(paper[y1][x0 * 3 + channel], paper[y1][x1 * 3 + channel], fx), fy);
        return Math.max(1f, light);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }
}
