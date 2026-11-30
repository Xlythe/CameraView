package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Reading {@code .cube} files and looking colours up in them.
 *
 * <p>The table order is the thing to get right: red changes fastest, then green, then blue. Read
 * the other way, an identity table still comes out as the identity, which is why every table
 * here moves the channels somewhere recognisable.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class ColorLutTest {
    private static final float TOLERANCE = 1e-5f;

    @Test
    public void anIdentityTableChangesNothingAndKeepsItsTitle() throws IOException {
        ColorLut lut = cube("# A comment, then a blank line\n\nTITLE \"Identity\"\n"
                + "LUT_3D_SIZE 2\n" + identity3d(2));

        assertEquals("Identity", lut.getTitle());
        assertEquals(2, lut.get3dSize());
        assertEquals(0, lut.get1dSize());
        assertArrayEquals(new float[] {0, 0, 0}, lut.getDomainMin(), TOLERANCE);
        assertArrayEquals(new float[] {1, 1, 1}, lut.getDomainMax(), TOLERANCE);
        assertNull(lut.get3dInputRange());
        assertColour(new float[] {0.25f, 0.5f, 0.75f}, lut.apply(new float[] {0.25f, 0.5f, 0.75f}));
    }

    /**
     * A table that turns the channels round, red taking green's value, green blue's and blue
     * red's, which only reads back that way if red is the one that changes fastest.
     */
    @Test
    public void redChangesFastestThenGreenThenBlue() throws IOException {
        StringBuilder table = new StringBuilder("LUT_3D_SIZE 2\n");
        for (int blue = 0; blue < 2; blue++) {
            for (int green = 0; green < 2; green++) {
                for (int red = 0; red < 2; red++) {
                    table.append(green).append(' ').append(blue).append(' ').append(red)
                            .append('\n');
                }
            }
        }
        ColorLut lut = cube(table.toString());

        assertColour(new float[] {0, 0, 1}, lut.apply(new float[] {1, 0, 0}));
        assertColour(new float[] {1, 0, 0}, lut.apply(new float[] {0, 1, 0}));
        assertColour(new float[] {0.2f, 0.3f, 0.1f}, lut.apply(new float[] {0.1f, 0.2f, 0.3f}));
    }

    /** Between samples a 3D table is trilinear: a table of squares reads back between them. */
    @Test
    public void betweenSamplesTheTableIsInterpolated() throws IOException {
        // Three samples a side, each the square of where it is: 0, 0.25 and 1.
        StringBuilder table = new StringBuilder("LUT_3D_SIZE 3\n");
        float[] squares = {0, 0.25f, 1};
        for (int blue = 0; blue < 3; blue++) {
            for (int green = 0; green < 3; green++) {
                for (int red = 0; red < 3; red++) {
                    table.append(squares[red]).append(' ').append(squares[green]).append(' ')
                            .append(squares[blue]).append('\n');
                }
            }
        }
        ColorLut lut = cube(table.toString());

        assertColour(new float[] {0.25f, 0.125f, 0.625f},
                lut.apply(new float[] {0.5f, 0.25f, 0.75f}));
    }

    @Test
    public void aDomainScalesTheInput() throws IOException {
        ColorLut lut = cube("DOMAIN_MIN 0 0 0\nDOMAIN_MAX 2 4 1\nLUT_3D_SIZE 2\n"
                + identity3d(2));

        assertArrayEquals(new float[] {2, 4, 1}, lut.getDomainMax(), TOLERANCE);
        assertColour(new float[] {0.5f, 0.25f, 1}, lut.apply(new float[] {1, 1, 1}));
    }

    @Test
    public void inputOutsideTheDomainIsHeldToItsEdge() throws IOException {
        ColorLut lut = cube("LUT_3D_SIZE 2\n" + identity3d(2));
        assertColour(new float[] {0, 1, 0.5f}, lut.apply(new float[] {-1, 2, 0.5f}));
    }

    @Test
    public void aOneDimensionalTableMapsEachChannelOnItsOwn() throws IOException {
        ColorLut lut = cube("LUT_1D_SIZE 3\n0 0 0\n0.8 0.5 0.2\n1 1 1\n");

        assertEquals(3, lut.get1dSize());
        assertEquals(0, lut.get3dSize());
        assertColour(new float[] {0.8f, 0.5f, 0.2f}, lut.apply(new float[] {0.5f, 0.5f, 0.5f}));
        assertColour(new float[] {0.4f, 0.25f, 0.1f},
                lut.apply(new float[] {0.25f, 0.25f, 0.25f}));
    }

    @Test
    public void resolvesInputRangeStandsInForTheDomain() throws IOException {
        ColorLut lut = cube("LUT_1D_SIZE 2\nLUT_1D_INPUT_RANGE 0 4\n0 0 0\n1 1 1\n");

        assertArrayEquals(new float[] {4, 4, 4}, lut.getDomainMax(), TOLERANCE);
        assertColour(new float[] {0.25f, 0.5f, 1}, lut.apply(new float[] {1, 2, 4}));
    }

    /**
     * Resolve's shaper form: a 1D table, then a 3D one reading the 1D table's output over its
     * own input range.
     */
    @Test
    public void aShaperTableRunsBeforeTheCube() throws IOException {
        // The shaper doubles; the cube reads 0 to 2 and is the identity there.
        ColorLut lut = cube("LUT_1D_SIZE 2\nLUT_3D_SIZE 2\nLUT_3D_INPUT_RANGE 0 2\n"
                + "0 0 0\n2 2 2\n" + identity3d(2));

        assertArrayEquals(new float[] {0, 2}, lut.get3dInputRange(), TOLERANCE);
        assertColour(new float[] {0.25f, 0.5f, 0.75f},
                lut.apply(new float[] {0.25f, 0.5f, 0.75f}));
    }

    @Test
    public void aThreeDimensionalInputRangeAloneIsTheDomain() throws IOException {
        ColorLut lut = cube("LUT_3D_SIZE 2\nLUT_3D_INPUT_RANGE 0 2\n" + identity3d(2));

        assertArrayEquals(new float[] {2, 2, 2}, lut.getDomainMax(), TOLERANCE);
        assertNull("with no shaper it reads the input itself", lut.get3dInputRange());
        assertColour(new float[] {0.5f, 0.5f, 0.5f}, lut.apply(new float[] {1, 1, 1}));
    }

    @Test
    public void numbersMayBeScientificAndTheFileMayStartWithAByteOrderMark()
            throws IOException {
        ColorLut lut = cube("\uFEFFLUT_1D_SIZE 2\n0e0 0 0\n1E0 5e-1 1\n");
        assertColour(new float[] {0.5f, 0.25f, 0.5f}, lut.apply(new float[] {0.5f, 0.5f, 0.5f}));
    }

    @Test
    public void whatIsNotACubeFileIsRefused() {
        assertRefused("no size", "0 0 0\n1 1 1\n");
        assertRefused("too few samples", "LUT_3D_SIZE 2\n0 0 0\n");
        assertRefused("too many samples", "LUT_1D_SIZE 2\n0 0 0\n1 1 1\n1 1 1\n");
        assertRefused("a keyword after the table", "LUT_1D_SIZE 2\n0 0 0\nTITLE \"late\"\n");
        assertRefused("a size of one", "LUT_3D_SIZE 1\n0 0 0\n");
        assertRefused("a size past the limit", "LUT_3D_SIZE 257\n");
        assertRefused("an unknown keyword", "LUT_4D_SIZE 2\n");
        assertRefused("a word for a number", "LUT_1D_SIZE 2\n0 zero 0\n1 1 1\n");
        assertRefused("two numbers on a line", "LUT_1D_SIZE 2\n0 0\n1 1 1\n");
        assertRefused("an empty domain", "DOMAIN_MAX 0 1 1\nLUT_1D_SIZE 2\n0 0 0\n1 1 1\n");
        assertRefused("an unquoted title", "TITLE Untitled\nLUT_1D_SIZE 2\n0 0 0\n1 1 1\n");
        assertRefused("not finite", "LUT_1D_SIZE 2\nNaN 0 0\n1 1 1\n");
    }

    @Test
    public void tablesWithTheSameContentsAreEqual() throws IOException {
        String text = "TITLE \"A\"\nLUT_3D_SIZE 2\n" + identity3d(2);
        assertEquals(cube(text), cube(text));
        assertEquals(cube(text).hashCode(), cube(text).hashCode());
        assertNotEquals(cube(text), cube("TITLE \"B\"\nLUT_3D_SIZE 2\n" + identity3d(2)));
        assertTrue(cube(text).toString().contains("A"));
    }

    /** The samples of an identity 3D table, red changing fastest. */
    static String identity3d(int size) {
        StringBuilder table = new StringBuilder();
        for (int blue = 0; blue < size; blue++) {
            for (int green = 0; green < size; green++) {
                for (int red = 0; red < size; red++) {
                    table.append(red / (float) (size - 1)).append(' ')
                            .append(green / (float) (size - 1)).append(' ')
                            .append(blue / (float) (size - 1)).append('\n');
                }
            }
        }
        return table.toString();
    }

    static ColorLut cube(String text) throws IOException {
        return ColorLut.fromCube(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static void assertRefused(String why, String text) {
        assertThrows(why, IOException.class, () -> cube(text));
    }

    private static void assertColour(float[] expected, float[] actual) {
        assertArrayEquals(expected, actual, TOLERANCE);
    }
}
