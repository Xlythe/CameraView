package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;

/**
 * The library's night and HDR looks, and auto's choice between them: night brings a dark scene's
 * mean up to its target without passing white, HDR brings a dark side up and a bright side down,
 * and both keep each colour's hue.
 */
public class ToneMappingTest {
    private static int grey(int v) {
        return 0xFF000000 | (v << 16) | (v << 8) | v;
    }

    private static StackedFrames.Luma lumaOf(int[] argb, int width, int height) {
        return StackedFrames.luma(argb, width, height);
    }

    private static float mean(int[] argb) {
        long sum = 0;
        for (int pixel : argb) {
            sum += StackedFrames.luma(pixel);
        }
        return sum / (255f * argb.length);
    }

    @Test
    public void aDarkSceneIsNightAndAContrastyOneIsHdr() {
        int[] dark = new int[100];
        Arrays.fill(dark, grey(25));
        assertEquals(CameraView.PhotoMode.NIGHT,
                ToneMapping.chooseForAuto(ToneMapping.measure(lumaOf(dark, 10, 10))));

        int[] contrasty = new int[100];
        for (int i = 0; i < 100; i++) {
            contrasty[i] = i < 45 ? grey(8) : i < 55 ? grey(128) : grey(254);
        }
        assertEquals(CameraView.PhotoMode.HDR,
                ToneMapping.chooseForAuto(ToneMapping.measure(lumaOf(contrasty, 10, 10))));

        int[] ordinary = new int[100];
        for (int i = 0; i < 100; i++) {
            ordinary[i] = grey(90 + i);
        }
        assertEquals(CameraView.PhotoMode.NONE,
                ToneMapping.chooseForAuto(ToneMapping.measure(lumaOf(ordinary, 10, 10))));
    }

    @Test
    public void theNightCurveLiftsShadowsAndKeepsWhite() {
        float gain = 4f;
        assertEquals(0f, ToneMapping.nightCurve(0f, gain), 1e-6);
        assertEquals(1f, ToneMapping.nightCurve(1f, gain), 1e-6);
        assertTrue(ToneMapping.nightCurve(0.1f, gain) > 0.3f);
        float last = 0;
        for (int v = 1; v <= 255; v++) {
            float out = ToneMapping.nightCurve(v / 255f, gain);
            assertTrue("rises everywhere", out > last);
            last = out;
        }
    }

    /** Night's gain carries the scene's mean to the target. */
    @Test
    public void nightBringsTheMeanToItsTarget() {
        int[] dark = new int[400];
        for (int i = 0; i < dark.length; i++) {
            dark[i] = grey(20 + (i % 40));
        }
        ToneMapping.Scene scene = ToneMapping.measure(lumaOf(dark, 20, 20));
        float gain = ToneMapping.nightGain(scene);
        assertTrue(gain > 1f && gain <= ToneMapping.MAX_NIGHT_GAIN);
        ToneMapping.brighten(dark, 0, dark.length, gain);
        assertEquals(ToneMapping.NIGHT_TARGET, mean(dark), 0.03f);
    }

    @Test
    public void aBrightSceneIsNotBrightened() {
        int[] bright = new int[16];
        Arrays.fill(bright, grey(180));
        assertEquals(1f, ToneMapping.nightGain(ToneMapping.measure(lumaOf(bright, 4, 4))), 0f);
    }

    @Test
    public void theGainHasACeiling() {
        int[] black = new int[16];
        Arrays.fill(black, grey(1));
        assertEquals(ToneMapping.MAX_NIGHT_GAIN,
                ToneMapping.nightGain(ToneMapping.measure(lumaOf(black, 4, 4))), 0f);
    }

    /** A brightened colour keeps its hue: its channels keep their proportions. */
    @Test
    public void brighteningKeepsTheHue() {
        int[] pixel = {0xFF302010};
        ToneMapping.brighten(pixel, 0, 1, 3f);
        int r = (pixel[0] >> 16) & 0xFF;
        int g = (pixel[0] >> 8) & 0xFF;
        int b = pixel[0] & 0xFF;
        assertTrue(r > 0x30);
        assertEquals(3f, r / (float) b, 0.25f);
        assertEquals(2f, r / (float) g * 1f, 0.6f);
        assertTrue(r > g && g > b);
    }

    /** A channel pushed past white is pulled back towards grey, not clipped. */
    @Test
    public void aSaturatedColourIsPulledBackNotClipped() {
        int[] pixel = {0xFFF02020};
        ToneMapping.brighten(pixel, 0, 1, 5f);
        int r = (pixel[0] >> 16) & 0xFF;
        int g = (pixel[0] >> 8) & 0xFF;
        assertEquals(255, r);
        assertTrue("still red", r > g);
    }

    @Test
    public void storedValuesAndStopsAreInverse() {
        for (int v = 1; v < 256; v += 9) {
            assertEquals(v, ToneMapping.storedValue(ToneMapping.stops(v)), 1f);
        }
        assertEquals(255f, ToneMapping.storedValue(0f), 0.5f);
    }

    /**
     * A picture half in shade and half in sun: HDR brings the shade up and keeps the sun, whose
     * detail is kept too.
     */
    @Test
    public void hdrEvensOutTheLighting() {
        int width = 256;
        int height = 128;
        int[] argb = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                // Detail in both halves, so there is something to keep.
                int detail = ((x / 4 + y / 4) % 2) * 6;
                argb[y * width + x] = grey(x < width / 2 ? 12 + detail : 240 + detail / 2);
            }
        }
        StackedFrames.Luma luma = lumaOf(argb, width, height);
        ToneMapping.LocalToneMap toneMap = new ToneMapping.LocalToneMap(luma);
        assertTrue(toneMap.getCompression() < 1f);
        int shadeBefore = argb[64 * width + 32] & 0xFF;
        int sunBefore = argb[64 * width + 224] & 0xFF;
        toneMap.apply(argb, width, 0, height, height);
        assertTrue("the shade comes up", (argb[64 * width + 32] & 0xFF) > shadeBefore + 10);
        assertEquals("the sun stays", sunBefore, argb[64 * width + 224] & 0xFF, 12);
        int checkerA = argb[64 * width + 32] & 0xFF;
        int checkerB = argb[64 * width + 36] & 0xFF;
        assertTrue("the shade's detail is kept", Math.abs(checkerA - checkerB) >= 3);
    }

    @Test
    public void anEvenSceneIsNotCompressed() {
        int[] argb = new int[64 * 64];
        for (int i = 0; i < argb.length; i++) {
            argb[i] = grey(100 + (i % 20));
        }
        ToneMapping.LocalToneMap toneMap = new ToneMapping.LocalToneMap(lumaOf(argb, 64, 64));
        assertEquals(1f, toneMap.getCompression(), 0f);
    }

    /** Applied a strip at a time, the result is the one applied all at once. */
    @Test
    public void stripsMatchTheWhole() {
        int width = 64;
        int height = 48;
        int[] argb = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                argb[y * width + x] = grey(x < 32 ? 10 + y : 230 + (x % 8));
            }
        }
        ToneMapping.LocalToneMap toneMap = new ToneMapping.LocalToneMap(lumaOf(argb, width,
                height));
        int[] whole = argb.clone();
        toneMap.apply(whole, width, 0, height, height);
        int[] strips = argb.clone();
        for (int top = 0; top < height; top += 16) {
            int[] strip = Arrays.copyOfRange(strips, top * width, (top + 16) * width);
            toneMap.apply(strip, width, top, 16, height);
            System.arraycopy(strip, 0, strips, top * width, strip.length);
        }
        assertTrue(Arrays.equals(whole, strips));
    }
}
