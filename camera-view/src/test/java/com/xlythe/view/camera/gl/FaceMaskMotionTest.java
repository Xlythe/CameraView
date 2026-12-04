package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.xlythe.view.camera.ui.Motion;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** How a face mask comes and goes: grown onto a face found, let go of a face lost. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class FaceMaskMotionTest {
    @Test
    public void nothingIsDrawnBeforeAFaceIsFound() {
        FaceMaskMotion motion = new FaceMaskMotion();
        assertFalse(motion.update(false, 1_000));
        assertFalse(motion.update(false, 5_000));
    }

    @Test
    public void aFoundFaceGrowsFromASeedOntoTheFace() {
        FaceMaskMotion motion = new FaceMaskMotion();

        assertTrue(motion.update(true, 1_000));
        assertEquals("a seed at first", 0f, motion.getScale(), 1e-3f);
        assertEquals("seen at once", 1f, motion.getOpacity(), 0f);

        float peak = 0f;
        float previous = 0f;
        boolean grew = true;
        for (long t = 1_000; t <= 1_000 + Motion.MORPH_MILLIS; t += 30) {
            assertTrue(motion.update(true, t));
            if (t < 1_000 + Motion.MORPH_MILLIS * Motion.ARRIVAL / 2) {
                grew &= motion.getScale() >= previous;
            }
            previous = motion.getScale();
            peak = Math.max(peak, motion.getScale());
        }
        assertTrue("grows through the start of the pull", grew);
        assertTrue("springs a touch past the face, " + peak, peak > 1f && peak < 1.06f);
        motion.update(true, 1_000 + Motion.MORPH_MILLIS);
        assertEquals("and rests on it", 1f, motion.getScale(), 0f);
        motion.update(true, 60_000);
        assertEquals(1f, motion.getScale(), 0f);
    }

    @Test
    public void aLostFaceIsLetGoAndFades() {
        FaceMaskMotion motion = new FaceMaskMotion();
        motion.update(true, 0);
        motion.update(true, 2_000);

        assertTrue("still drawn as it lets go", motion.update(false, 2_000));
        assertEquals(1f, motion.getOpacity(), 1e-3f);
        assertTrue(motion.update(false, 2_000 + Motion.CLEAR_MILLIS / 2));
        float half = motion.getOpacity();
        assertEquals("1 - u³ at half way", 1f - 0.125f, half, 1e-3f);
        assertTrue("pulled partly back", motion.getScale() < 1f && motion.getScale() > 0.4f);

        assertFalse("gone once let go", motion.update(false, 2_000 + Motion.CLEAR_MILLIS));
        assertTrue("and the next face found grows again from a seed",
                motion.update(true, 3_000));
        assertEquals(0f, motion.getScale(), 1e-3f);
    }

    @Test
    public void aFaceFoundAgainWhileLettingGoIsHeldAgain() {
        FaceMaskMotion motion = new FaceMaskMotion();
        motion.update(true, 0);
        motion.update(true, 2_000);
        motion.update(false, 2_100);
        motion.update(false, 2_200);

        assertTrue(motion.update(true, 2_250));
        assertEquals("not grown from a seed again", 1f, motion.getScale(), 0f);
        assertEquals(1f, motion.getOpacity(), 0f);
    }

    @Test
    public void withAnimationsOffTheMaskIsOnAndOffAtOnce() {
        FaceMaskMotion motion = new FaceMaskMotion();
        motion.setDurationScale(0f);

        assertTrue(motion.update(true, 1_000));
        assertEquals(1f, motion.getScale(), 0f);
        assertEquals(1f, motion.getOpacity(), 0f);
        assertFalse(motion.update(false, 1_000));
    }

    @Test
    public void aSlowerAnimationScaleTakesLonger() {
        FaceMaskMotion motion = new FaceMaskMotion();
        motion.setDurationScale(2f);
        motion.update(true, 0);
        motion.update(true, Motion.MORPH_MILLIS);
        assertTrue("half way through a pull twice as long", motion.getScale() != 1f);
        motion.update(true, 2 * Motion.MORPH_MILLIS);
        assertEquals(1f, motion.getScale(), 0f);
    }

    @Test
    public void aMaskIsScaledAboutItsFacesMiddle() {
        FaceTopology topology = FaceMeshFixtures.topology();
        int count = topology.getVertexCount();
        float[] points = new float[count * FaceMeshGeometry.FLOATS_PER_POINT];
        float middleX = 0f;
        float middleY = 0f;
        for (int v = 0; v < count; v++) {
            points[v * FaceMeshGeometry.FLOATS_PER_POINT] = 0.25f + 0.5f * v / count;
            points[v * FaceMeshGeometry.FLOATS_PER_POINT + 1] = 0.6f - 0.2f * (v % 3);
            middleX += points[v * FaceMeshGeometry.FLOATS_PER_POINT] / count;
            middleY += points[v * FaceMeshGeometry.FLOATS_PER_POINT + 1] / count;
        }
        FloatBuffer vertices = ByteBuffer.allocateDirect(count * 4 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();

        FaceMask.fillVertices(vertices, topology, points, 0.5f);

        for (int v = 0; v < count; v++) {
            float x = points[v * FaceMeshGeometry.FLOATS_PER_POINT];
            float y = points[v * FaceMeshGeometry.FLOATS_PER_POINT + 1];
            float expectedX = middleX + (x - middleX) * 0.5f;
            float expectedY = middleY + (y - middleY) * 0.5f;
            assertEquals("x in clip space", expectedX * 2f - 1f, vertices.get(v * 4), 1e-5f);
            assertEquals("y in clip space, top up", 1f - expectedY * 2f,
                    vertices.get(v * 4 + 1), 1e-5f);
            assertEquals("texture untouched", topology.getU(v), vertices.get(v * 4 + 2), 0f);
            assertEquals(topology.getV(v), vertices.get(v * 4 + 3), 0f);
        }
    }
}
