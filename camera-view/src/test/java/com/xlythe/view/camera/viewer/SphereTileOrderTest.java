package com.xlythe.view.camera.viewer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.ArrayList;
import java.util.List;

/**
 * The order a photo sphere's tiles are uploaded in, chosen one at a time as the view turns:
 * what is in view first, then what the view is turning towards.
 */
@RunWith(RobolectricTestRunner.class)
public class SphereTileOrderTest {
    /** A whole sphere, two to one, cut into a grid of tiles. */
    private static final int WIDTH = 8192;
    private static final int HEIGHT = 4096;

    /** Half the angle a phone held upright sees across its diagonal at the default zoom. */
    private static final double HALF_ANGLE = 50;

    @Test
    public void inViewFirstThenTheWayTheViewTurns() {
        SphereTiling plan = SphereTiling.plan(WIDTH, HEIGHT, 2048, true);
        GPano gpano = GPano.assumed(WIDTH, HEIGHT);
        float[] pose = SphereMath.pose(gpano);
        float[] look = direction(0, 0);
        float[] ahead = direction(90, 0);
        List<SphereTiling.Tile> remaining = new ArrayList<>(plan.tiles);
        List<SphereTiling.Tile> order = new ArrayList<>();
        while (!remaining.isEmpty()) {
            order.add(remaining.remove(PhotosphereView.nextTile(remaining, plan, gpano, pose,
                    look, ahead, HALF_ANGLE)));
        }

        // The first is the tile straight ahead.
        assertEquals(0, angleTo(order.get(0), plan, gpano, pose, look), 30);
        // Every tile in view comes before every tile out of it.
        boolean outOfView = false;
        int firstOut = -1;
        for (int i = 0; i < order.size(); i++) {
            boolean in = angleTo(order.get(i), plan, gpano, pose, look)
                    <= HALF_ANGLE + reach(order.get(i), plan, gpano, pose);
            if (!in && !outOfView) {
                outOfView = true;
                firstOut = i;
            }
            assertTrue("a tile in view came after one out of it", !in || !outOfView);
        }
        assertTrue(firstOut > 0);
        // The first out of view is the nearest the way the view is turning, east.
        double first = angleTo(order.get(firstOut), plan, gpano, pose, ahead);
        for (int i = firstOut; i < order.size(); i++) {
            assertTrue(angleTo(order.get(i), plan, gpano, pose, ahead) >= first - 1e-6);
        }
        // And it lies east, not west, of where the view looks.
        float[] middle = middle(order.get(firstOut), plan, gpano, pose);
        assertTrue(middle[0] > 0);
    }

    /** Still, with nothing yet in view, the nearest where the view looks comes first. */
    @Test
    public void stillTheNearestComesFirst() {
        SphereTiling plan = SphereTiling.plan(WIDTH, HEIGHT, 2048, true);
        GPano gpano = GPano.assumed(WIDTH, HEIGHT);
        float[] pose = SphereMath.pose(gpano);
        float[] look = direction(180, 0);
        List<SphereTiling.Tile> remaining = new ArrayList<>(plan.tiles);
        double last = -1;
        while (!remaining.isEmpty()) {
            SphereTiling.Tile tile = remaining.remove(PhotosphereView.nextTile(remaining, plan,
                    gpano, pose, look, look, -360));
            double angle = angleTo(tile, plan, gpano, pose, look);
            assertTrue(angle >= last - 1e-6);
            last = angle;
        }
    }

    private static float[] direction(double heading, double pitch) {
        float[] direction = new float[3];
        SphereMath.direction(heading, pitch, direction, 0);
        return direction;
    }

    private static float[] middle(SphereTiling.Tile tile, SphereTiling plan, GPano gpano,
            float[] pose) {
        return point(tile.inside.exactCenterX(), tile.inside.exactCenterY(), plan, gpano, pose);
    }

    private static float[] point(double x, double y, SphereTiling plan, GPano gpano,
            float[] pose) {
        float[] direction = direction(gpano.headingAt(x / plan.textureWidth),
                gpano.pitchAt(y / plan.textureHeight));
        float[] world = new float[3];
        for (int row = 0; row < 3; row++) {
            world[row] = pose[row * 3] * direction[0] + pose[row * 3 + 1] * direction[1]
                    + pose[row * 3 + 2] * direction[2];
        }
        return world;
    }

    private static double angleTo(SphereTiling.Tile tile, SphereTiling plan, GPano gpano,
            float[] pose, float[] direction) {
        return angle(middle(tile, plan, gpano, pose), direction);
    }

    /** How far a tile reaches from its middle, to its farthest corner, in degrees. */
    private static double reach(SphereTiling.Tile tile, SphereTiling plan, GPano gpano,
            float[] pose) {
        float[] middle = middle(tile, plan, gpano, pose);
        double reach = 0;
        int[] xs = {tile.inside.left, tile.inside.right};
        int[] ys = {tile.inside.top, tile.inside.bottom};
        for (int x : xs) {
            for (int y : ys) {
                reach = Math.max(reach, angle(middle, point(x, y, plan, gpano, pose)));
            }
        }
        return reach;
    }

    private static double angle(float[] a, float[] b) {
        double dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
        return Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, dot))));
    }
}
