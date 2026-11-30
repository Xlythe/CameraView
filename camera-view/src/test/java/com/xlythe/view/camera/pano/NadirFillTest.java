package com.xlythe.view.camera.pano;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.ArrayList;
import java.util.List;

/** Filling the hole a sweep leaves under the camera, and saying which part the frames painted. */
@RunWith(RobolectricTestRunner.class)
public class NadirFillTest {
    @Test
    public void pushPull_fillsAHoleInAnEvenColourWithThatColour() {
        int side = 17;
        float[][] planes = new float[1][side * side];
        float[] weight = new float[side * side];
        for (int p = 0; p < side * side; p++) {
            int x = p % side;
            int y = p / side;
            if (Math.abs(x - 8) > 3 || Math.abs(y - 8) > 3) {
                planes[0][p] = 80;
                weight[p] = 1;
            }
        }
        NadirFill.pushPull(planes, weight, side);
        for (int p = 0; p < side * side; p++) {
            assertEquals(80, planes[0][p], 1e-3);
        }
    }

    @Test
    public void pushPull_carriesEachSideOfTheRimIn_andKeepsWhatIsKnown() {
        int side = 33;
        float[][] planes = new float[1][side * side];
        float[] weight = new float[side * side];
        for (int p = 0; p < side * side; p++) {
            int x = p % side;
            int y = p / side;
            if (Math.hypot(x - 16, y - 16) > 8) {
                planes[0][p] = 50 + 5 * x;
                weight[p] = 1;
            }
        }
        float[] known = planes[0].clone();
        NadirFill.pushPull(planes, weight, side);
        float previous = -1;
        for (int x = 9; x <= 23; x++) {
            float value = planes[0][16 * side + x];
            assertTrue(value >= 50 && value <= 50 + 5 * 32);
            assertTrue("not rising across the hole at " + x, value >= previous - 1);
            previous = value;
        }
        assertTrue(planes[0][16 * side + 10] + 20 < planes[0][16 * side + 22]);
        for (int p = 0; p < side * side; p++) {
            if (Math.hypot(p % side - 16, p / side - 16) > 8) {
                assertEquals(known[p], planes[0][p], 0f);
            }
        }
    }

    @Test
    public void fill_takesTheFloorRoundTheHole_intoIt() {
        NadirFill fill = new Floor().ring(0).ring(-50).fill();
        assertNotNull(fill);
        assertTrue("the hole reaches " + fill.holeTop, fill.holeTop < -60 && fill.holeTop > -88);
        // Straight down, the floor round it evens out: east and west cancel, as do north and
        // south.
        int nadir = fill.colour(0, 0, -1);
        assertEquals(120, ArgbImage.red(nadir), 12);
        assertEquals(120, ArgbImage.green(nadir), 12);
        assertEquals(100, ArgbImage.blue(nadir), 3);
        // Nearer the rim, each side keeps the colour of the floor beside it.
        double[] east = direction(90, fill.holeTop - 2);
        double[] west = direction(270, fill.holeTop - 2);
        assertTrue(fill.covers(east[2]));
        int eastColour = fill.colour(east[0], east[1], east[2]);
        int westColour = fill.colour(west[0], west[1], west[2]);
        assertTrue(ArgbImage.red(eastColour) > ArgbImage.red(westColour) + 10);
        assertEquals(ArgbImage.green(eastColour), ArgbImage.green(westColour), 8);
        // Nothing above the rim of floor it was filled from.
        assertTrue(fill.covers(direction(0, fill.holeTop)[2]));
        assertFalse(fill.covers(direction(0, fill.holeTop + NadirFill.RIM_DEGREES + 1)[2]));
    }

    /**
     * The hole is what joins the floor's empty pixels to the bottom row: a sliver two frames left
     * between them at the horizon is not part of it, and does not stop the floor being filled.
     */
    @Test
    public void theHoleIsWhatReachesTheNadir() {
        int n = SeamFinder.NONE;
        // 8 across and 8 down, labelled from the top: a sliver at row 4, a hole from row 6 down.
        int[] labels = {
                0, 0, 0, 0, 0, 0, 0, 0,
                0, 0, 0, 0, 0, 0, 0, 0,
                0, 0, 0, 0, 0, 0, 0, 0,
                0, 0, 0, 0, 0, 0, 0, 0,
                n, 0, 0, 0, 0, 0, 0, 0,
                0, 0, 0, 0, 0, 0, 0, 0,
                0, 0, n, n, n, n, 0, 0,
                n, n, n, n, n, n, n, n};
        assertEquals(6, NadirFill.holeTopRow(labels, 0, 8, 8, 8));
        // Joined round the picture's seam, and through rows no frame was labelled for.
        labels[5 * 8 + 7] = n;
        labels[6 * 8 + 7] = n;
        assertEquals(5, NadirFill.holeTopRow(labels, 0, 8, 8, 8));
        assertEquals("rows below the labelled ones are empty", 5,
                NadirFill.holeTopRow(java.util.Arrays.copyOf(labels, 6 * 8), 0, 6, 8, 8));
        // A covered bottom row has no hole.
        for (int x = 0; x < 8; x++) {
            labels[7 * 8 + x] = 0;
        }
        assertEquals(-1, NadirFill.holeTopRow(labels, 0, 8, 8, 8));
    }

    @Test
    public void fill_leavesAHoleThatReachesTooHigh() {
        // Only the horizon was swept: what is missing is half the sphere, not the floor.
        assertNull(new Floor().ring(0).fill());
    }

