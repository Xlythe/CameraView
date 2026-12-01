package com.xlythe.sample.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The pillar's shaders compile everywhere, not only on the GPUs that forgive them; its light takes
 * the theme's colour as the library's overlays do; and it moves only as animations are allowed to.
 * How it looks drawn is {@code PillarRenderTest}'s, on a device.
 */
public class PillarRendererTest {
    private static final float TOLERANCE = 1e-3f;

    /**
     * The words GLSL ES 1.00 reserves for future use (section 3.6). A strict compiler, such as the
     * emulator's, refuses a shader that names anything with one, and the pillar is never drawn.
     */
    private static final Set<String> RESERVED = new HashSet<>(Arrays.asList(
            "asm", "class", "union", "enum", "typedef", "template", "this", "packed", "goto",
            "switch", "default", "inline", "noinline", "volatile", "public", "static", "extern",
            "external", "interface", "flat", "long", "short", "double", "half", "fixed",
            "unsigned", "superp", "input", "output", "hvec2", "hvec3", "hvec4", "dvec2", "dvec3",
            "dvec4", "fvec2", "fvec3", "fvec4", "sampler1D", "sampler3D", "sampler1DShadow",
            "sampler2DShadow", "sampler2DRect", "sampler3DRect", "sampler2DRectShadow", "sizeof",
            "cast", "namespace", "using"));

    /** An identifier in a shader. */
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    @Test
    public void theShadersNameNothingWithAReservedWord() {
        assertNoReservedWords("vertex", PillarRenderer.VERTEX_SHADER);
        assertNoReservedWords("fragment", PillarRenderer.FRAGMENT_SHADER);
    }

    /** The sample theme's muted green comes out as a green that glows, its hue kept. */
    @Test
    public void aMutedAccentIsDrawnVivid() {
        float[] rgb = PillarRenderer.vivid(0xFF388E3C);
        float max = Math.max(rgb[0], Math.max(rgb[1], rgb[2]));
        float min = Math.min(rgb[0], Math.min(rgb[1], rgb[2]));
        assertEquals("bright", 0.95f, max, TOLERANCE);
        assertEquals("saturated", 0.7f, (max - min) / max, TOLERANCE);
        assertEquals("still green", rgb[1], max, 0f);
        assertEquals("the same hue: #388E3C is 123 degrees round", 123f, hue(rgb), 0.5f);
    }

    /** A colour vivid already is left as it is. */
    @Test
    public void aVividAccentIsKept() {
        assertArrayEquals(new float[] {1f, 0.2f, 0.6f}, PillarRenderer.vivid(0xFFFF3399), 0.01f);
    }

    /** A grey theme gets white light, not a colour it never asked for. */
    @Test
    public void aGreyAccentStaysGrey() {
        assertArrayEquals(new float[] {0.95f, 0.95f, 0.95f}, PillarRenderer.vivid(0xFF444444),
                TOLERANCE);
    }

    /** The light runs through its loop at the system's pace, round and round. */
    @Test
    public void theLightLoopsAtTheSystemsPace() {
        assertEquals(1.5f, PillarRenderer.loopSeconds(1_500, 1f), TOLERANCE);
        assertEquals("twice as slow", 0.75f, PillarRenderer.loopSeconds(1_500, 2f), TOLERANCE);
        assertEquals("round again", 0.4f,
                PillarRenderer.loopSeconds((long) (PillarRenderer.LOOP_SECONDS * 1000) + 400, 1f),
                TOLERANCE);
    }

    /** With animations off the light holds still, as everything the library draws does. */
    @Test
    public void theLightHoldsStillWithAnimationsOff() {
        assertEquals(0f, PillarRenderer.loopSeconds(1_500, 0f), 0f);
        assertEquals(0f, PillarRenderer.loopSeconds(123_456, 0f), 0f);
    }

    /** The pillar is the size asked for: 30 cm across and 2.4 m tall, glow included. */
    @Test
    public void thePillarIsRoomSized() {
        assertEquals(0.3f, 2 * PillarRenderer.RADIUS_METERS, 0f);
        assertEquals(2.4f, PillarRenderer.HEIGHT_METERS, 0f);
        assertTrue("the glow reaches past the beam",
                PillarRenderer.GLOW_RADII * PillarRenderer.RADIUS_METERS
                        > 2 * PillarRenderer.RADIUS_METERS);
    }

    /** A colour's hue, in degrees. */
    private static float hue(float[] rgb) {
        float max = Math.max(rgb[0], Math.max(rgb[1], rgb[2]));
        float min = Math.min(rgb[0], Math.min(rgb[1], rgb[2]));
        float chroma = max - min;
        float sixths;
        if (max == rgb[0]) {
            sixths = ((rgb[1] - rgb[2]) / chroma + 6f) % 6f;
        } else if (max == rgb[1]) {
            sixths = (rgb[2] - rgb[0]) / chroma + 2f;
        } else {
            sixths = (rgb[0] - rgb[1]) / chroma + 4f;
        }
        return sixths * 60f;
    }

    private static void assertNoReservedWords(String stage, String source) {
        Set<String> found = new TreeSet<>();
        Matcher identifiers = IDENTIFIER.matcher(source);
        while (identifiers.find()) {
            if (RESERVED.contains(identifiers.group())) {
                found.add(identifiers.group());
            }
        }
        assertTrue("the " + stage + " shader uses reserved words " + found, found.isEmpty());
    }
}
