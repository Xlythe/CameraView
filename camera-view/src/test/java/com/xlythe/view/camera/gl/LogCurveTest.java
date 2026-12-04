package com.xlythe.view.camera.gl;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.net.Uri;

import com.xlythe.view.camera.CameraView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.Files;

/**
 * The log curve a log recording is encoded with, against Apple Log's published values, and the
 * LUT bundled to grade it, against the curve.
 */
@RunWith(RobolectricTestRunner.class)
public class LogCurveTest {
    /** Published points of the curve: 0% to black, 18% grey, 100% white, the toe's join. */
    @Test
    public void theCurveMatchesItsPublishedValues() {
        assertEquals(0, LogCurve.encode(-0.1), 0);
        assertEquals(0, LogCurve.encode(LogCurve.R0), 1e-12);
        assertEquals(0.150, LogCurve.encode(0), 0.001);
        assertEquals(0.4882, LogCurve.encode(0.18), 0.0005);
        assertEquals(0.6946, LogCurve.encode(1), 0.0005);
        // The toe and the logarithm meet without a step.
        assertEquals(LogCurve.encode(LogCurve.RT - 1e-9), LogCurve.encode(LogCurve.RT + 1e-9),
                1e-6);
    }

    /** Decoding undoes encoding across the range the camera records. */
    @Test
    public void decodingUndoesEncoding() {
        for (double r = LogCurve.R0; r < 1.4; r += 0.0137) {
            assertEquals(r, LogCurve.decode(LogCurve.encode(r)), 1e-9);
        }
    }

    /**
     * The camera's HLG goes to the curve through scene light, scaled so SDR's white is 1: a grey
     * card's HLG is 18% grey in log, and HLG's peak the top of what log records.
     */
    @Test
    public void hlgGoesToTheCurveThroughSceneLight() {
        float greyHlg = HdrToneMap.sceneToHlg(0.18f * HdrToneMap.SDR_WHITE);
        float[] grey = LogCurve.fromHlg(new float[] {greyHlg, greyHlg, greyHlg});
        assertEquals(0.4882f, grey[0], 0.001f);
        assertEquals(grey[0], grey[1], 0f);
        float[] peak = LogCurve.fromHlg(new float[] {1, 1, 1});
        assertEquals(LogCurve.encode(1 / HdrToneMap.SDR_WHITE), peak[0], 1e-5);
        assertEquals(0.150f, LogCurve.fromHlg(new float[] {0, 0, 0})[0], 0.001f);
    }

    /**
     * The LUT shows log as the camera's SDR stream shows the same scene: through it, the log of
     * an HLG colour comes out as {@link HdrToneMap#toSdr} shows that colour, away from the toe
     * the tone map adds for noise.
     */
    @Test
    public void theLutShowsLogAsTheToneMapShowsHlg() {
        float[][] colours = {
                {0.5f, 0.5f, 0.5f}, {0.7f, 0.3f, 0.2f}, {0.2f, 0.6f, 0.4f}, {0.9f, 0.9f, 0.9f},
                {0.4f, 0.45f, 0.8f},
        };
        for (float[] hlg : colours) {
            float[] viaLog = LogCurve.toSrgb(LogCurve.fromHlg(hlg));
            float[] direct = HdrToneMap.toSdr(hlg);
            assertArrayEquals(direct, viaLog, 0.002f);
        }
    }

    /** The bundled LUT is the curve's, byte for byte, so the preview and the file agree. */
    @Test
    public void theBundledLutIsTheCurves() throws IOException {
        String bundled;
        try (InputStream in = RuntimeEnvironment.getApplication().getAssets()
                .open(LogCurve.LUT_ASSET)) {
            assertNotNull(in);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            bundled = new String(out.toByteArray(), Charset.forName("UTF-8"));
        }
        assertEquals(LogCurve.cube(), bundled);
    }

    /** CameraView hands out the bundled LUT as a file the app can read and pass on. */
    @Test
    public void theCameraHandsOutTheLut() throws IOException {
        CameraView camera = new CameraView(RuntimeEnvironment.getApplication());
        Uri lut = camera.getLogLut();
        assertEquals("file", lut.getScheme());
        File file = new File(lut.getPath());
        String copied = new String(Files.readAllBytes(file.toPath()), Charset.forName("UTF-8"));
        assertEquals(LogCurve.cube(), copied);
        assertEquals("the same file again", lut, camera.getLogLut());
    }

    /** The LUT reads as a cube file: 33 a side, and 18% grey in log comes out as 18% in sRGB. */
    @Test
    public void theLutReadsAsACubeFile() throws IOException {
        Look look = LogCurve.look();
        assertTrue(look.hasGrade());
        float grey = (float) LogCurve.encode(0.18);
        float[] shown = LogCurve.toSrgb(new float[] {grey, grey, grey});
        assertEquals(HdrToneMap.encodeSrgb(0.18f), shown[0], 1e-4f);
    }
}