    @Test
    public void fill_leavesASphereWithNoHole() {
        assertNull(new Floor().ring(0).ring(-50).add(0, -89.9f).fill());
    }

    @Test
    public void filled_paintsOnlyWhatNoFrameReached() {
        NadirFill fill = new Floor().ring(0).ring(-50).fill();
        assertNotNull(fill);
        Equirect grid = new Equirect(720, 0);
        int[] region = {0, 0, 720, 360};
        int[][] written = new int[1][];
        MultiBandBlender.Sink sink = Stitcher.filled(
                (pixels, x, y, w, h) -> written[0] = pixels.clone(), fill, grid, region);
        // A tile of the top row, and one of the bottom: a frame's pixel stays, an empty one at
        // the top goes black, and one at the bottom takes the floor's colour.
        sink.write(new int[] {0xFF123456, 0}, 10, 0, 2, 1);
        assertArrayEquals(new int[] {0xFF123456, 0xFF000000}, written[0]);
        sink.write(new int[] {0xFF123456, 0}, 10, 359, 2, 1);
        assertEquals(0xFF123456, written[0][0]);
        double[] down = new double[3];
        grid.direction(11, 359, down);
        assertEquals(fill.colour(down[0], down[1], down[2]), written[0][1]);
        assertTrue(written[0][1] != 0xFF000000);

        // Without a fill, every empty pixel is black.
        sink = Stitcher.filled((pixels, x, y, w, h) -> written[0] = pixels.clone(), null, grid,
                region);
        sink.write(new int[] {0, 0}, 10, 359, 2, 1);
        assertArrayEquals(new int[] {0xFF000000, 0xFF000000}, written[0]);
    }

    @Test
    public void paintedRegion_isTheRowsRoundTheHorizonCoveredAllTheWayAcross() {
        // A small picture 8 wide and 4 high, labelled from row 0: the top row has a gap, the
        // two round the horizon are whole, and the bottom one has a gap.
        int n = SeamFinder.NONE;
        int[] labels = {
                0, 0, n, 0, 0, 0, 0, 0,
                0, 0, 0, 0, 1, 1, 1, 1,
                0, 0, 0, 1, 1, 1, 1, 1,
                1, 1, 1, n, n, 1, 1, 1};
        // At twice the size, the picture reaching from the top to the nadir.
        int[] region = {0, 0, 16, 8};
        assertArrayEquals(new int[] {0, 2, 16, 4},
                Stitcher.paintedRegion(labels, 8, 0, 4, 4, 2, region));
        // A picture that starts a row lower has the rectangle a row higher in it.
        assertArrayEquals(new int[] {0, 1, 16, 4},
                Stitcher.paintedRegion(labels, 8, 0, 4, 4, 2, new int[] {0, 1, 16, 7}));
        // A gap at the horizon leaves nothing to call painted.
        labels[2 * 8 + 5] = n;
        assertNull(Stitcher.paintedRegion(labels, 8, 0, 4, 4, 2, region));
    }

    private static double[] direction(double yaw, double pitch) {
        double y = Math.toRadians(yaw);
        double p = Math.toRadians(pitch);
        return new double[] {Math.cos(p) * Math.sin(y), Math.cos(p) * Math.cos(y), Math.sin(p)};
    }

    /** Frames of a floor whose colour runs smoothly with direction: redder east, greener north. */
    private static final class Floor {
        /** The frames, where they really pointed. */
        final List<StitchFrame> frames = new ArrayList<>();

        /** What each shows. */
        final List<ArgbImage> images = new ArrayList<>();

        /** Adds a ring of eight frames at a pitch. */
        Floor ring(float pitch) {
            for (int i = 0; i < 8; i++) {
                add(i * 45f, pitch);
            }
            return this;
        }

        Floor add(float yaw, float pitch) {
            CameraPose pose = StitchScene.pose(yaw, pitch, 0);
            int[] pixels = new int[pose.width * pose.height];
            float[] d = new float[3];
            for (int y = 0; y < pose.height; y++) {
                for (int x = 0; x < pose.width; x++) {
                    pose.unproject(x + 0.5f, y + 0.5f, d);
                    int r = Math.round(120 + 80 * d[0]);
                    int g = Math.round(120 + 80 * d[1]);
                    pixels[y * pose.width + x] = 0xFF000000 | (r << 16) | (g << 8) | 100;
                }
            }
            frames.add(new StitchFrame(pose, frames.size()));
            images.add(new ArgbImage(pixels, pose.width, pose.height));
            return this;
        }

        /** The frames drawn small, their seams cut, and the hole under them filled. */
        NadirFill fill() {
            Equirect small = new Equirect(360, 0);
            StitchFrame[] array = frames.toArray(new StitchFrame[0]);
            List<FrameWarp> warps = new ArrayList<>();
            int top = small.height;
            int bottom = 0;
            for (int i = 0; i < array.length; i++) {
                ArgbImage image = Stitcher.shrink(images.get(i), 4);
                FrameWarp warp = FrameWarp.of(i, array[i], image, 4, small);
                warps.add(warp);
                top = Math.min(top, warp.top);
                bottom = Math.max(bottom, warp.top + warp.height);
            }
            top = Math.max(0, top);
            bottom = Math.min(small.height, bottom);
            int[] labels = SeamFinder.find(warps, array, small, top, bottom - top);
            return NadirFill.of(labels, top, bottom - top, small, warps, array);
        }
    }
}
