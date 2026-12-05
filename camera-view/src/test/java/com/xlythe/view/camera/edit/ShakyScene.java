package com.xlythe.view.camera.edit;

import androidx.annotation.NonNull;

import java.util.Random;

/**
 * A made-up scene of soft spots of light and shade on a gradient, drawn as a camera that moves by
 * known similarities would see it, so a test knows exactly how each frame moved. The scene is
 * drawn at twice the frames' size and sampled smoothly, so no frame aliases.
 */
final class ShakyScene {
    /** How many times larger than a frame the scene is drawn. */
    private static final int OVERSAMPLE = 2;

    /** How much larger than a frame the scene reaches, each way, so a moved frame stays in it. */
    private static final double REACH = 1.6;

    /** The scene's brightness, row by row. */
    @NonNull private final float[] mScene;

    /** The scene's size, in its own samples. */
    private final int mSceneWidth;
    private final int mSceneHeight;

    /** The frames' size, in samples. */
    final int width;
    final int height;

    /**
     * @param seed which made-up scene
     */
    ShakyScene(int width, int height, long seed) {
        this.width = width;
        this.height = height;
        mSceneWidth = (int) (width * REACH * OVERSAMPLE);
        mSceneHeight = (int) (height * REACH * OVERSAMPLE);
        mScene = new float[mSceneWidth * mSceneHeight];
        Random random = new Random(seed);
        for (int y = 0; y < mSceneHeight; y++) {
            for (int x = 0; x < mSceneWidth; x++) {
                mScene[y * mSceneWidth + x] = 90 + 60f * x / mSceneWidth + 30f * y / mSceneHeight;
            }
        }
        int spots = mSceneWidth * mSceneHeight / 400;
        for (int i = 0; i < spots; i++) {
            double cx = random.nextDouble() * mSceneWidth;
            double cy = random.nextDouble() * mSceneHeight;
            double sigma = OVERSAMPLE * (1.5 + random.nextDouble() * 5);
            double amplitude = (random.nextDouble() - 0.5) * 120;
            int reach = (int) Math.ceil(3 * sigma);
            for (int y = Math.max(0, (int) cy - reach);
                    y < Math.min(mSceneHeight, (int) cy + reach + 1); y++) {
                for (int x = Math.max(0, (int) cx - reach);
                        x < Math.min(mSceneWidth, (int) cx + reach + 1); x++) {
                    double dx = x - cx;
                    double dy = y - cy;
                    mScene[y * mSceneWidth + x] += (float) (amplitude
                            * Math.exp(-(dx * dx + dy * dy) / (2 * sigma * sigma)));
                }
            }
        }
    }

    /**
     * The frame a camera sees after the picture has moved by a similarity from the first frame:
     * each point of the first frame, measured from its middle, is where the similarity takes it.
     *
     * @param similarity {shift x, shift y, roll, scale}, as {@link FrameShake} measures them
     */
    @NonNull
    float[] frame(@NonNull double[] similarity) {
        float[] frame = new float[width * height];
        double cos = Math.cos(similarity[2]) / similarity[3];
        double sin = Math.sin(similarity[2]) / similarity[3];
        double middleX = width / 2.0;
        double middleY = height / 2.0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                // Back from where the point is now to where it was in the first frame.
                double u = x + 0.5 - middleX - similarity[0];
                double v = y + 0.5 - middleY - similarity[1];
                double firstX = cos * u + sin * v;
                double firstY = -sin * u + cos * v;
                frame[y * width + x] = sample(firstX, firstY);
            }
        }
        return frame;
    }

    /** The scene at a point of the first frame, measured from its middle, between samples. */
    private float sample(double x, double y) {
        double sx = mSceneWidth / 2.0 + x * OVERSAMPLE - 0.5;
        double sy = mSceneHeight / 2.0 + y * OVERSAMPLE - 0.5;
        int x0 = Math.max(0, Math.min(mSceneWidth - 2, (int) Math.floor(sx)));
        int y0 = Math.max(0, Math.min(mSceneHeight - 2, (int) Math.floor(sy)));
        double fx = Math.max(0, Math.min(1, sx - x0));
        double fy = Math.max(0, Math.min(1, sy - y0));
        int at = y0 * mSceneWidth + x0;
        double top = mScene[at] * (1 - fx) + mScene[at + 1] * fx;
        double bottom = mScene[at + mSceneWidth] * (1 - fx) + mScene[at + mSceneWidth + 1] * fx;
        return (float) (top * (1 - fy) + bottom * fy);
    }
}
