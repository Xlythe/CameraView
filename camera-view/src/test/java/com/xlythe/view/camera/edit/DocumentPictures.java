package com.xlythe.view.camera.edit;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;

import java.util.Random;

/** Pictures of pages, cards and screenshots, made as a camera or a phone would show them. */
final class DocumentPictures {
    /** The page's mark at its top left. */
    static final int MARK_TOP_LEFT = Color.RED;
    /** The page's mark at its bottom right. */
    static final int MARK_BOTTOM_RIGHT = Color.BLUE;

    private DocumentPictures() {}

    /**
     * A page: white paper with rows of dark text, a red square at its top left and a blue one
     * at its bottom right, so a turn or a mirror shows.
     */
    static Bitmap page(int width, int height) {
        Bitmap page = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(page);
        canvas.drawColor(Color.WHITE);
        Paint ink = paint(0xFF202020);
        float margin = width * 0.1f;
        float line = height / 24f;
        Random random = new Random(7);
        for (float y = height * 0.2f; y < height * 0.8f; y += line * 1.6f) {
            float x = margin;
            while (x < width - margin) {
                float word = line * (1 + random.nextInt(4));
                canvas.drawRect(x, y, Math.min(width - margin, x + word), y + line * 0.6f, ink);
                x += word + line * 0.6f;
            }
        }
        float mark = width * 0.12f;
        canvas.drawRect(margin * 0.4f, margin * 0.4f, margin * 0.4f + mark, margin * 0.4f + mark,
                paint(MARK_TOP_LEFT));
        canvas.drawRect(width - margin * 0.4f - mark, height - margin * 0.4f - mark,
                width - margin * 0.4f, height - margin * 0.4f, paint(MARK_BOTTOM_RIGHT));
        return page;
    }

    /**
     * A photograph of something lying on a dark, grainy table, its corners at fractions of the
     * picture, clockwise from the top left.
     */
    static Bitmap photographed(Bitmap thing, int width, int height, float[] corners) {
        Bitmap photo = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(photo);
        canvas.drawColor(0xFF3A2A20);
        Random random = new Random(11);
        Paint grain = new Paint();
        for (int i = 0; i < width * height / 40; i++) {
            int shade = 0x30 + random.nextInt(0x28);
            grain.setColor(Color.rgb(shade + 8, shade, shade - 6));
            float x = random.nextInt(width);
            float y = random.nextInt(height);
            canvas.drawRect(x, y, x + 2, y + 2, grain);
        }
        Matrix matrix = new Matrix();
        float[] to = Perspective.toPixels(corners, width, height);
        matrix.setPolyToPoly(new float[] {0, 0, thing.getWidth(), 0, thing.getWidth(),
                thing.getHeight(), 0, thing.getHeight()}, 0, to, 0, 4);
        canvas.drawBitmap(thing, matrix, new Paint(Paint.FILTER_BITMAP_FLAG));
        return photo;
    }

    /** A page with a shadow across it, darkest at its right, and a warm cast. */
    static Bitmap shadowed(Bitmap page) {
        Bitmap shadowed = page.copy(Bitmap.Config.ARGB_8888, true);
        int width = shadowed.getWidth();
        int[] row = new int[width];
        for (int y = 0; y < shadowed.getHeight(); y++) {
            shadowed.getPixels(row, 0, width, 0, y, width, 1);
            for (int x = 0; x < width; x++) {
                float light = 1f - 0.55f * x / width;
                int c = row[x];
                row[x] = Color.rgb(Math.round(Color.red(c) * light),
                        Math.round(Color.green(c) * light * 0.93f),
                        Math.round(Color.blue(c) * light * 0.8f));
            }
            shadowed.setPixels(row, 0, width, 0, y, width, 1);
        }
        return shadowed;
    }

    /**
     * A phone screenshot: a dark status bar with white icons and a clock, a busy page of
     * content, and a navigation bar with three buttons.
     *
     * @return the screenshot; the bars end at {@code statusBar} and begin at
     *     {@code height - navigationBar}
     */
    static Bitmap screenshot(int width, int height, int statusBar, int navigationBar) {
        Bitmap shot = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(shot);
        canvas.drawColor(0xFFF5F5F5);
        Random random = new Random(3);
        for (int i = 0; i < 40; i++) {
            Paint paint = paint(Color.rgb(random.nextInt(256), random.nextInt(256),
                    random.nextInt(256)));
            float x = random.nextInt(width);
            float y = statusBar + random.nextInt(height - statusBar - navigationBar);
            canvas.drawRect(x, y, x + width / 4f, y + height / 30f, paint);
        }
        canvas.drawRect(0, 0, width, statusBar, paint(0xFF1A237E));
        Paint icon = paint(Color.WHITE);
        canvas.drawRect(width * 0.05f, statusBar * 0.3f, width * 0.15f, statusBar * 0.7f, icon);
        canvas.drawRect(width * 0.8f, statusBar * 0.3f, width * 0.84f, statusBar * 0.7f, icon);
        canvas.drawRect(width * 0.88f, statusBar * 0.3f, width * 0.95f, statusBar * 0.7f, icon);
        canvas.drawRect(0, height - navigationBar, width, height, paint(0xFF000000));
        for (int i = 1; i <= 3; i++) {
            float x = width * i / 4f;
            canvas.drawCircle(x, height - navigationBar / 2f, navigationBar * 0.25f, icon);
        }
        return shot;
    }

    /** A photograph of a sky over fields: no bars, though its top is all blue. */
    static Bitmap landscape(int width, int height) {
        Bitmap photo = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        int[] row = new int[width];
        Random random = new Random(5);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (y < height * 0.55f) {
                    int blue = 255 - 90 * y / height;
                    row[x] = Color.rgb(90 + 60 * y / height, 150 + 40 * y / height, blue);
                } else {
                    int g = 90 + random.nextInt(70);
                    row[x] = Color.rgb(g / 2, g, g / 3);
                }
            }
            photo.setPixels(row, 0, width, 0, y, width, 1);
        }
        return photo;
    }

    /**
     * Where a camera of a focal length, in pixels, pointing at the middle of a picture of a size,
     * sees the corners of a rectangle of a size tilted toward it, as fractions clockwise from the
     * top left.
     */
    static float[] project(double rectWidth, double rectHeight, double distance, double tiltX,
            double tiltY, double turn, double focal, int width, int height) {
        double[][] world = {
            {-rectWidth / 2, -rectHeight / 2}, {rectWidth / 2, -rectHeight / 2},
            {rectWidth / 2, rectHeight / 2}, {-rectWidth / 2, rectHeight / 2},
        };
        double cx = Math.cos(tiltX);
        double sx = Math.sin(tiltX);
        double cy = Math.cos(tiltY);
        double sy = Math.sin(tiltY);
        double cz = Math.cos(turn);
        double sz = Math.sin(turn);
        float[] corners = new float[8];
        for (int i = 0; i < 4; i++) {
            double x = world[i][0] * cz - world[i][1] * sz;
            double y = world[i][0] * sz + world[i][1] * cz;
            double z = 0;
            // Tilted back about x, then about y.
            double y1 = y * cx - z * sx;
            double z1 = y * sx + z * cx;
            double x2 = x * cy + z1 * sy;
            double z2 = -x * sy + z1 * cy;
            double depth = distance + z2;
            corners[i * 2] = (float) ((focal * x2 / depth + width / 2.0) / width);
            corners[i * 2 + 1] = (float) ((focal * y1 / depth + height / 2.0) / height);
        }
        return corners;
    }

    private static Paint paint(int color) {
        Paint paint = new Paint();
        paint.setColor(color);
        return paint;
    }
}
