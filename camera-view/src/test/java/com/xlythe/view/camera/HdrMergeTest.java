package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Random;

/**
 * The library's HDR on synthetic bursts, as {@link PhotoModeProcessor#merge} runs it without the
 * JPEGs: the frames averaged on the sharpest, then tone-mapped by the lighting of that frame's
 * reduced copy. Each burst's frames differ in noise and a little in exposure, as a camera's do.
 *
 * <p>Whatever the scene, the picture is never darker than its frames. A dim one, like a room
 * lit by a lamp, has its shadows and middle tones lifted and its lamp kept; a contrasty one has
 * its shade lifted and its sun kept; an ordinary one comes back as the plain average.</p>
 */
public class HdrMergeTest {
    private static final int WIDTH = 320;
    private static final int HEIGHT = 240;

    /** The burst's frames' exposures, against the first's. */
    private static final float[] EXPOSURES = {1f, 0.96f, 1.04f, 1f};

    @Test
    public void aDimRoomIsLiftedAndItsLampKept() {
        float[] scene = room(40, 210);
        int[][] frames = burst(scene, 5f, 11);
        int[] merged = mergeForHdr(frames);

        for (int[] frame : frames) {
            assertTrue("brighter than every frame", mean(merged) > mean(frame) + 15);
            assertTrue("its shadows lifted", percentile(merged, 0.1f)
                    >= percentile(frame, 0.1f) + 12);
        }
        int[] average = average(frames);
        int lamp = (HEIGHT / 3) * WIDTH + WIDTH * 4 / 5;
        assertEquals("the lamp all but kept", regionMean(average, lamp),
                regionMean(merged, lamp), 8);
        assertNotDarkened(average, merged);
    }

    /** The exposure turned all the way down: a scene all but black still comes up, not down. */
    @Test
    public void aSceneAllButBlackComesUp() {
        int[][] frames = burst(room(4, 14), 1.5f, 12);
        int[] merged = mergeForHdr(frames);

        for (int[] frame : frames) {
            assertTrue("brighter than every frame", mean(merged) > mean(frame));
        }
        assertNotDarkened(average(frames), merged);
    }

    @Test
    public void aContrastySceneHasItsShadeLiftedAndItsSunKept() {
        float[] scene = new float[WIDTH * HEIGHT];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                float detail = ((x / 6 + y / 6) % 2) * 8;
                scene[y * WIDTH + x] = x < WIDTH / 2 ? 14 + detail : 232 + detail / 2;
            }
        }
        int[][] frames = burst(scene, 2f, 13);
        int[] merged = mergeForHdr(frames);
        int[] average = average(frames);

        int shade = (HEIGHT / 2) * WIDTH + WIDTH / 4;
        int sun = (HEIGHT / 2) * WIDTH + WIDTH * 3 / 4;
        assertTrue("the shade comes up",
                regionMean(merged, shade) > regionMean(average, shade) + 15);
        assertEquals("the sun stays", regionMean(average, sun), regionMean(merged, sun), 3);
        assertNotDarkened(average, merged);
    }

    /** A well-lit, even scene has nothing to lift, so HDR gives the plain average. */
    @Test
    public void anOrdinarySceneIsThePlainAverage() {
        int[][] frames = burst(room(120, 0), 4f, 14);
        int[] merged = mergeForHdr(frames);

        assertTrue(Arrays.equals(average(frames), merged));
    }

    /** No pixel of the picture is darker than the same pixel of the burst's plain average. */
    private static void assertNotDarkened(int[] average, int[] merged) {
        for (int i = 0; i < average.length; i++) {
            if (StackedFrames.luma(merged[i]) < StackedFrames.luma(average[i])) {
                throw new AssertionError("pixel " + i + " went from "
                        + StackedFrames.luma(average[i]) + " to "
                        + StackedFrames.luma(merged[i]));
            }
        }
    }

    /** The frames averaged on the sharpest, then tone-mapped, as the merge does. */
    private static int[] mergeForHdr(int[][] frames) {
        int[] merged = average(frames);
        StackedFrames.Luma reference = StackedFrames.luma(frames[reference(frames)], WIDTH,
                HEIGHT);
        new ToneMapping.LocalToneMap(reference).apply(merged, WIDTH, 0, HEIGHT, HEIGHT);
        return merged;
    }

    /** The burst's average, on its sharpest frame. */
    private static int[] average(int[][] frames) {
        int reference = reference(frames);
        StackedFrames.Accumulator accumulator =
                new StackedFrames.Accumulator(frames[reference], WIDTH, HEIGHT);
        for (int i = 0; i < frames.length; i++) {
            if (i != reference) {
                accumulator.add(frames[i].clone(), null);
            }
        }
        return accumulator.average();
    }

    private static int reference(int[][] frames) {
        StackedFrames.Luma[] lumas = new StackedFrames.Luma[frames.length];
        for (int i = 0; i < frames.length; i++) {
            lumas[i] = StackedFrames.luma(frames[i], WIDTH, HEIGHT);
        }
        return StackedFrames.sharpest(lumas);
    }

    /**
     * A room lit unevenly around {@code base}, with a checked texture, and a lamp of brightness
     * {@code lamp} in its upper right, or none for 0.
     */
    private static float[] room(float base, float lamp) {
        float[] scene = new float[WIDTH * HEIGHT];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                float v = base * (0.7f + 0.6f * x / WIDTH) + ((x / 8 + y / 8) % 2) * base * 0.15f;
                if (lamp > 0 && x > WIDTH * 7 / 10 && x < WIDTH * 9 / 10 && y > HEIGHT / 6
                        && y < HEIGHT / 2) {
                    v = lamp;
                }
                scene[y * WIDTH + x] = v;
            }
        }
        return scene;
    }

    /** The scene taken at each of {@link #EXPOSURES}, each frame with its own noise. */
    private static int[][] burst(float[] scene, float noise, long seed) {
        Random random = new Random(seed);
        int[][] frames = new int[EXPOSURES.length][scene.length];
        for (int f = 0; f < frames.length; f++) {
            for (int i = 0; i < scene.length; i++) {
                int v = Math.round(scene[i] * EXPOSURES[f]
                        + (float) random.nextGaussian() * noise);
                v = Math.max(0, Math.min(255, v));
                frames[f][i] = 0xFF000000 | (v << 16) | (v << 8) | v;
            }
        }
        return frames;
    }

    private static double mean(int[] argb) {
        long sum = 0;
        for (int pixel : argb) {
            sum += StackedFrames.luma(pixel);
        }
        return sum / (double) argb.length;
    }

    /** The brightness below which a share of the pixels lie, 0 to 255. */
    private static int percentile(int[] argb, float share) {
        int[] lumas = new int[argb.length];
        for (int i = 0; i < argb.length; i++) {
            lumas[i] = StackedFrames.luma(argb[i]);
        }
        Arrays.sort(lumas);
        return lumas[(int) (share * (lumas.length - 1))];
    }

    /** The mean brightness of the 9x9 pixels around one. */
    private static double regionMean(int[] argb, int at) {
        int cx = at % WIDTH;
        int cy = at / WIDTH;
        long sum = 0;
        int count = 0;
        for (int y = cy - 4; y <= cy + 4; y++) {
            for (int x = cx - 4; x <= cx + 4; x++) {
                sum += StackedFrames.luma(argb[y * WIDTH + x]);
                count++;
            }
        }
        return sum / (double) count;
    }
}
