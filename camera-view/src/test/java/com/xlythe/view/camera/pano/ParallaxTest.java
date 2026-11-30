package com.xlythe.view.camera.pano;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.List;

/** Bending frames against parallax: the mesh each frame carries, and matching and solving it. */
@RunWith(RobolectricTestRunner.class)
public class ParallaxTest {
    @Test
    public void frameMesh_readsBetweenItsPoints_andHoldsAtItsEdges() {
        FrameMesh mesh = new FrameMesh(3, 3, 200, 100);
        // Displacements that grow evenly across and down, which reading between points keeps.
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                mesh.dx[r * 3 + c] = (float) (mesh.x(c) / 10);
                mesh.dy[r * 3 + c] = (float) (mesh.y(r) / 20);
            }
        }
        int[] index = new int[4];
        double[] weight = new double[4];
        mesh.weights(130, 70, index, weight);
        assertEquals(1, weight[0] + weight[1] + weight[2] + weight[3], 1e-9);
        double[] d = new double[2];
        mesh.at(130, 70, d);
        assertEquals(13, d[0], 1e-6);
        assertEquals(3.5, d[1], 1e-6);
        // Off the frame, the nearest edge.
        mesh.at(-50, 500, d);
        assertEquals(0, d[0], 1e-6);
        assertEquals(5, d[1], 1e-6);
        assertEquals(Math.hypot(20, 5), mesh.largest(), 1e-4);
    }

    @Test
    public void frameMesh_sourceFindsThePixelThatWasMoved() {
        FrameMesh mesh = bump(new FrameMesh(MeshAligner.COLUMNS, MeshAligner.ROWS, 640, 480),
                320, 240, 3, -2, 150);
        double[] d = new double[2];
        double[] found = new double[2];
        double[] scratch = new double[2];
        for (int y = 0; y <= 480; y += 40) {
            for (int x = 0; x <= 640; x += 40) {
                mesh.at(x, y, d);
                mesh.source(x + d[0], y + d[1], found, scratch);
                assertEquals(x, found[0], 0.02);
                assertEquals(y, found[1], 0.02);
            }
        }
    }

    @Test
    public void meshAligner_leavesFramesThatAlreadyAgreeFlat() {
        CameraPose a = StitchScene.pose(0, 0, 0);
        CameraPose b = StitchScene.pose(20, 0, 0);
        StitchFrame[] frames = {new StitchFrame(a, 0), new StitchFrame(b, 1000)};
        byte[][] lumas = {Stitcher.luma(TestScene.render(a), 2),
                Stitcher.luma(TestScene.render(b), 2)};
        List<MeshAligner.Match> matches = MeshAligner.match(frames, lumas, 2,
                Math.toRadians(40));
        assertTrue("only " + matches.size() + " matches", matches.size() > 20);
        FrameMesh[] meshes = MeshAligner.solve(frames, matches);
        // The scene's hard edges, shrunk and resampled, leave each match a few tenths of a pixel
        // out; the meshes bend no further than that.
        assertTrue("bent " + meshes[0].largest(), meshes[0].largest() < 0.6);
        assertTrue("bent " + meshes[1].largest(), meshes[1].largest() < 0.6);
    }

    @Test
    public void meshAligner_bendsFramesToLineUpWhatParallaxMoved() {
        CameraPose a = StitchScene.pose(0, 0, 0);
        CameraPose b = StitchScene.pose(20, 0, 0);
        // Something near, halfway between the frames, which the second sees moved four pixels
        // against the rest, as it would after the lens moved: its pixel p shows the world along
        // the ray through p + s(p).
        float[] middle = new float[3];
        SphereMath.direction(10, 0, middle);
        float[] centre = new float[2];
        assertTrue(b.project(middle, centre));
        FrameMesh shift = bump(new FrameMesh(33, 25, b.width, b.height), centre[0], centre[1],
                0, 4, 70);
        StitchFrame[] frames = {new StitchFrame(a, 0), new StitchFrame(b, 1000)};
        byte[][] lumas = {Stitcher.luma(TestScene.render(a), 2),
                Stitcher.luma(renderMoved(b, shift), 2)};

        FrameMesh[] meshes = MeshAligner.solve(frames,
                MeshAligner.match(frames, lumas, 2, Math.toRadians(40)));

        // How far, in the first frame's pixels, each point of the moved part lands from what it
        // shows there: with rotation alone, and bent.
        double before = 0;
        double after = 0;
        int count = 0;
        float[] world = new float[3];
        float[] truth = new float[2];
        float[] placed = new float[2];
        double[] d = new double[2];
        for (float y = centre[1] - 60; y <= centre[1] + 60; y += 10) {
            for (float x = centre[0] - 60; x <= centre[0] + 60; x += 10) {
                if (x < 0 || y < 0 || x > b.width || y > b.height) {
                    continue;
                }
                shift.at(x, y, d);
                b.unproject((float) (x + d[0]), (float) (y + d[1]), world);
                if (!a.project(world, truth) || truth[0] < 20 || truth[1] < 20
                        || truth[0] > a.width - 20 || truth[1] > a.height - 20) {
                    continue;
                }
                b.unproject(x, y, world);
                a.project(world, placed);
                before += Math.hypot(placed[0] - truth[0], placed[1] - truth[1]);

                meshes[1].at(x, y, d);
                b.unproject((float) (x + d[0]), (float) (y + d[1]), world);
                a.project(world, placed);
                meshes[0].at(truth[0], truth[1], d);
                after += Math.hypot(placed[0] - truth[0] - d[0], placed[1] - truth[1] - d[1]);
                count++;
            }
        }
        assertTrue(count > 50);
        before /= count;
        after /= count;
        assertTrue("off by " + before + " px before", before > 2);
        assertTrue("off by " + after + " px after, from " + before, after < before / 3);
    }

    /** A mesh whose displacement is a smooth bump of a given size and spread. */
    static FrameMesh bump(FrameMesh mesh, double cx, double cy, double ax, double ay,
            double sigma) {
        for (int r = 0; r < mesh.rows; r++) {
            for (int c = 0; c < mesh.columns; c++) {
                double dx = mesh.x(c) - cx;
                double dy = mesh.y(r) - cy;
                double g = Math.exp(-(dx * dx + dy * dy) / (2 * sigma * sigma));
                mesh.dx[r * mesh.columns + c] = (float) (ax * g);
                mesh.dy[r * mesh.columns + c] = (float) (ay * g);
            }
        }
        return mesh;
    }

    /** The scene from a pose, each pixel p showing what lies along the ray through p + s(p). */
    private static ArgbImage renderMoved(CameraPose pose, FrameMesh shift) {
        int[] pixels = new int[pose.width * pose.height];
        float[] direction = new float[3];
        double[] d = new double[2];
        for (int y = 0; y < pose.height; y++) {
            for (int x = 0; x < pose.width; x++) {
                shift.at(x + 0.5, y + 0.5, d);
                pose.unproject((float) (x + 0.5 + d[0]), (float) (y + 0.5 + d[1]), direction);
                int level = TestScene.brightness(direction[0], direction[1], direction[2]);
                pixels[y * pose.width + x] = 0xFF000000 | (level << 16) | (level << 8) | level;
            }
        }
        return new ArgbImage(pixels, pose.width, pose.height);
    }
}
