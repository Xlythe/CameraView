package com.xlythe.view.camera.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Color;

import androidx.test.core.app.ApplicationProvider;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** The colours from the theme: led by the highlight, vivid, flowing round a cycle. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class PaletteTest {
    private final Context context = ApplicationProvider.getApplicationContext();

    @Test
    public void theHighlightIsTheThemesActivatedColour() {
        int activated = Palette.themeColor(context, android.R.attr.colorControlActivated,
                Color.WHITE);

        assertEquals(activated | 0xFF000000, new Palette(context).getHighlight());
    }

    @Test
    public void aMutedColourIsDrawnVividAndAGreyStaysGrey() {
        int muted = Color.rgb(120, 130, 160);
        float[] hsv = new float[3];
        Color.colorToHSV(Palette.vivid(muted), hsv);
        float[] before = new float[3];
        Color.colorToHSV(muted, before);

        assertEquals("the same hue", before[0], hsv[0], 1f);
        assertTrue("saturated: " + hsv[1], hsv[1] >= 0.68f);
        assertTrue("bright: " + hsv[2], hsv[2] >= 0.94f);
        assertEquals(Color.GRAY, Palette.vivid(Color.GRAY));
    }

    @Test
    public void theColoursComeRoundAgainEveryCycle() {
        Palette palette = new Palette(context);
        palette.setHighlight(Color.BLUE);

        assertEquals("led by the highlight", Color.BLUE, palette.at(0f));
        assertEquals(palette.at(0.25f), palette.at(1.25f));
        assertEquals(palette.at(0.25f), palette.at(-0.75f));
        assertNotEquals("and flowing through others", palette.at(0f), palette.at(1f / 3));
    }

    @Test
    public void aCoreIsMixedTowardsWhiteMoreSoWhenHot() {
        int cool = Palette.core(Color.BLUE, 0f);
        int hot = Palette.core(Color.BLUE, 1f);

        assertEquals(Math.round(255 * Palette.CORE_WHITE), Color.red(cool), 1);
        assertTrue("whiter when hot", Color.red(hot) > Color.red(cool) + 100);
        assertEquals(255, Color.blue(hot));
    }

    @Test
    public void aGreyOrBlackThemeColourIsPassedOverForTheSecondStop() {
        int green = 0xFF388E3C;

        assertEquals("a dark theme's grey primary",
                0, Palette.second(green, 0xFF1E1E1E, 0xFF43A047));
        assertEquals("black", 0, Palette.second(0xFF000000, 0, green));
        assertEquals("a colour with a hue is taken",
                0xFF1565C0, Palette.second(green, 0xFF1565C0, 0xFF43A047));
    }
}
